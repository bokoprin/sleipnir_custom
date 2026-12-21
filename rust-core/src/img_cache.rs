use crate::adblock::hash64_fnv1a;
use crate::site_rules::{
    detect_image_mime, is_supported_image_host, normalize_cache_url, referer_for_image_url,
};
use std::collections::{HashMap, VecDeque};
use std::fs::{self, OpenOptions};
use std::io::{Read, Write};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Condvar, Mutex, OnceLock, RwLock};
use std::thread;
use std::time::{Duration, SystemTime};

const DEFAULT_RAM_BUDGET_BYTES: usize = 64 * 1024 * 1024; // 64 MB L1 RAM LRU
const DEFAULT_DISK_BUDGET_BYTES: u64 = 300 * 1024 * 1024; // 300 MB L2 Disk cache
const MAX_SINGLE_IMAGE_BYTES: usize = 25 * 1024 * 1024; // 25 MB safety cap
const PREFETCH_WORKERS: usize = 4;
const MAX_PREFETCH_QUEUE: usize = 64;
const DISK_PURGE_INTERVAL: usize = 32;

const USER_AGENT: &str =
    "Mozilla/5.0 (Linux; Android 15; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36";

type FetchResult = Option<(Arc<Vec<u8>>, &'static str)>;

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

struct RamEntry {
    url: String,
    data: Arc<Vec<u8>>,
    mime: &'static str,
    last_used: u64,
}

struct RamLru {
    entries: HashMap<u64, RamEntry>,
    current_bytes: usize,
    max_bytes: usize,
    clock: u64,
}

impl RamLru {
    fn new(max_bytes: usize) -> Self {
        Self {
            entries: HashMap::with_capacity(256),
            current_bytes: 0,
            max_bytes,
            clock: 0,
        }
    }

    fn get(&mut self, key: u64, url: &str) -> FetchResult {
        self.clock = self.clock.wrapping_add(1);
        let tick = self.clock;
        let entry = self.entries.get_mut(&key)?;
        if entry.url != url {
            return None;
        }
        entry.last_used = tick;
        Some((Arc::clone(&entry.data), entry.mime))
    }

    fn put(&mut self, key: u64, url: String, data: Arc<Vec<u8>>, mime: &'static str) {
        let len = data.len();
        if len > self.max_bytes || self.max_bytes == 0 {
            return;
        }
        if let Some(old) = self.entries.remove(&key) {
            self.current_bytes = self.current_bytes.saturating_sub(old.data.len());
        }
        self.clock = self.clock.wrapping_add(1);
        let tick = self.clock;
        self.entries.insert(
            key,
            RamEntry {
                url,
                data,
                mime,
                last_used: tick,
            },
        );
        self.current_bytes = self.current_bytes.saturating_add(len);
        self.evict_if_needed();
    }

    fn set_max_bytes(&mut self, max_bytes: usize) {
        self.max_bytes = max_bytes;
        self.evict_if_needed();
    }

    fn clear(&mut self) {
        self.entries.clear();
        self.current_bytes = 0;
    }

    fn evict_if_needed(&mut self) {
        while self.current_bytes > self.max_bytes && !self.entries.is_empty() {
            let oldest_key = self
                .entries
                .iter()
                .min_by_key(|(_, e)| e.last_used)
                .map(|(&k, _)| k);
            if let Some(k) = oldest_key {
                if let Some(removed) = self.entries.remove(&k) {
                    self.current_bytes = self.current_bytes.saturating_sub(removed.data.len());
                }
            } else {
                break;
            }
        }
    }
}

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
    ram: RwLock<RamLru>,
    agent: ureq::Agent,
    generation: AtomicU64,
    cache_epoch: AtomicU64,
    tmp_seq: AtomicU64,
    disk_writes: AtomicUsize,
    disk_io_lock: Mutex<()>,
    in_flight: Mutex<HashMap<u64, Arc<Flight>>>,
    queue: Mutex<PrefetchQueue>,
    queue_cv: Condvar,
}

static IMG_CACHE: OnceLock<Arc<ImageCacheManager>> = OnceLock::new();

pub fn init_img_cache(cache_root: PathBuf) -> Arc<ImageCacheManager> {
    Arc::clone(IMG_CACHE.get_or_init(|| {
        let dir = cache_root.join("img_cache");
        let _ = fs::create_dir_all(&dir);
        let agent = ureq::AgentBuilder::new()
            .timeout_connect(Duration::from_secs(5))
            .timeout_read(Duration::from_secs(12))
            .redirects(0)
            .build();
        let mgr = Arc::new(ImageCacheManager {
            cache_dir: dir,
            ram: RwLock::new(RamLru::new(DEFAULT_RAM_BUDGET_BYTES)),
            agent,
            generation: AtomicU64::new(1),
            cache_epoch: AtomicU64::new(1),
            tmp_seq: AtomicU64::new(1),
            disk_writes: AtomicUsize::new(0),
            disk_io_lock: Mutex::new(()),
            in_flight: Mutex::new(HashMap::new()),
            queue: Mutex::new(PrefetchQueue::new()),
            queue_cv: Condvar::new(),
        });
        mgr.spawn_workers();
        mgr.spawn_initial_purge();
        mgr
    }))
}

pub fn get_img_cache() -> Option<Arc<ImageCacheManager>> {
    IMG_CACHE.get().map(Arc::clone)
}

impl ImageCacheManager {
    fn spawn_initial_purge(self: &Arc<Self>) {
        let dir = self.cache_dir.clone();
        let _ = thread::Builder::new()
            .name("sleipnir-img-purge".to_string())
            .spawn(move || {
                purge_disk_cache(&dir, DEFAULT_DISK_BUDGET_BYTES);
            });
    }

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
    fn key_for(norm_url: &str) -> u64 {
        hash64_fnv1a(norm_url.as_bytes())
    }

    fn disk_path_for(&self, key: u64) -> PathBuf {
        self.cache_dir.join(format!("{key:016x}"))
    }

    /// Returns disk cache file path if already cached on disk (zero-copy JNI path for ImageDecoder).
    pub fn get_cached_disk_path(&self, raw_url: &str) -> Option<String> {
        let norm = normalize_cache_url(raw_url);
        if !is_supported_image_host(norm) {
            return None;
        }
        let path = self.disk_path_for(Self::key_for(norm));
        if path.is_file() {
            path.to_str().map(|s| s.to_string())
        } else {
            None
        }
    }

    /// Fetches image bytes via L1 RAM -> L2 Disk -> SingleFlight HTTP (with automatic Referer for i.pximg.net).
    pub fn fetch_image(&self, raw_url: &str) -> FetchResult {
        let norm = normalize_cache_url(raw_url);
        if !is_supported_image_host(norm) {
            return None;
        }
        let key = Self::key_for(norm);
        let start_epoch = self.cache_epoch.load(Ordering::Acquire);

        // 1. L1 RAM hit
        if let Ok(mut ram) = self.ram.write() {
            if let Some(hit) = ram.get(key, norm) {
                return Some(hit);
            }
        }

        // 2. L2 Disk hit
        let disk_path = self.disk_path_for(key);
        if let Ok(bytes) = fs::read(&disk_path) {
            if !bytes.is_empty() && bytes.len() <= MAX_SINGLE_IMAGE_BYTES {
                if let Some(mime) = detect_image_mime(&bytes) {
                    let arc = Arc::new(bytes);
                    if self.cache_epoch.load(Ordering::Acquire) == start_epoch {
                        if let Ok(mut ram) = self.ram.write() {
                            ram.put(key, norm.to_string(), Arc::clone(&arc), mime);
                        }
                    }
                    return Some((arc, mime));
                } else {
                    // Remove corrupted or non-image cache file so it can be re-fetched cleanly
                    let _ = fs::remove_file(&disk_path);
                }
            }
        }

        // 3. SingleFlight network fetch (strictly one HTTP request per key at a time)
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

        // Synchronize final commit with clear_all() so stale fetches never resurrect after wipe
        let mut should_purge = false;
        if let Ok(_io_guard) = self.disk_io_lock.lock() {
            if self.cache_epoch.load(Ordering::Acquire) == start_epoch {
                if let Ok(mut ram) = self.ram.write() {
                    ram.put(key, norm.to_string(), Arc::clone(&arc), mime);
                }
                should_purge = self.write_disk_atomic_locked(&disk_path, &arc);
            }
        }

        let res = Some((arc, mime));
        guard.finish(res.clone());

        if should_purge {
            let dir = self.cache_dir.clone();
            let _ = thread::Builder::new()
                .name("sleipnir-img-purge".to_string())
                .spawn(move || {
                    purge_disk_cache(&dir, DEFAULT_DISK_BUDGET_BYTES);
                });
        }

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

    /// Writes `data` to a unique temporary file and atomically renames it into `path`.
    /// Must be called with `disk_io_lock` held. Returns `true` if a disk purge should run.
    fn write_disk_atomic_locked(&self, path: &Path, data: &[u8]) -> bool {
        let seq = self.tmp_seq.fetch_add(1, Ordering::Relaxed);
        let file_name = path
            .file_name()
            .and_then(|s| s.to_str())
            .unwrap_or("img");
        let tmp = self.cache_dir.join(format!("{file_name}.tmp.{seq}"));
        let write_ok = OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(&tmp)
            .and_then(|mut f| f.write_all(data))
            .is_ok();
        if write_ok {
            if fs::rename(&tmp, path).is_ok() {
                let count = self.disk_writes.fetch_add(1, Ordering::Relaxed) + 1;
                return count % DISK_PURGE_INTERVAL == 0;
            }
        }
        let _ = fs::remove_file(&tmp);
        false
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
            let in_ram = self
                .ram
                .read()
                .map(|r| r.entries.get(&key).map(|e| e.url == norm).unwrap_or(false))
                .unwrap_or(false);
            if in_ram {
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
        if let Ok(mut ram) = self.ram.write() {
            if aggressive {
                ram.clear();
            } else {
                ram.set_max_bytes(DEFAULT_RAM_BUDGET_BYTES / 2);
                ram.set_max_bytes(DEFAULT_RAM_BUDGET_BYTES);
            }
        }
    }

    pub fn clear_all(&self) {
        self.cache_epoch.fetch_add(1, Ordering::AcqRel);
        if let Ok(mut q) = self.queue.lock() {
            q.clear();
        }
        if let Ok(_io_guard) = self.disk_io_lock.lock() {
            if let Ok(mut ram) = self.ram.write() {
                ram.clear();
            }
            if let Ok(entries) = fs::read_dir(&self.cache_dir) {
                for e in entries.flatten() {
                    let _ = fs::remove_file(e.path());
                }
            }
        }
    }
}

fn purge_disk_cache(dir: &Path, budget_bytes: u64) {
    let Ok(rd) = fs::read_dir(dir) else {
        return;
    };
    let mut files: Vec<(PathBuf, u64, SystemTime)> = Vec::new();
    let mut total: u64 = 0;
    for entry in rd.flatten() {
        let path = entry.path();
        if let Some(name) = path.file_name().and_then(|s| s.to_str()) {
            if name.contains(".tmp.") {
                continue;
            }
        }
        if let Ok(meta) = entry.metadata() {
            if meta.is_file() {
                let len = meta.len();
                let mtime = meta.modified().unwrap_or(SystemTime::UNIX_EPOCH);
                total = total.saturating_add(len);
                files.push((path, len, mtime));
            }
        }
    }
    if total <= budget_bytes {
        return;
    }
    files.sort_by_key(|(_, _, mtime)| *mtime);
    let target = (budget_bytes * 8) / 10;
    for (path, len, _) in files {
        if total <= target {
            break;
        }
        if fs::remove_file(&path).is_ok() {
            total = total.saturating_sub(len);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_ram_lru_eviction() {
        let mut lru = RamLru::new(100);
        lru.put(
            1,
            "https://i.pximg.net/1.jpg".into(),
            Arc::new(vec![0u8; 60]),
            "image/jpeg",
        );
        lru.put(
            2,
            "https://i.pximg.net/2.jpg".into(),
            Arc::new(vec![0u8; 60]),
            "image/jpeg",
        );
        assert!(lru.get(1, "https://i.pximg.net/1.jpg").is_none());
        assert!(lru.get(2, "https://i.pximg.net/2.jpg").is_some());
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

        let mgr = ImageCacheManager {
            cache_dir,
            ram: RwLock::new(RamLru::new(1024)),
            agent: ureq::AgentBuilder::new().redirects(0).build(),
            generation: AtomicU64::new(1),
            cache_epoch: AtomicU64::new(1),
            tmp_seq: AtomicU64::new(1),
            disk_writes: AtomicUsize::new(0),
            disk_io_lock: Mutex::new(()),
            in_flight: Mutex::new(HashMap::new()),
            queue: Mutex::new(PrefetchQueue::new()),
            queue_cv: Condvar::new(),
        };
        assert!(mgr.get_cached_disk_path(url).is_some());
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

        let mgr = ImageCacheManager {
            cache_dir,
            ram: RwLock::new(RamLru::new(1024)),
            agent: ureq::AgentBuilder::new().redirects(0).build(),
            generation: AtomicU64::new(1),
            cache_epoch: AtomicU64::new(1),
            tmp_seq: AtomicU64::new(1),
            disk_writes: AtomicUsize::new(0),
            disk_io_lock: Mutex::new(()),
            in_flight: Mutex::new(HashMap::new()),
            queue: Mutex::new(PrefetchQueue::new()),
            queue_cv: Condvar::new(),
        };
        mgr.enqueue_prefetch(vec![url.to_string()], 1, false);
        mgr.clear_all();
        assert_eq!(mgr.cache_epoch.load(Ordering::Acquire), 2);
        assert!(mgr.get_cached_disk_path(url).is_none());
        let _ = fs::remove_dir_all(&dir);
    }
}
