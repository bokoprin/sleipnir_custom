use crate::adblock::hash64_fnv1a;
use crate::site_rules::{
    detect_image_mime, is_supported_image_host, normalize_cache_url, referer_for_image_url,
};
use std::collections::{HashMap, VecDeque};
use std::fs;
use std::io::Read;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, AtomicU8, AtomicUsize, Ordering};
use std::sync::{Arc, Condvar, Mutex, OnceLock, RwLock};
use std::thread;
use std::time::Duration;

const DEFAULT_RAM_BUDGET_BYTES: usize = 64 * 1024 * 1024; // 64 MB L1 RAM (shared across 16 shards)
#[cfg(unix)]
const DEFAULT_SLAB_BYTES: usize = 128 * 1024 * 1024; // 128 MB sparse mmap ring slab
const MAX_SINGLE_IMAGE_BYTES: usize = 25 * 1024 * 1024; // 25 MB safety cap
const PREFETCH_WORKERS: usize = 4;
const MAX_PREFETCH_QUEUE: usize = 64;
const RAM_SHARDS: usize = 16;
#[cfg(unix)]
const SLAB_ALIGN: usize = 64;
#[cfg(unix)]
const SLAB_INDEX_SLOTS: usize = 8192; // power of 2
#[cfg(unix)]
const MAX_SLAB_URL_BYTES: usize = 4096;

const USER_AGENT: &str =
    "Mozilla/5.0 (Linux; Android 15; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36";

pub type FetchResult = Option<(Arc<Vec<u8>>, &'static str)>;

#[inline]
pub fn mime_to_code(mime: &str) -> u8 {
    match mime {
        "image/webp" => 1,
        "image/jpeg" => 2,
        "image/png" => 3,
        "image/gif" => 4,
        "image/avif" => 5,
        _ => 2,
    }
}

#[inline]
pub fn code_to_mime(code: u8) -> Option<&'static str> {
    match code {
        1 => Some("image/webp"),
        2 => Some("image/jpeg"),
        3 => Some("image/png"),
        4 => Some("image/gif"),
        5 => Some("image/avif"),
        _ => None,
    }
}

struct Flight {
    result: Mutex<Option<FetchResult>>,
    ready: Condvar,
}

impl Flight {
    fn new() -> Self {
        Self {
            result: Mutex::new(None),
            ready: Condvar::new(),
        }
    }

    fn complete(&self, res: FetchResult) {
        if let Ok(mut guard) = self.result.lock() {
            *guard = Some(res);
            self.ready.notify_all();
        }
    }

    fn wait(&self) -> FetchResult {
        let Ok(mut guard) = self.result.lock() else {
            return None;
        };
        while guard.is_none() {
            guard = match self.ready.wait(guard) {
                Ok(g) => g,
                Err(_) => return None,
            };
        }
        guard.clone().flatten()
    }
}

struct FlightGuard<'a> {
    map: &'a Mutex<HashMap<u64, Arc<Flight>>>,
    key: u64,
    flight: Arc<Flight>,
    finished: bool,
}

impl<'a> FlightGuard<'a> {
    fn finish(&mut self, res: FetchResult) {
        if self.finished {
            return;
        }
        self.finished = true;
        if let Ok(mut m) = self.map.lock() {
            m.remove(&self.key);
        }
        self.flight.complete(res);
    }
}

impl<'a> Drop for FlightGuard<'a> {
    fn drop(&mut self) {
        if !self.finished {
            if let Ok(mut m) = self.map.lock() {
                m.remove(&self.key);
            }
            self.flight.complete(None);
        }
    }
}

/// Lock-free-hit RAM entry: frequency counter is updated via AtomicU8 under RwLock::read().
struct RamEntry {
    url: String,
    data: Arc<Vec<u8>>,
    mime: &'static str,
    freq: AtomicU8,
}

/// O(1) Clock/Second-Chance FIFO shard (replaces O(N) min_by_key scan).
struct RamShard {
    entries: HashMap<u64, RamEntry>,
    fifo: VecDeque<u64>,
    current_bytes: usize,
}

impl RamShard {
    fn new() -> Self {
        Self {
            entries: HashMap::with_capacity(32),
            fifo: VecDeque::with_capacity(32),
            current_bytes: 0,
        }
    }

    /// Pure read-lock hit path: zero exclusive lock contention across concurrent readers.
    #[inline]
    fn get_shared(&self, key: u64, url: &str) -> FetchResult {
        let entry = self.entries.get(&key)?;
        if entry.url != url {
            return None;
        }
        let prev = entry.freq.load(Ordering::Relaxed);
        if prev < 3 {
            entry.freq.store(prev + 1, Ordering::Relaxed);
        }
        Some((Arc::clone(&entry.data), entry.mime))
    }

    fn put(
        &mut self,
        key: u64,
        url: String,
        data: Arc<Vec<u8>>,
        mime: &'static str,
        global_bytes: &AtomicUsize,
    ) -> usize {
        let len = data.len();
        if let Some(old) = self.entries.remove(&key) {
            let old_len = old.data.len();
            self.current_bytes = self.current_bytes.saturating_sub(old_len);
            sub_saturating(global_bytes, old_len);
        } else {
            self.fifo.push_back(key);
        }
        self.entries.insert(
            key,
            RamEntry {
                url,
                data,
                mime,
                freq: AtomicU8::new(0),
            },
        );
        self.current_bytes = self.current_bytes.saturating_add(len);
        global_bytes.fetch_add(len, Ordering::Relaxed) + len
    }

    fn clear(&mut self, global_bytes: &AtomicUsize) {
        let freed = self.current_bytes;
        self.entries.clear();
        self.fifo.clear();
        self.current_bytes = 0;
        sub_saturating(global_bytes, freed);
    }

    /// Evicts entries in amortized O(1) Second-Chance FIFO order until at least `target_free` bytes
    /// are reclaimed (or shard is empty). Returns the total bytes freed.
    fn evict_bytes(&mut self, target_free: usize, global_bytes: &AtomicUsize) -> usize {
        let mut freed = 0usize;
        while freed < target_free && !self.entries.is_empty() {
            let Some(k) = self.fifo.pop_front() else {
                if let Some(&any_k) = self.entries.keys().next() {
                    if let Some(removed) = self.entries.remove(&any_k) {
                        let rlen = removed.data.len();
                        self.current_bytes = self.current_bytes.saturating_sub(rlen);
                        sub_saturating(global_bytes, rlen);
                        freed = freed.saturating_add(rlen);
                    }
                } else {
                    break;
                }
                continue;
            };
            let Some(entry) = self.entries.get(&k) else {
                continue;
            };
            let f = entry.freq.load(Ordering::Relaxed);
            if f > 0 {
                entry.freq.store(f - 1, Ordering::Relaxed);
                self.fifo.push_back(k);
            } else if let Some(removed) = self.entries.remove(&k) {
                let rlen = removed.data.len();
                self.current_bytes = self.current_bytes.saturating_sub(rlen);
                sub_saturating(global_bytes, rlen);
                freed = freed.saturating_add(rlen);
            }
        }
        freed
    }
}

#[inline]
fn sub_saturating(counter: &AtomicUsize, delta: usize) {
    let mut cur = counter.load(Ordering::Relaxed);
    loop {
        let next = cur.saturating_sub(delta);
        match counter.compare_exchange_weak(cur, next, Ordering::Relaxed, Ordering::Relaxed) {
            Ok(_) => break,
            Err(actual) => cur = actual,
        }
    }
}

/// 16-sharded L1 RAM cache with lock-free read-path hits and a **shared** global byte budget
/// so large original illustrations (5-25 MB) still fit in L1 RAM without per-shard capping.
pub struct ShardedRamCache {
    shards: [RwLock<RamShard>; RAM_SHARDS],
    total_bytes: AtomicUsize,
    max_bytes: usize,
    evict_cursor: AtomicUsize,
}

impl ShardedRamCache {
    pub fn new(total_max_bytes: usize) -> Self {
        Self {
            shards: std::array::from_fn(|_| RwLock::new(RamShard::new())),
            total_bytes: AtomicUsize::new(0),
            max_bytes: total_max_bytes,
            evict_cursor: AtomicUsize::new(0),
        }
    }

    #[inline]
    fn shard_idx(key: u64) -> usize {
        ((key >> 60) as usize) & (RAM_SHARDS - 1)
    }

    #[inline]
    pub fn get(&self, key: u64, url: &str) -> FetchResult {
        self.shards[Self::shard_idx(key)]
            .read()
            .ok()?
            .get_shared(key, url)
    }

    #[inline]
    pub fn contains(&self, key: u64, url: &str) -> bool {
        self.shards[Self::shard_idx(key)]
            .read()
            .map(|s| s.entries.get(&key).map(|e| e.url == url).unwrap_or(false))
            .unwrap_or(false)
    }

    pub fn put(&self, key: u64, url: String, data: Arc<Vec<u8>>, mime: &'static str) {
        let len = data.len();
        if self.max_bytes == 0 || len > self.max_bytes || len > MAX_SINGLE_IMAGE_BYTES {
            return;
        }
        let target_shard = Self::shard_idx(key);
        let new_total = if let Ok(mut shard) = self.shards[target_shard].write() {
            shard.put(key, url, data, mime, &self.total_bytes)
        } else {
            return;
        };
        if new_total > self.max_bytes {
            self.evict_to_budget(self.max_bytes);
        }
    }

    fn evict_to_budget(&self, budget: usize) {
        let mut attempts = 0usize;
        while attempts < RAM_SHARDS * 3 {
            let cur = self.total_bytes.load(Ordering::Relaxed);
            if cur <= budget {
                break;
            }
            let need = cur - budget;
            let idx = self.evict_cursor.fetch_add(1, Ordering::Relaxed) & (RAM_SHARDS - 1);
            if let Ok(mut s) = self.shards[idx].try_write() {
                s.evict_bytes(need, &self.total_bytes);
            }
            attempts += 1;
        }
    }

    pub fn trim(&self, aggressive: bool) {
        if aggressive {
            self.clear();
        } else {
            self.evict_to_budget(self.max_bytes / 2);
        }
    }

    pub fn clear(&self) {
        for shard in &self.shards {
            if let Ok(mut s) = shard.write() {
                s.clear(&self.total_bytes);
            }
        }
    }
}

#[cfg(unix)]
mod slab {
    use super::*;
    use std::fs::{File, OpenOptions};
    use std::os::unix::io::AsRawFd;
    use std::ptr;

    /// Fixed-size open-addressing slot for the L2 mmap ring slab.
    /// Each record stored in the mapped region has layout:
    /// `[url_len: u32 LE][url_bytes][image_bytes]` to guarantee exact URL match on collision.
    #[derive(Clone, Copy, Default)]
    struct SlabSlot {
        key: u64,
        offset: u64,
        record_len: u32,
        generation: u32,
        mime_code: u8,
    }

    pub(crate) struct MmapSlabCache {
        _file: File,
        ptr: *mut u8,
        capacity: usize,
        meta: RwLock<SlabMeta>,
    }

    struct SlabMeta {
        head: usize,
        generation: u32,
        slots: Box<[SlabSlot]>,
    }

    // SAFETY: `ptr` points to a process-wide MAP_SHARED mapping whose lifetime is tied to
    // `MmapSlabCache`, and all concurrent accesses are synchronized via `meta: RwLock<SlabMeta>`.
    unsafe impl Send for MmapSlabCache {}
    unsafe impl Sync for MmapSlabCache {}

    impl Drop for MmapSlabCache {
        fn drop(&mut self) {
            if !self.ptr.is_null() && self.capacity > 0 {
                unsafe {
                    libc::munmap(self.ptr as *mut libc::c_void, self.capacity);
                }
                self.ptr = ptr::null_mut();
            }
        }
    }

    impl MmapSlabCache {
        pub(crate) fn open(path: &Path, capacity: usize) -> Option<Self> {
            let cap = (capacity / SLAB_ALIGN).max(16) * SLAB_ALIGN;
            let file = OpenOptions::new()
                .read(true)
                .write(true)
                .create(true)
                .open(path)
                .ok()?;
            let fd = file.as_raw_fd();
            let rc = unsafe { libc::ftruncate(fd, cap as libc::off_t) };
            if rc != 0 {
                return None;
            }
            let mapped = unsafe {
                libc::mmap(
                    ptr::null_mut(),
                    cap,
                    libc::PROT_READ | libc::PROT_WRITE,
                    libc::MAP_SHARED,
                    fd,
                    0,
                )
            };
            if mapped == libc::MAP_FAILED || mapped.is_null() {
                return None;
            }
            Some(Self {
                _file: file,
                ptr: mapped as *mut u8,
                capacity: cap,
                meta: RwLock::new(SlabMeta {
                    head: 0,
                    generation: 1,
                    slots: vec![SlabSlot::default(); SLAB_INDEX_SLOTS].into_boxed_slice(),
                }),
            })
        }

        #[inline]
        fn is_slot_valid(slot: &SlabSlot, head: usize, gen: u32) -> bool {
            let off = slot.offset as usize;
            let Some(end) = off.checked_add(slot.record_len as usize) else {
                return false;
            };
            if slot.generation == gen {
                end <= head
            } else if slot.generation.wrapping_add(1) == gen {
                off >= head
            } else {
                false
            }
        }

        /// Zero-syscall read directly from mmap memory with exact URL verification.
        #[inline]
        pub(crate) fn get(&self, key: u64, expected_url: &str) -> Option<(Vec<u8>, &'static str)> {
            if key == 0 {
                return None;
            }
            let meta = self.meta.read().ok()?;
            let mask = SLAB_INDEX_SLOTS - 1;
            let mut idx = (key as usize) & mask;
            for _ in 0..16 {
                let slot = meta.slots[idx];
                if slot.key == 0 {
                    return None;
                }
                if slot.key == key {
                    if !Self::is_slot_valid(&slot, meta.head, meta.generation) {
                        return None;
                    }
                    let mime = code_to_mime(slot.mime_code)?;
                    let off = slot.offset as usize;
                    let rec_len = slot.record_len as usize;
                    if rec_len < 4 || off.checked_add(rec_len)? > self.capacity {
                        return None;
                    }
                    let rec = unsafe { std::slice::from_raw_parts(self.ptr.add(off), rec_len) };
                    let url_len = u32::from_le_bytes([rec[0], rec[1], rec[2], rec[3]]) as usize;
                    let payload_start = 4usize.checked_add(url_len)?;
                    if payload_start >= rec_len {
                        return None;
                    }
                    if &rec[4..payload_start] != expected_url.as_bytes() {
                        idx = (idx + 1) & mask;
                        continue;
                    }
                    let payload = &rec[payload_start..];
                    if detect_image_mime(payload).is_none() {
                        return None;
                    }
                    return Some((payload.to_vec(), mime));
                }
                idx = (idx + 1) & mask;
            }
            None
        }

        /// Appends `[url_len][url][data]` to the mmap ring buffer in O(1) without per-file syscalls.
        pub(crate) fn put(&self, key: u64, url: &str, data: &[u8], mime: &str) {
            let url_bytes = url.as_bytes();
            if key == 0 || data.is_empty() || url_bytes.len() > MAX_SLAB_URL_BYTES {
                return;
            }
            let Some(rec_len) = 4usize.checked_add(url_bytes.len()).and_then(|v| v.checked_add(data.len())) else {
                return;
            };
            if rec_len > self.capacity / 2 || rec_len > u32::MAX as usize {
                return;
            }
            let aligned_len = (rec_len + SLAB_ALIGN - 1) & !(SLAB_ALIGN - 1);
            let Ok(mut meta) = self.meta.write() else {
                return;
            };

            let mask = SLAB_INDEX_SLOTS - 1;
            let mut idx = (key as usize) & mask;
            let mut target_idx: Option<usize> = None;
            let next_gen = if meta.head.checked_add(aligned_len).map(|e| e > self.capacity).unwrap_or(true) {
                meta.generation.wrapping_add(1).max(1)
            } else {
                meta.generation
            };
            let next_head = if next_gen != meta.generation {
                aligned_len
            } else {
                meta.head + aligned_len
            };

            for _ in 0..16 {
                let slot = meta.slots[idx];
                if slot.key == 0 || slot.key == key || !Self::is_slot_valid(&slot, next_head, next_gen) {
                    target_idx = Some(idx);
                    break;
                }
                idx = (idx + 1) & mask;
            }
            let Some(slot_idx) = target_idx else {
                // Probe window saturated with live entries; skip instead of corrupting a live slot.
                return;
            };

            if next_gen != meta.generation {
                meta.head = 0;
                meta.generation = next_gen;
            }
            let off = meta.head;
            let gen = meta.generation;
            let url_len_bytes = (url_bytes.len() as u32).to_le_bytes();
            unsafe {
                let dst = self.ptr.add(off);
                ptr::copy_nonoverlapping(url_len_bytes.as_ptr(), dst, 4);
                ptr::copy_nonoverlapping(url_bytes.as_ptr(), dst.add(4), url_bytes.len());
                ptr::copy_nonoverlapping(data.as_ptr(), dst.add(4 + url_bytes.len()), data.len());
            }
            meta.head = off + aligned_len;

            meta.slots[slot_idx] = SlabSlot {
                key,
                offset: off as u64,
                record_len: rec_len as u32,
                generation: gen,
                mime_code: mime_to_code(mime),
            };
        }

        /// O(1) logical wipe: clears index, advances generation, and releases physical pages.
        pub(crate) fn clear(&self) {
            if let Ok(mut meta) = self.meta.write() {
                meta.head = 0;
                meta.generation = meta.generation.wrapping_add(2).max(1);
                for slot in meta.slots.iter_mut() {
                    *slot = SlabSlot::default();
                }
                if !self.ptr.is_null() && self.capacity > 0 {
                    unsafe {
                        libc::madvise(
                            self.ptr as *mut libc::c_void,
                            self.capacity,
                            libc::MADV_DONTNEED,
                        );
                    }
                }
            }
        }
    }
}

#[cfg(not(unix))]
mod slab {
    use super::*;

    pub(crate) struct MmapSlabCache;

    impl MmapSlabCache {
        #[allow(dead_code)]
        pub(crate) fn open(_path: &Path, _capacity: usize) -> Option<Self> {
            None
        }

        pub(crate) fn get(&self, _key: u64, _expected_url: &str) -> Option<(Vec<u8>, &'static str)> {
            None
        }

        pub(crate) fn put(&self, _key: u64, _url: &str, _data: &[u8], _mime: &str) {}

        pub(crate) fn clear(&self) {}
    }
}

use slab::MmapSlabCache;

struct PrefetchJob {
    url: String,
    generation: u64,
    epoch: u64,
}

struct PrefetchQueue {
    high: VecDeque<PrefetchJob>,
    low: VecDeque<PrefetchJob>,
    queued_urls: HashMap<String, u64>,
}

impl PrefetchQueue {
    fn new() -> Self {
        Self {
            high: VecDeque::new(),
            low: VecDeque::new(),
            queued_urls: HashMap::new(),
        }
    }

    fn clear(&mut self) {
        self.high.clear();
        self.low.clear();
        self.queued_urls.clear();
    }
}

pub struct ImageCacheManager {
    cache_dir: PathBuf,
    ram: ShardedRamCache,
    slab: Option<MmapSlabCache>,
    agent: ureq::Agent,
    generation: AtomicU64,
    cache_epoch: AtomicU64,
    commit_lock: Mutex<()>,
    in_flight: Mutex<HashMap<u64, Arc<Flight>>>,
    queue: Mutex<PrefetchQueue>,
    queue_cv: Condvar,
}

static IMG_CACHE: OnceLock<Arc<ImageCacheManager>> = OnceLock::new();

pub fn init_img_cache(cache_root: PathBuf) -> Arc<ImageCacheManager> {
    Arc::clone(IMG_CACHE.get_or_init(|| {
        let dir = cache_root.join("img_cache");
        let _ = fs::create_dir_all(&dir);
        #[cfg(unix)]
        let slab = MmapSlabCache::open(&dir.join("img_slab.bin"), DEFAULT_SLAB_BYTES);
        #[cfg(not(unix))]
        let slab = None;
        let agent = ureq::AgentBuilder::new()
            .timeout_connect(Duration::from_secs(5))
            .timeout_read(Duration::from_secs(12))
            .redirects(0)
            .build();
        let mgr = Arc::new(ImageCacheManager {
            cache_dir: dir,
            ram: ShardedRamCache::new(DEFAULT_RAM_BUDGET_BYTES),
            slab,
            agent,
            generation: AtomicU64::new(1),
            cache_epoch: AtomicU64::new(1),
            commit_lock: Mutex::new(()),
            in_flight: Mutex::new(HashMap::new()),
            queue: Mutex::new(PrefetchQueue::new()),
            queue_cv: Condvar::new(),
        });
        mgr.spawn_workers();
        mgr
    }))
}

pub fn get_img_cache() -> Option<Arc<ImageCacheManager>> {
    IMG_CACHE.get().map(Arc::clone)
}

impl ImageCacheManager {
    fn spawn_workers(self: &Arc<Self>) {
        for idx in 0..PREFETCH_WORKERS {
            let mgr = Arc::clone(self);
            let _ = thread::Builder::new()
                .name(format!("sleipnir-img-{idx}"))
                .spawn(move || loop {
                    let job = {
                        let Ok(mut q) = mgr.queue.lock() else {
                            break;
                        };
                        while q.high.is_empty() && q.low.is_empty() {
                            q = match mgr.queue_cv.wait(q) {
                                Ok(guard) => guard,
                                Err(_) => return,
                            };
                        }
                        let next = q.high.pop_front().or_else(|| q.low.pop_front());
                        if let Some(ref j) = next {
                            if q.queued_urls.get(&j.url).copied() == Some(j.generation) {
                                q.queued_urls.remove(&j.url);
                            }
                        }
                        next
                    };
                    if let Some(job) = job {
                        let cur_gen = mgr.generation.load(Ordering::Acquire);
                        let cur_epoch = mgr.cache_epoch.load(Ordering::Acquire);
                        if job.generation < cur_gen || job.epoch != cur_epoch {
                            continue;
                        }
                        let _ = mgr.fetch_image(&job.url);
                    }
                });
        }
    }

    #[inline]
    pub fn key_for(norm_url: &str) -> u64 {
        hash64_fnv1a(norm_url.as_bytes())
    }

    fn legacy_disk_path_for(&self, key: u64) -> PathBuf {
        self.cache_dir.join(format!("{key:016x}"))
    }

    /// Returns legacy disk cache file path if present (kept for compatibility with BitmapRegionDecoder).
    pub fn get_cached_disk_path(&self, raw_url: &str) -> Option<String> {
        let norm = normalize_cache_url(raw_url);
        if !is_supported_image_host(norm) {
            return None;
        }
        let path = self.legacy_disk_path_for(Self::key_for(norm));
        if path.is_file() {
            path.to_str().map(|s| s.to_string())
        } else {
            None
        }
    }

    /// Fetches image bytes via 16-sharded L1 RAM -> L2 mmap slab -> legacy disk -> SingleFlight HTTP.
    pub fn fetch_image(&self, raw_url: &str) -> FetchResult {
        let norm = normalize_cache_url(raw_url);
        if !is_supported_image_host(norm) {
            return None;
        }
        let key = Self::key_for(norm);
        let start_epoch = self.cache_epoch.load(Ordering::Acquire);

        // 1. L1 RAM hit (lock-free read path across 16 shards)
        if let Some(hit) = self.ram.get(key, norm) {
            return Some(hit);
        }

        // 2. L2 mmap ring slab hit (zero-syscall read with exact URL match)
        if let Some(ref slab) = self.slab {
            if let Some((bytes, mime)) = slab.get(key, norm) {
                let arc = Arc::new(bytes);
                if let Ok(_guard) = self.commit_lock.lock() {
                    if self.cache_epoch.load(Ordering::Acquire) == start_epoch {
                        self.ram.put(key, norm.to_string(), Arc::clone(&arc), mime);
                    }
                }
                return Some((arc, mime));
            }
        }

        // 2b. Legacy per-file fallback (for pre-upgrade cache files)
        let disk_path = self.legacy_disk_path_for(key);
        if let Ok(bytes) = fs::read(&disk_path) {
            if !bytes.is_empty() && bytes.len() <= MAX_SINGLE_IMAGE_BYTES {
                if let Some(mime) = detect_image_mime(&bytes) {
                    let arc = Arc::new(bytes);
                    if let Ok(_guard) = self.commit_lock.lock() {
                        if self.cache_epoch.load(Ordering::Acquire) == start_epoch {
                            self.ram.put(key, norm.to_string(), Arc::clone(&arc), mime);
                            if let Some(ref slab) = self.slab {
                                slab.put(key, norm, &arc, mime);
                            }
                        }
                    }
                    return Some((arc, mime));
                } else {
                    let _ = fs::remove_file(&disk_path);
                }
            }
        }

        // 3. SingleFlight network fetch
        let (flight, is_owner) = {
            let Ok(mut map) = self.in_flight.lock() else {
                return None;
            };
            if let Some(existing) = map.get(&key) {
                (Arc::clone(existing), false)
            } else {
                let f = Arc::new(Flight::new());
                map.insert(key, Arc::clone(&f));
                (f, true)
            }
        };

        if !is_owner {
            return flight.wait();
        }

        let mut guard = FlightGuard {
            map: &self.in_flight,
            key,
            flight,
            finished: false,
        };

        let Some(bytes) = self.fetch_from_network(norm) else {
            guard.finish(None);
            return None;
        };
        let Some(mime) = detect_image_mime(&bytes) else {
            guard.finish(None);
            return None;
        };
        let arc = Arc::new(bytes);

        // Synchronize final commit with clear_all() so stale fetches never resurrect after wipe.
        if let Ok(_commit_guard) = self.commit_lock.lock() {
            if self.cache_epoch.load(Ordering::Acquire) == start_epoch {
                self.ram.put(key, norm.to_string(), Arc::clone(&arc), mime);
                if let Some(ref slab) = self.slab {
                    slab.put(key, norm, &arc, mime);
                }
            }
        }

        let res = Some((arc, mime));
        guard.finish(res.clone());
        res
    }

    fn fetch_from_network(&self, url: &str) -> Option<Vec<u8>> {
        if !is_supported_image_host(url) {
            return None;
        }
        let mut req = self
            .agent
            .get(url)
            .set("User-Agent", USER_AGENT)
            .set("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8");
        if let Some(referer) = referer_for_image_url(url) {
            req = req.set("Referer", referer);
        }
        let resp = req.call().ok()?;
        if resp.status() != 200 {
            return None;
        }
        if let Some(cl) = resp
            .header("Content-Length")
            .and_then(|s| s.parse::<usize>().ok())
        {
            if cl > MAX_SINGLE_IMAGE_BYTES {
                return None;
            }
        }
        let mut buf = Vec::with_capacity(64 * 1024);
        let mut reader = resp.into_reader().take((MAX_SINGLE_IMAGE_BYTES + 1) as u64);
        reader.read_to_end(&mut buf).ok()?;
        if buf.is_empty() || buf.len() > MAX_SINGLE_IMAGE_BYTES {
            return None;
        }
        Some(buf)
    }

    pub fn advance_generation(&self) -> u64 {
        self.generation.fetch_add(1, Ordering::AcqRel) + 1
    }

    /// Enqueues prefetch URLs purely in memory (no disk I/O on caller/UI thread).
    pub fn enqueue_prefetch(&self, urls: Vec<String>, generation: u64, high_priority: bool) {
        let epoch = self.cache_epoch.load(Ordering::Acquire);
        let Ok(mut q) = self.queue.lock() else {
            return;
        };
        for raw in urls {
            let norm = normalize_cache_url(&raw);
            if !is_supported_image_host(norm) {
                continue;
            }
            let key = Self::key_for(norm);
            if self.ram.contains(key, norm) {
                continue;
            }
            if let Some(&prev_gen) = q.queued_urls.get(norm) {
                if prev_gen >= generation && !high_priority {
                    continue;
                }
            }
            q.queued_urls.insert(norm.to_string(), generation);
            let job = PrefetchJob {
                url: norm.to_string(),
                generation,
                epoch,
            };
            if high_priority {
                q.high.push_back(job);
            } else {
                while q.low.len() >= MAX_PREFETCH_QUEUE {
                    if let Some(dropped) = q.low.pop_front() {
                        if q.queued_urls.get(&dropped.url).copied() == Some(dropped.generation) {
                            q.queued_urls.remove(&dropped.url);
                        }
                    }
                }
                q.low.push_back(job);
            }
        }
        self.queue_cv.notify_all();
    }

    pub fn trim_ram(&self, aggressive: bool) {
        self.ram.trim(aggressive);
    }

    pub fn clear_all(&self) {
        self.cache_epoch.fetch_add(1, Ordering::AcqRel);
        if let Ok(mut q) = self.queue.lock() {
            q.clear();
        }
        if let Ok(_commit_guard) = self.commit_lock.lock() {
            self.ram.clear();
            if let Some(ref slab) = self.slab {
                slab.clear();
            }
            if let Ok(entries) = fs::read_dir(&self.cache_dir) {
                for e in entries.flatten() {
                    let path = e.path();
                    if path.file_name().and_then(|s| s.to_str()) == Some("img_slab.bin") {
                        continue;
                    }
                    let _ = fs::remove_file(path);
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_ram_lru_eviction() {
        let global = AtomicUsize::new(0);
        let mut shard = RamShard::new();
        shard.put(
            1,
            "https://i.pximg.net/1.jpg".into(),
            Arc::new(vec![0u8; 60]),
            "image/jpeg",
            &global,
        );
        shard.put(
            2,
            "https://i.pximg.net/2.jpg".into(),
            Arc::new(vec![0u8; 60]),
            "image/jpeg",
            &global,
        );
        shard.evict_bytes(20, &global);
        assert!(shard.get_shared(1, "https://i.pximg.net/1.jpg").is_none());
        assert!(shard.get_shared(2, "https://i.pximg.net/2.jpg").is_some());
    }

    #[test]
    fn test_large_image_fits_shared_ram_budget() {
        let ram = ShardedRamCache::new(DEFAULT_RAM_BUDGET_BYTES);
        let url = "https://i.pximg.net/img-original/large_10mb.png";
        let key = ImageCacheManager::key_for(url);
        let payload = Arc::new(vec![0x89u8; 10 * 1024 * 1024]);
        ram.put(key, url.to_string(), payload, "image/png");
        assert!(ram.get(key, url).is_some());
    }

    #[test]
    fn test_disk_write_and_lookup() {
        let dir = std::env::temp_dir().join(format!(
            "sleipnir_img_cache_test_{}",
            std::process::id()
        ));
        let _ = fs::remove_dir_all(&dir);
        let cache_dir = dir.join("img_cache");
        let _ = fs::create_dir_all(&cache_dir);
        let url = "https://i.pximg.net/img-master/test_disk_1.jpg";
        let key = ImageCacheManager::key_for(url);
        let file_path = cache_dir.join(format!("{key:016x}"));
        fs::write(&file_path, b"\xFF\xD8\xFF\xE0test").unwrap();

        #[cfg(unix)]
        let slab = MmapSlabCache::open(&cache_dir.join("img_slab.bin"), 1024 * 1024);
        #[cfg(not(unix))]
        let slab: Option<MmapSlabCache> = None;

        let mgr = ImageCacheManager {
            cache_dir,
            ram: ShardedRamCache::new(1024 * 1024),
            slab,
            agent: ureq::AgentBuilder::new().redirects(0).build(),
            generation: AtomicU64::new(1),
            cache_epoch: AtomicU64::new(1),
            commit_lock: Mutex::new(()),
            in_flight: Mutex::new(HashMap::new()),
            queue: Mutex::new(PrefetchQueue::new()),
            queue_cv: Condvar::new(),
        };
        let (bytes, mime) = mgr.fetch_image(url).unwrap();
        assert_eq!(mime, "image/jpeg");
        assert_eq!(&bytes[..4], b"\xFF\xD8\xFF\xE0");
        assert!(mgr.advance_generation() >= 2);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn test_clear_all_bumps_epoch_and_removes_files() {
        let dir = std::env::temp_dir().join(format!(
            "sleipnir_img_cache_clear_{}",
            std::process::id()
        ));
        let _ = fs::remove_dir_all(&dir);
        let cache_dir = dir.join("img_cache");
        let _ = fs::create_dir_all(&cache_dir);
        let url = "https://i.pximg.net/img-master/clear_me.jpg";
        let key = ImageCacheManager::key_for(url);
        let file_path = cache_dir.join(format!("{key:016x}"));
        fs::write(&file_path, b"\xFF\xD8\xFF\xE0data").unwrap();

        #[cfg(unix)]
        let slab = MmapSlabCache::open(&cache_dir.join("img_slab.bin"), 1024 * 1024);
        #[cfg(not(unix))]
        let slab: Option<MmapSlabCache> = None;

        let mgr = ImageCacheManager {
            cache_dir,
            ram: ShardedRamCache::new(1024 * 1024),
            slab,
            agent: ureq::AgentBuilder::new().redirects(0).build(),
            generation: AtomicU64::new(1),
            cache_epoch: AtomicU64::new(1),
            commit_lock: Mutex::new(()),
            in_flight: Mutex::new(HashMap::new()),
            queue: Mutex::new(PrefetchQueue::new()),
            queue_cv: Condvar::new(),
        };
        mgr.enqueue_prefetch(vec![url.to_string()], 1, false);
        mgr.clear_all();
        assert_eq!(mgr.cache_epoch.load(Ordering::Acquire), 2);
        assert!(mgr.get_cached_disk_path(url).is_none());
        #[cfg(unix)]
        assert!(mgr.slab.as_ref().unwrap().get(key, url).is_none());
        let _ = fs::remove_dir_all(&dir);
    }

    #[cfg(unix)]
    #[test]
    fn test_slab_url_mismatch_rejected() {
        let dir = std::env::temp_dir().join(format!(
            "sleipnir_slab_collision_{}",
            std::process::id()
        ));
        let _ = fs::remove_dir_all(&dir);
        let _ = fs::create_dir_all(&dir);
        let slab = MmapSlabCache::open(&dir.join("img_slab.bin"), 1024 * 1024).unwrap();
        slab.put(
            42,
            "https://i.pximg.net/a.jpg",
            b"\xFF\xD8\xFF\xE0aaaa",
            "image/jpeg",
        );
        assert!(slab.get(42, "https://i.pximg.net/a.jpg").is_some());
        assert!(slab.get(42, "https://i.pximg.net/b.jpg").is_none());
        let _ = fs::remove_dir_all(&dir);
    }
}
