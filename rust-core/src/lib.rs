pub mod adblock;
pub mod bookmarks;
pub mod gesture;
pub mod img_cache;
pub mod site_rules;
pub mod state;
pub mod sync;
pub mod url_utils;

use crate::adblock::{AdBlocker, BLOOM_WORDS};
use crate::bookmarks::{BookmarkFolder, BookmarkItem, SearchEngine};
use crate::gesture::{
    default_gesture_toggles, recognize_sleipnir_gesture, GestureAction, GESTURE_TOGGLE_KEYS,
};
use crate::state::{
    append_wal_record, now_unix_secs, read_wal_records, truncate_wal, BrowserState,
    WAL_COMPACT_BYTES, WAL_COMPACT_ENTRIES,
};
use crate::sync::{export_backup_json, import_backup_json, import_bookmarks_html};
use crate::url_utils::{is_http_or_https, is_safe_web_url, normalize_input};
use jni::objects::{JClass, JFloatArray, JObjectArray, JString};
use jni::sys::{jboolean, jbyteArray, jfloat, jint, jlong, jlongArray, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use serde::{Deserialize, Serialize};
use std::path::{Path, PathBuf};
use std::sync::atomic::AtomicU64;
use std::sync::{mpsc, Arc, OnceLock, RwLock};
use std::thread;
use std::time::Duration;

static ENGINE: OnceLock<RwLock<BrowserEngine>> = OnceLock::new();
static ADBLOCKER: OnceLock<RwLock<Arc<AdBlocker>>> = OnceLock::new();
static ADBLOCK_COUNTER: OnceLock<Arc<AtomicU64>> = OnceLock::new();
static PERSIST_TX: OnceLock<mpsc::Sender<PersistMsg>> = OnceLock::new();

enum PersistMsg {
    AppendWal {
        cmd_json: String,
    },
    FlushSnapshotNow,
    MarkDirty,
    RequestFlush {
        reply: mpsc::Sender<()>,
    },
}

fn adblock_counter() -> Arc<AtomicU64> {
    Arc::clone(ADBLOCK_COUNTER.get_or_init(|| Arc::new(AtomicU64::new(0))))
}

fn get_adblocker_snapshot() -> Option<Arc<AdBlocker>> {
    ADBLOCKER
        .get()
        .and_then(|l| l.read().ok().map(|g| Arc::clone(&g)))
}

fn replace_adblocker(enabled: bool, custom_domains: Vec<String>, whitelist: Vec<String>) {
    let next = Arc::new(AdBlocker::with_counter(
        enabled,
        custom_domains,
        whitelist,
        adblock_counter(),
    ));
    if let Some(lock) = ADBLOCKER.get() {
        if let Ok(mut guard) = lock.write() {
            *guard = next;
        }
    } else {
        let _ = ADBLOCKER.set(RwLock::new(next));
    }
}

fn flush_latest_snapshot(
    state_path: &Path,
    wal_path: &Path,
    wal_entries: &mut usize,
    snapshot_dirty: &mut bool,
) {
    let Some(lock) = ENGINE.get() else {
        return;
    };
    let latest = match lock.read() {
        Ok(g) => g.state.clone(),
        Err(_) => return,
    };
    if latest.save_to_path_with_backup(state_path, true).is_ok() {
        truncate_wal(wal_path);
        *wal_entries = 0;
        *snapshot_dirty = false;
    }
}

fn start_persist_worker(state_path: PathBuf) -> mpsc::Sender<PersistMsg> {
    let wal_path = state_path.with_extension("wal");
    let (tx, rx) = mpsc::channel::<PersistMsg>();
    let _ = thread::Builder::new()
        .name("sleipnir-persist".to_string())
        .spawn(move || {
            let mut wal_entries: usize = 0;
            let mut snapshot_dirty = false;
            let debounce = Duration::from_millis(200);

            loop {
                let msg = if snapshot_dirty {
                    match rx.recv_timeout(debounce) {
                        Ok(m) => m,
                        Err(mpsc::RecvTimeoutError::Timeout) => {
                            flush_latest_snapshot(
                                &state_path,
                                &wal_path,
                                &mut wal_entries,
                                &mut snapshot_dirty,
                            );
                            continue;
                        }
                        Err(mpsc::RecvTimeoutError::Disconnected) => break,
                    }
                } else {
                    match rx.recv() {
                        Ok(m) => m,
                        Err(_) => break,
                    }
                };

                match msg {
                    PersistMsg::AppendWal { cmd_json } => {
                        if let Ok(bytes) = append_wal_record(&wal_path, &cmd_json) {
                            wal_entries += 1;
                            if wal_entries >= WAL_COMPACT_ENTRIES || bytes >= WAL_COMPACT_BYTES {
                                snapshot_dirty = true;
                            }
                        }
                    }
                    PersistMsg::FlushSnapshotNow => {
                        flush_latest_snapshot(
                            &state_path,
                            &wal_path,
                            &mut wal_entries,
                            &mut snapshot_dirty,
                        );
                    }
                    PersistMsg::MarkDirty => {
                        snapshot_dirty = true;
                    }
                    PersistMsg::RequestFlush { reply } => {
                        if snapshot_dirty || wal_entries > 0 {
                            flush_latest_snapshot(
                                &state_path,
                                &wal_path,
                                &mut wal_entries,
                                &mut snapshot_dirty,
                            );
                        }
                        let _ = reply.send(());
                    }
                }
            }
        });
    tx
}

pub struct BrowserEngine {
    pub state_path: PathBuf,
    pub wal_path: PathBuf,
    pub state: BrowserState,
    // Keep a local mirror only for unit tests that run outside global ADBLOCKER
    pub local_adblocker: Option<Arc<AdBlocker>>,
}

impl BrowserEngine {
    pub fn init(storage_path: PathBuf) -> Self {
        Self::init_internal(storage_path, false).0
    }

    /// Initializes the engine. When `defer_compact` is true (used on Android cold start),
    /// skips synchronous `fsync` compaction and returns `true` as the second tuple element
    /// so the background persist worker can compact asynchronously.
    fn init_internal(storage_path: PathBuf, defer_compact: bool) -> (Self, bool) {
        let state_path = storage_path.join("state.json");
        let wal_path = storage_path.join("state.wal");
        let (state, needs_persist, loaded_from_primary) =
            BrowserState::load_from_path_detailed(&state_path);
        let mut engine = Self {
            state_path,
            wal_path,
            state,
            local_adblocker: None,
        };
        let wal_records = read_wal_records(&engine.wal_path);
        let replayed = !wal_records.is_empty();
        for rec in wal_records {
            let _ = engine.apply_command_str(&rec, true, false);
        }
        let needs_compact = needs_persist || replayed;
        if needs_compact && !defer_compact {
            // Never overwrite `.bak` with a corrupted primary `state.json`
            if engine
                .state
                .save_to_path_with_backup(&engine.state_path, loaded_from_primary || replayed)
                .is_ok()
            {
                truncate_wal(&engine.wal_path);
            }
            return (engine, false);
        }
        (engine, needs_compact)
    }

    pub fn persist(&self) -> Result<(), String> {
        let res = self.state.save_to_path(&self.state_path);
        if res.is_ok() {
            truncate_wal(&self.wal_path);
        }
        res
    }

    fn current_adblocker(&self) -> Option<Arc<AdBlocker>> {
        if let Some(a) = &self.local_adblocker {
            return Some(Arc::clone(a));
        }
        get_adblocker_snapshot()
    }

    fn adblock_blocked_count(&self) -> u64 {
        self.current_adblocker()
            .map(|a| a.blocked_count())
            .unwrap_or(0)
    }

    fn sync_adblocker(&mut self) {
        let next = Arc::new(AdBlocker::with_counter(
            self.state.settings.adblock_enabled,
            self.state.adblock_custom_domains.clone(),
            self.state.adblock_whitelist.clone(),
            adblock_counter(),
        ));
        if self.local_adblocker.is_some() {
            self.local_adblocker = Some(next);
        } else {
            replace_adblocker(
                self.state.settings.adblock_enabled,
                self.state.adblock_custom_domains.clone(),
                self.state.adblock_whitelist.clone(),
            );
        }
    }

    fn enqueue_persist(&self, cmd_json: &str, force_snapshot: bool) {
        if let Some(tx) = PERSIST_TX.get() {
            if force_snapshot {
                let _ = tx.send(PersistMsg::FlushSnapshotNow);
            } else {
                let _ = tx.send(PersistMsg::AppendWal {
                    cmd_json: cmd_json.to_string(),
                });
            }
        } else {
            let _ = self.persist();
        }
    }

    fn mark_persist_dirty(&self) {
        if let Some(tx) = PERSIST_TX.get() {
            let _ = tx.send(PersistMsg::MarkDirty);
        }
    }
}

#[derive(Debug, Deserialize)]
#[serde(tag = "cmd", rename_all = "snake_case")]
enum Command {
    GetState,
    GetHistory,
    SaveState,
    OpenTab {
        url: String,
        title: Option<String>,
        #[serde(default)]
        background: bool,
        #[serde(default)]
        incognito: bool,
        group_id: Option<u64>,
    },
    SelectTab {
        tab_id: u64,
    },
    SwitchRelativeTab {
        delta: isize,
        #[serde(default = "default_true")]
        persist: bool,
    },
    CloseTab {
        tab_id: u64,
        #[serde(default)]
        force: bool,
    },
    CloseOtherTabs {
        keep_tab_id: u64,
    },
    CloseAllTabsInGroup {
        group_id: u64,
    },
    RestoreClosedTab,
    ToggleProtectTab {
        tab_id: u64,
    },
    ToggleDesktopMode {
        tab_id: u64,
    },
    DuplicateTab {
        tab_id: u64,
    },
    UpdateTabMeta {
        tab_id: u64,
        url: Option<String>,
        title: Option<String>,
        #[serde(default)]
        record_history: bool,
    },
    UpdateTabScroll {
        tab_id: u64,
        scroll_y: i32,
    },
    CreateGroup {
        name: String,
        #[serde(default = "default_color")]
        color_hex: String,
    },
    SelectGroup {
        group_id: u64,
    },
    RenameGroup {
        group_id: u64,
        name: String,
    },
    DeleteGroup {
        group_id: u64,
    },
    MoveTabToGroup {
        tab_id: u64,
        target_group_id: u64,
    },
    AddBookmark {
        title: String,
        url: String,
        folder_id: Option<u64>,
    },
    UpdateBookmark {
        id: u64,
        title: String,
        url: String,
        folder_id: u64,
    },
    RemoveBookmark {
        id: u64,
    },
    CreateBookmarkFolder {
        name: String,
        parent_id: Option<u64>,
    },
    RemoveHistory {
        id: u64,
    },
    ClearHistory,
    AddSearchEngine {
        id: String,
        name: String,
        template_url: String,
    },
    RemoveSearchEngine {
        id: String,
    },
    UpdateSettings {
        adblock_enabled: Option<bool>,
        hold_and_go_enabled: Option<bool>,
        gesture_enabled: Option<bool>,
        gesture_pad_visible: Option<bool>,
        gesture_sensitivity: Option<f32>,
        tab_bar_bottom: Option<bool>,
        dark_mode: Option<bool>,
        max_active_webviews: Option<usize>,
        default_search_engine_id: Option<String>,
        homepage_url: Option<String>,
    },
    SetGestureMapping {
        pattern: String,
        action: GestureAction,
    },
    SetGestureToggle {
        key: String,
        enabled: bool,
    },
    ResetGestureMappings,
    ResetGestureToggles,
    ToggleWhitelistHost {
        host: String,
    },
    AddAdblockDomain {
        domain: String,
    },
    RemoveAdblockDomain {
        domain: String,
    },
    ExportBackup,
    ImportBackup {
        json: String,
        #[serde(default)]
        replace: bool,
    },
    ImportBookmarksHtml {
        html: String,
    },
}

fn default_true() -> bool {
    true
}

fn default_color() -> String {
    "#00B0FF".to_string()
}

/// Zero-allocation fast scan for top-level `"cmd"` key before acquiring RwLock.
/// Tracks brace depth and skips escaped JSON strings so nested values like `{"title":"\"cmd\":\"get_state\""}`
/// are never misclassified as read-only.
fn is_readonly_cmd(cmd_json: &str) -> bool {
    let bytes = cmd_json.as_bytes();
    let len = bytes.len();
    let mut i = 0usize;
    let mut depth = 0i32;
    let mut in_str = false;
    let mut escape = false;

    while i < len {
        let b = bytes[i];
        if in_str {
            if escape {
                escape = false;
            } else if b == b'\\' {
                escape = true;
            } else if b == b'"' {
                in_str = false;
            }
            i += 1;
            continue;
        }
        match b {
            b'{' => {
                depth += 1;
                i += 1;
            }
            b'}' => {
                depth -= 1;
                i += 1;
            }
            b'"' if depth == 1 => {
                let key_start = i + 1;
                let mut k = key_start;
                let mut key_esc = false;
                while k < len {
                    let kb = bytes[k];
                    if key_esc {
                        key_esc = false;
                    } else if kb == b'\\' {
                        key_esc = true;
                    } else if kb == b'"' {
                        break;
                    }
                    k += 1;
                }
                if k >= len {
                    return false;
                }
                let is_cmd_key = &bytes[key_start..k] == b"cmd";
                i = k + 1;
                if is_cmd_key {
                    while i < len && bytes[i].is_ascii_whitespace() {
                        i += 1;
                    }
                    if i >= len || bytes[i] != b':' {
                        return false;
                    }
                    i += 1;
                    while i < len && bytes[i].is_ascii_whitespace() {
                        i += 1;
                    }
                    if i >= len || bytes[i] != b'"' {
                        return false;
                    }
                    let val_start = i + 1;
                    let mut v = val_start;
                    while v < len && bytes[v] != b'"' && bytes[v] != b'\\' {
                        v += 1;
                    }
                    if v >= len || bytes[v] != b'"' {
                        return false;
                    }
                    let val = &bytes[val_start..v];
                    return val == b"get_state"
                        || val == b"get_history"
                        || val == b"export_backup";
                }
            }
            b'"' => {
                in_str = true;
                i += 1;
            }
            _ => {
                i += 1;
            }
        }
    }
    false
}

#[derive(Serialize)]
struct StateSummary<'a> {
    active_group_id: u64,
    groups: &'a [crate::state::TabGroup],
    tabs: &'a [crate::state::Tab],
    closed_tabs: &'a [crate::state::ClosedTab],
    bookmarks: &'a [BookmarkItem],
    bookmark_folders: &'a [BookmarkFolder],
    history_count: usize,
    search_engines: &'a [SearchEngine],
    settings: &'a crate::state::AppSettings,
    adblock_custom_domains: &'a [String],
    adblock_whitelist: &'a [String],
}

impl<'a> From<&'a BrowserState> for StateSummary<'a> {
    fn from(s: &'a BrowserState) -> Self {
        Self {
            active_group_id: s.active_group_id,
            groups: &s.groups,
            tabs: &s.tabs,
            closed_tabs: &s.closed_tabs,
            bookmarks: &s.bookmarks,
            bookmark_folders: &s.bookmark_folders,
            history_count: s.history.len(),
            search_engines: &s.search_engines,
            settings: &s.settings,
            adblock_custom_domains: &s.adblock_custom_domains,
            adblock_whitelist: &s.adblock_whitelist,
        }
    }
}

#[derive(Serialize)]
struct DispatchResponse<'a> {
    ok: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    error: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    data: Option<serde_json::Value>,
    state: StateSummary<'a>,
    adblock_blocked_count: u64,
}

#[derive(Serialize)]
struct LiteResponse {
    ok: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    error: Option<String>,
}

impl BrowserEngine {
    fn dispatch_readonly_json(&self, cmd_json: &str, lite: bool) -> Result<String, String> {
        let cmd: Command = serde_json::from_str(cmd_json)
            .map_err(|e| format!("Invalid command JSON: {e}"))?;
        let mut ok = true;
        let mut error: Option<String> = None;
        let mut data: Option<serde_json::Value> = None;

        match cmd {
            Command::GetState => {}
            Command::GetHistory => {
                data = Some(serde_json::json!({ "history": self.state.history }));
            }
            Command::ExportBackup => match export_backup_json(&self.state) {
                Ok(json_str) => {
                    data = Some(serde_json::json!({ "backup_json": json_str }));
                }
                Err(e) => {
                    ok = false;
                    error = Some(e);
                }
            },
            _ => return Err("not a readonly command".to_string()),
        }

        if lite {
            return serde_json::to_string(&LiteResponse { ok, error }).map_err(|e| e.to_string());
        }
        let resp = DispatchResponse {
            ok,
            error,
            data,
            state: StateSummary::from(&self.state),
            adblock_blocked_count: self.adblock_blocked_count(),
        };
        serde_json::to_string(&resp).map_err(|e| e.to_string())
    }

    fn dispatch_command_json(&mut self, cmd_json: &str, lite: bool) -> Result<String, String> {
        self.apply_command_str(cmd_json, lite, true)
    }

    fn apply_command_str(
        &mut self,
        cmd_json: &str,
        lite: bool,
        persist_changes: bool,
    ) -> Result<String, String> {
        let parsed: Result<Command, _> = serde_json::from_str(cmd_json);
        let cmd = match parsed {
            Ok(c) => c,
            Err(e) => {
                if lite {
                    return serde_json::to_string(&LiteResponse {
                        ok: false,
                        error: Some(format!("Invalid command JSON: {e}")),
                    })
                    .map_err(|se| se.to_string());
                }
                let resp = DispatchResponse {
                    ok: false,
                    error: Some(format!("Invalid command JSON: {e}")),
                    data: None,
                    state: StateSummary::from(&self.state),
                    adblock_blocked_count: self.adblock_blocked_count(),
                };
                return serde_json::to_string(&resp).map_err(|se| se.to_string());
            }
        };

        let mut ok = true;
        let mut error: Option<String> = None;
        let mut data: Option<serde_json::Value> = None;
        let mut should_persist = false;
        let mut force_snapshot = false;
        let mut adblock_dirty = false;

        match cmd {
            Command::GetState => {}
            Command::GetHistory => {
                data = Some(serde_json::json!({ "history": self.state.history }));
            }
            Command::SaveState => {
                should_persist = true;
                force_snapshot = true;
            }
            Command::OpenTab {
                url,
                title,
                background,
                incognito,
                group_id,
            } => {
                let tid = self
                    .state
                    .open_tab(url, title, background, incognito, group_id);
                data = Some(serde_json::json!({ "tab_id": tid }));
                if !incognito {
                    should_persist = true;
                }
            }
            Command::SelectTab { tab_id } => {
                ok = self.state.select_tab(tab_id);
                if !ok {
                    error = Some("Tab not found".to_string());
                } else {
                    should_persist = true;
                }
            }
            Command::SwitchRelativeTab { delta, persist } => {
                if let Some(tid) = self.state.switch_relative_tab(delta) {
                    data = Some(serde_json::json!({ "tab_id": tid }));
                    should_persist = persist;
                } else {
                    ok = false;
                    error = Some("No tabs in group".to_string());
                }
            }
            Command::CloseTab { tab_id, force } => match self.state.close_tab(tab_id, force) {
                Ok(closed) => {
                    data = Some(serde_json::json!({ "closed": closed }));
                    if closed {
                        should_persist = true;
                    }
                }
                Err(e) => {
                    ok = false;
                    error = Some(e);
                }
            },
            Command::CloseOtherTabs { keep_tab_id } => {
                let count = self.state.close_other_tabs(keep_tab_id);
                data = Some(serde_json::json!({ "closed_count": count }));
                should_persist = true;
            }
            Command::CloseAllTabsInGroup { group_id } => {
                let count = self.state.close_all_tabs_in_group(group_id);
                data = Some(serde_json::json!({ "closed_count": count }));
                should_persist = true;
            }
            Command::RestoreClosedTab => {
                if let Some(tid) = self.state.restore_closed_tab() {
                    data = Some(serde_json::json!({ "tab_id": tid }));
                    should_persist = true;
                } else {
                    ok = false;
                    error = Some("復元できるタブがありません".to_string());
                }
            }
            Command::ToggleProtectTab { tab_id } => {
                if let Some(prot) = self.state.toggle_protect_tab(tab_id) {
                    data = Some(serde_json::json!({ "is_protected": prot }));
                    should_persist = true;
                } else {
                    ok = false;
                    error = Some("Tab not found".to_string());
                }
            }
            Command::ToggleDesktopMode { tab_id } => {
                if let Some(dm) = self.state.toggle_desktop_mode(tab_id) {
                    data = Some(serde_json::json!({ "desktop_mode": dm }));
                    should_persist = true;
                } else {
                    ok = false;
                    error = Some("Tab not found".to_string());
                }
            }
            Command::DuplicateTab { tab_id } => {
                if let Some(src) = self.state.tabs.iter().find(|t| t.id == tab_id).cloned() {
                    let tid = self.state.open_tab(
                        src.url,
                        Some(src.title),
                        false,
                        src.is_incognito,
                        Some(src.group_id),
                    );
                    data = Some(serde_json::json!({ "tab_id": tid }));
                    if !src.is_incognito {
                        should_persist = true;
                    }
                } else {
                    ok = false;
                    error = Some("Tab not found".to_string());
                }
            }
            Command::UpdateTabMeta {
                tab_id,
                url,
                title,
                record_history,
            } => {
                self.state
                    .update_tab_meta(tab_id, url, title, record_history);
                if record_history {
                    should_persist = true;
                }
            }
            Command::UpdateTabScroll { tab_id, scroll_y } => {
                if let Some(t) = self.state.tabs.iter_mut().find(|t| t.id == tab_id) {
                    let clamped = scroll_y.max(0);
                    if t.scroll_y != clamped {
                        t.scroll_y = clamped;
                        if persist_changes && !t.is_incognito {
                            self.mark_persist_dirty();
                        }
                    }
                }
            }
            Command::CreateGroup { name, color_hex } => {
                let gid = self.state.create_group(name, color_hex);
                data = Some(serde_json::json!({ "group_id": gid }));
                should_persist = true;
            }
            Command::SelectGroup { group_id } => {
                ok = self.state.select_group(group_id);
                if !ok {
                    error = Some("Group not found".to_string());
                } else {
                    should_persist = true;
                }
            }
            Command::RenameGroup { group_id, name } => {
                ok = self.state.rename_group(group_id, &name);
                if ok {
                    should_persist = true;
                } else {
                    error = Some("Failed to rename group".to_string());
                }
            }
            Command::DeleteGroup { group_id } => {
                ok = self.state.delete_group(group_id);
                if ok {
                    should_persist = true;
                } else {
                    error = Some("最後のグループは削除できません".to_string());
                }
            }
            Command::MoveTabToGroup {
                tab_id,
                target_group_id,
            } => {
                ok = self.state.move_tab_to_group(tab_id, target_group_id);
                if ok {
                    should_persist = true;
                } else {
                    error = Some("Failed to move tab".to_string());
                }
            }
            Command::AddBookmark {
                title,
                url,
                folder_id,
            } => {
                let fid = folder_id.unwrap_or(1);
                let clean_url = url.trim().to_string();
                if clean_url.is_empty() {
                    ok = false;
                    error = Some("URL is empty".to_string());
                } else if let Some(existing) =
                    self.state.bookmarks.iter_mut().find(|b| b.url == clean_url)
                {
                    existing.title = if title.trim().is_empty() {
                        clean_url
                    } else {
                        title.trim().to_string()
                    };
                    existing.folder_id = fid;
                    data = Some(serde_json::json!({ "id": existing.id }));
                    should_persist = true;
                } else {
                    let id = self.state.alloc_id();
                    let clean_title = if title.trim().is_empty() {
                        clean_url.clone()
                    } else {
                        title.trim().to_string()
                    };
                    self.state.bookmarks.push(BookmarkItem {
                        id,
                        title: clean_title,
                        url: clean_url,
                        folder_id: fid,
                        created_at: now_unix_secs(),
                    });
                    data = Some(serde_json::json!({ "id": id }));
                    should_persist = true;
                }
            }
            Command::UpdateBookmark {
                id,
                title,
                url,
                folder_id,
            } => {
                if let Some(b) = self.state.bookmarks.iter_mut().find(|b| b.id == id) {
                    if !title.trim().is_empty() {
                        b.title = title.trim().to_string();
                    }
                    if !url.trim().is_empty() {
                        b.url = url.trim().to_string();
                    }
                    b.folder_id = folder_id;
                    should_persist = true;
                } else {
                    ok = false;
                    error = Some("Bookmark not found".to_string());
                }
            }
            Command::RemoveBookmark { id } => {
                let before = self.state.bookmarks.len();
                self.state.bookmarks.retain(|b| b.id != id);
                ok = self.state.bookmarks.len() < before;
                if ok {
                    should_persist = true;
                }
            }
            Command::CreateBookmarkFolder { name, parent_id } => {
                let clean = name.trim();
                if clean.is_empty() {
                    ok = false;
                    error = Some("Folder name is empty".to_string());
                } else {
                    let id = self.state.alloc_id();
                    self.state.bookmark_folders.push(BookmarkFolder {
                        id,
                        name: clean.to_string(),
                        parent_id,
                    });
                    data = Some(serde_json::json!({ "id": id }));
                    should_persist = true;
                }
            }
            Command::RemoveHistory { id } => {
                self.state.history.retain(|h| h.id != id);
                should_persist = true;
            }
            Command::ClearHistory => {
                self.state.history.clear();
                should_persist = true;
            }
            Command::AddSearchEngine {
                id,
                name,
                template_url,
            } => {
                let clean_id = id.trim().to_string();
                let clean_name = name.trim().to_string();
                let clean_tmpl = template_url.trim().to_string();
                if clean_id.is_empty()
                    || clean_name.is_empty()
                    || clean_tmpl.is_empty()
                    || !is_http_or_https(&clean_tmpl)
                {
                    ok = false;
                    error = Some("Invalid search engine".to_string());
                } else {
                    self.state.search_engines.retain(|s| s.id != clean_id);
                    self.state.search_engines.push(SearchEngine {
                        id: clean_id,
                        name: clean_name,
                        template_url: clean_tmpl,
                    });
                    should_persist = true;
                }
            }
            Command::RemoveSearchEngine { id } => {
                if self.state.search_engines.len() <= 1 {
                    ok = false;
                    error = Some("最後の検索エンジンは削除できません".to_string());
                } else {
                    self.state.search_engines.retain(|s| s.id != id);
                    if self.state.settings.default_search_engine_id == id {
                        if let Some(first) = self.state.search_engines.first() {
                            self.state.settings.default_search_engine_id = first.id.clone();
                        }
                    }
                    should_persist = true;
                }
            }
            Command::UpdateSettings {
                adblock_enabled,
                hold_and_go_enabled,
                gesture_enabled,
                gesture_pad_visible,
                gesture_sensitivity,
                tab_bar_bottom,
                dark_mode,
                max_active_webviews,
                default_search_engine_id,
                homepage_url,
            } => {
                if let Some(v) = adblock_enabled {
                    self.state.settings.adblock_enabled = v;
                    adblock_dirty = true;
                }
                if let Some(v) = hold_and_go_enabled {
                    self.state.settings.hold_and_go_enabled = v;
                }
                if let Some(v) = gesture_enabled {
                    self.state.settings.gesture_enabled = v;
                }
                if let Some(v) = gesture_pad_visible {
                    self.state.settings.gesture_pad_visible = v;
                }
                if let Some(v) = gesture_sensitivity {
                    self.state.settings.gesture_sensitivity = v.clamp(0.4, 2.5);
                }
                if let Some(v) = tab_bar_bottom {
                    self.state.settings.tab_bar_bottom = v;
                }
                if let Some(v) = dark_mode {
                    self.state.settings.dark_mode = v;
                }
                if let Some(v) = max_active_webviews {
                    self.state.settings.max_active_webviews = v.clamp(2, 8);
                }
                if let Some(v) = default_search_engine_id {
                    if self.state.search_engines.iter().any(|s| s.id == v) {
                        self.state.settings.default_search_engine_id = v;
                    }
                }
                if let Some(v) = homepage_url {
                    let trimmed = v.trim();
                    if is_safe_web_url(trimmed) {
                        self.state.settings.homepage_url = trimmed.to_string();
                    } else {
                        ok = false;
                        error = Some("Invalid homepage URL".to_string());
                    }
                }
                should_persist = true;
            }
            Command::SetGestureMapping { pattern, action } => {
                let key = pattern.trim().to_ascii_uppercase();
                let no_consecutive_dup = key.as_bytes().windows(2).all(|w| w[0] != w[1]);
                let is_official = matches!(
                    key.as_str(),
                    "L" | "R"
                        | "UL"
                        | "UR"
                        | "DR"
                        | "DRDR"
                        | "DRU"
                        | "DL"
                        | "CIRCLE"
                        | "CIRCLE2"
                        | "S"
                        | "UD_BOTTOM"
                        | "DIAG_TR"
                        | "DIAG_BL"
                );
                let valid = is_official
                    || (!key.is_empty()
                        && key.len() <= 4
                        && no_consecutive_dup
                        && key.chars().all(|c| matches!(c, 'U' | 'D' | 'L' | 'R')));
                if !is_official && action == GestureAction::None {
                    self.state.settings.gesture_map.remove(&key);
                    self.state.settings.gesture_map_version =
                        crate::state::CURRENT_GESTURE_MAP_VERSION;
                    should_persist = true;
                } else if valid {
                    self.state.settings.gesture_map.insert(key, action);
                    self.state.settings.gesture_map_version =
                        crate::state::CURRENT_GESTURE_MAP_VERSION;
                    should_persist = true;
                } else {
                    ok = false;
                    error = Some("Invalid gesture pattern".to_string());
                }
            }
            Command::SetGestureToggle { key, enabled } => {
                let clean = key.trim().to_ascii_lowercase();
                if GESTURE_TOGGLE_KEYS.contains(&clean.as_str()) {
                    self.state.settings.gesture_toggles.insert(clean, enabled);
                    should_persist = true;
                } else {
                    ok = false;
                    error = Some("Invalid gesture toggle key".to_string());
                }
            }
            Command::ResetGestureMappings => {
                self.state.settings.gesture_map = crate::gesture::default_gesture_map();
                self.state.settings.gesture_toggles = default_gesture_toggles();
                self.state.settings.gesture_sensitivity = 1.0;
                self.state.settings.gesture_map_version =
                    crate::state::CURRENT_GESTURE_MAP_VERSION;
                should_persist = true;
                force_snapshot = true;
            }
            Command::ResetGestureToggles => {
                self.state.settings.gesture_toggles = default_gesture_toggles();
                should_persist = true;
            }
            Command::ToggleWhitelistHost { host } => {
                let h = host.trim().to_ascii_lowercase();
                let whitelisted = if h.is_empty() {
                    false
                } else if let Some(pos) =
                    self.state.adblock_whitelist.iter().position(|x| x == &h)
                {
                    self.state.adblock_whitelist.remove(pos);
                    false
                } else {
                    self.state.adblock_whitelist.push(h);
                    self.state.adblock_whitelist.sort();
                    true
                };
                adblock_dirty = true;
                data = Some(serde_json::json!({ "whitelisted": whitelisted }));
                should_persist = true;
            }
            Command::AddAdblockDomain { domain } => {
                let d = domain.trim().to_ascii_lowercase();
                if !d.is_empty() && !self.state.adblock_custom_domains.contains(&d) {
                    self.state.adblock_custom_domains.push(d);
                    self.state.adblock_custom_domains.sort();
                    adblock_dirty = true;
                    should_persist = true;
                }
            }
            Command::RemoveAdblockDomain { domain } => {
                let d = domain.trim().to_ascii_lowercase();
                let before = self.state.adblock_custom_domains.len();
                self.state.adblock_custom_domains.retain(|x| x != &d);
                if self.state.adblock_custom_domains.len() != before {
                    adblock_dirty = true;
                    should_persist = true;
                }
            }
            Command::ExportBackup => match export_backup_json(&self.state) {
                Ok(json_str) => {
                    data = Some(serde_json::json!({ "backup_json": json_str }));
                }
                Err(e) => {
                    ok = false;
                    error = Some(e);
                }
            },
            Command::ImportBackup { json, replace } => {
                match import_backup_json(&mut self.state, &json, replace) {
                    Ok(summary) => {
                        adblock_dirty = true;
                        data = serde_json::to_value(summary).ok();
                        should_persist = true;
                        force_snapshot = true;
                    }
                    Err(e) => {
                        ok = false;
                        error = Some(e);
                    }
                }
            }
            Command::ImportBookmarksHtml { html } => {
                match import_bookmarks_html(&mut self.state, &html) {
                    Ok(summary) => {
                        data = serde_json::to_value(summary).ok();
                        should_persist = true;
                        force_snapshot = true;
                    }
                    Err(e) => {
                        ok = false;
                        error = Some(e);
                    }
                }
            }
        }

        if adblock_dirty && persist_changes {
            self.sync_adblocker();
        }
        if should_persist && persist_changes {
            self.enqueue_persist(cmd_json, force_snapshot);
        }

        if lite {
            return serde_json::to_string(&LiteResponse { ok, error }).map_err(|e| e.to_string());
        }

        let resp = DispatchResponse {
            ok,
            error,
            data,
            state: StateSummary::from(&self.state),
            adblock_blocked_count: self.adblock_blocked_count(),
        };
        serde_json::to_string(&resp).map_err(|e| e.to_string())
    }
}

fn to_jstring(env: &mut JNIEnv, s: &str) -> jstring {
    if env.exception_check().unwrap_or(false) {
        let _ = env.exception_clear();
    }
    env.new_string(s)
        .map(|js| js.into_raw())
        .unwrap_or_else(|_| {
            let _ = env.exception_clear();
            std::ptr::null_mut()
        })
}

fn error_json(msg: &str) -> String {
    serde_json::json!({ "ok": false, "error": msg }).to_string()
}

fn get_string(env: &mut JNIEnv, s: &JString) -> Option<String> {
    if s.is_null() {
        return None;
    }
    if env.exception_check().unwrap_or(false) {
        let _ = env.exception_clear();
        return None;
    }
    match env.get_string(s) {
        Ok(js) => Some(js.into()),
        Err(_) => {
            let _ = env.exception_clear();
            None
        }
    }
}

fn ensure_engine_and_workers(path: &Path) -> &'static RwLock<BrowserEngine> {
    ENGINE.get_or_init(|| {
        // Defer WAL compaction to the background persist worker so cold start never blocks on fsync.
        let (engine, needs_compact) = BrowserEngine::init_internal(path.to_path_buf(), true);
        replace_adblocker(
            engine.state.settings.adblock_enabled,
            engine.state.adblock_custom_domains.clone(),
            engine.state.adblock_whitelist.clone(),
        );
        let tx = start_persist_worker(engine.state_path.clone());
        if needs_compact {
            let _ = tx.send(PersistMsg::MarkDirty);
        }
        let _ = PERSIST_TX.set(tx);
        RwLock::new(engine)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_sleipnir_RustBridge_nativeInit<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    storage_path: JString<'local>,
) -> jstring {
    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let path_str = get_string(&mut env, &storage_path).unwrap_or_default();
        let path = PathBuf::from(path_str);
        let lock = ensure_engine_and_workers(&path);
        let guard = lock.read().map_err(|_| "lock poisoned".to_string())?;
        let resp = DispatchResponse {
            ok: true,
            error: None,
            data: None,
            state: StateSummary::from(&guard.state),
            adblock_blocked_count: guard.adblock_blocked_count(),
        };
        serde_json::to_string(&resp).map_err(|e| e.to_string())
    }));

    match result {
        Ok(Ok(json)) => to_jstring(&mut env, &json),
        Ok(Err(e)) => to_jstring(&mut env, &error_json(&e)),
        Err(_) => to_jstring(&mut env, &error_json("panic in nativeInit")),
    }
}

fn dispatch_jni(env: &mut JNIEnv, command_json: &JString, lite: bool) -> jstring {
    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let cmd_str = get_string(env, command_json).unwrap_or_default();
        let lock = ENGINE
            .get()
            .ok_or_else(|| "Engine not initialized".to_string())?;
        if is_readonly_cmd(&cmd_str) {
            let guard = lock.read().map_err(|_| "lock poisoned".to_string())?;
            guard.dispatch_readonly_json(&cmd_str, lite)
        } else {
            let mut guard = lock.write().map_err(|_| "lock poisoned".to_string())?;
            guard.dispatch_command_json(&cmd_str, lite)
        }
    }));

    match result {
        Ok(Ok(json)) => to_jstring(env, &json),
        Ok(Err(e)) => to_jstring(env, &error_json(&e)),
        Err(_) => to_jstring(env, &error_json("panic in nativeDispatch")),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_sleipnir_RustBridge_nativeDispatch<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    command_json: JString<'local>,
) -> jstring {
    dispatch_jni(&mut env, &command_json, false)
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_sleipnir_RustBridge_nativeDispatchLite<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    command_json: JString<'local>,
) -> jstring {
    dispatch_jni(&mut env, &command_json, true)
}

// =========================================================================
// Zero-JSON Direct Primitive JNI Exports (Hot-Path State Mutations)
// =========================================================================

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_sleipnir_RustBridge_nativeSelectTab<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    tab_id: jlong,
) -> jboolean {
    if tab_id < 0 {
        return JNI_FALSE;
    }
    let Some(lock) = ENGINE.get() else {
        return JNI_FALSE;
    };
    let Ok(mut guard) = lock.write() else {
        return JNI_FALSE;
    };
    let tid = tab_id as u64;
    if guard.state.select_tab(tid) {
        let is_incog = guard
            .state
            .tabs
            .iter()
            .find(|t| t.id == tid)
            .map(|t| t.is_incognito)
            .unwrap_or(false);
        if !is_incog {
            guard.mark_persist_dirty();
        }
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_sleipnir_RustBridge_nativeSwitchRelativeTab<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    delta: jint,
    persist: jboolean,
) -> jlong {
    let Some(lock) = ENGINE.get() else {
        return -1;
    };
    let Ok(mut guard) = lock.write() else {
        return -1;
    };
    if let Some(tid) = guard.state.switch_relative_tab(delta as isize) {
        if persist == JNI_TRUE {
            let is_incog = guard
                .state
                .tabs
                .iter()
                .find(|t| t.id == tid)
                .map(|t| t.is_incognito)
                .unwrap_or(false);
            if !is_incog {
                guard.mark_persist_dirty();
            }
        }
        tid as jlong
    } else {
        -1
    }
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_sleipnir_RustBridge_nativeUpdateTabScroll<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    tab_id: jlong,
    scroll_y: jint,
) {
    if tab_id < 0 {
        return;
    }
    let Some(lock) = ENGINE.get() else {
        return;
    };
    let Ok(mut guard) = lock.write() else {
        return;
    };
    let tid = tab_id as u64;
    let clamped = scroll_y.max(0);
    let mut dirty = false;
    if let Some(t) = guard.state.tabs.iter_mut().find(|t| t.id == tid) {
        if t.scroll_y != clamped {
            t.scroll_y = clamped;
            if !t.is_incognito {
                dirty = true;
            }
        }
    }
    if dirty {
        guard.mark_persist_dirty();
    }
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_sleipnir_RustBridge_nativeUpdateTabMeta<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    tab_id: jlong,
    url: JString<'local>,
    title: JString<'local>,
    record_history: jboolean,
) {
    if tab_id < 0 {
        return;
    }
    let url_opt = get_string(&mut env, &url);
    let title_opt = get_string(&mut env, &title);
    let Some(lock) = ENGINE.get() else {
        return;
    };
    let Ok(mut guard) = lock.write() else {
        return;
    };
    let rec = record_history == JNI_TRUE;
    let tid = tab_id as u64;
    let is_incog = guard
        .state
        .tabs
        .iter()
        .find(|t| t.id == tid)
        .map(|t| t.is_incognito)
        .unwrap_or(false);
    guard
        .state
        .update_tab_meta(tid, url_opt, title_opt, rec && !is_incog);
    if rec && !is_incog {
        guard.mark_persist_dirty();
    }
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_sleipnir_RustBridge_nativeFlushState<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    timeout_ms: jlong,
) -> jboolean {
    let Some(tx) = PERSIST_TX.get() else {
        return JNI_FALSE;
    };
    let (reply_tx, reply_rx) = mpsc::channel();
    if tx.send(PersistMsg::RequestFlush { reply: reply_tx }).is_err() {
        return JNI_FALSE;
    }
    let ms = timeout_ms.clamp(0, 1000) as u64;
    if reply_rx.recv_timeout(Duration::from_millis(ms)).is_ok() {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

/// Completely decoupled from `ENGINE` lock: reads only the immutable `Arc<AdBlocker>`.
#[no_mangle]
pub extern "system" fn Java_com_shinsuke_sleipnir_RustBridge_nativeShouldBlockUrl<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    url: JString<'local>,
    page_host: JString<'local>,
) -> jboolean {
    let Some(blocker) = get_adblocker_snapshot() else {
        return JNI_FALSE;
    };
    let req_url = get_string(&mut env, &url).unwrap_or_default();
    let host = get_string(&mut env, &page_host).unwrap_or_default();
    if blocker.should_block(&req_url, &host) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_sleipnir_RustBridge_nativeIsAdblockEnabled<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jboolean {
    let enabled = get_adblocker_snapshot()
        .map(|b| b.is_enabled())
        .unwrap_or(false);
    if enabled {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

/// Exports the 16KB Bloom filter words (2048 longs) for zero-JNI fast-path rejection in Kotlin.
#[no_mangle]
pub extern "system" fn Java_com_shinsuke_sleipnir_RustBridge_nativeGetAdblockBloom<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jlongArray {
    let Some(blocker) = get_adblocker_snapshot() else {
        return std::ptr::null_mut();
    };
    let words = blocker.export_bloom_words();
    let mut buf = [0i64; BLOOM_WORDS];
    for (dst, &src) in buf.iter_mut().zip(words.iter()) {
        *dst = src as i64;
    }
    let Ok(arr) = env.new_long_array(BLOOM_WORDS as i32) else {
        return std::ptr::null_mut();
    };
    if env.set_long_array_region(&arr, 0, &buf).is_err() {
        return std::ptr::null_mut();
    }
    arr.into_raw()
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_sleipnir_RustBridge_nativeRecognizeGesture<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    points_flat: JFloatArray<'local>,
) -> jstring {
    recognize_gesture_jni(&mut env, &points_flat, 360.0, 720.0, false)
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_sleipnir_RustBridge_nativeRecognizeGestureWithBounds<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    points_flat: JFloatArray<'local>,
    view_w_dp: jfloat,
    view_h_dp: jfloat,
) -> jstring {
    recognize_gesture_jni(&mut env, &points_flat, view_w_dp, view_h_dp, false)
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_sleipnir_RustBridge_nativeRecognizeGestureForRecord<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    points_flat: JFloatArray<'local>,
    view_w_dp: jfloat,
    view_h_dp: jfloat,
) -> jstring {
    recognize_gesture_jni(&mut env, &points_flat, view_w_dp, view_h_dp, true)
}

fn recognize_gesture_jni<'local>(
    env: &mut JNIEnv<'local>,
    points_flat: &JFloatArray<'local>,
    view_w_dp: f32,
    view_h_dp: f32,
    allow_disabled_for_record: bool,
) -> jstring {
    let result: Result<String, String> = (|| {
        if points_flat.is_null() {
            return Ok(
                "{\"pattern\":\"\",\"action\":\"none\",\"label\":\"未割り当て\"}".to_string(),
            );
        }
        if env.exception_check().unwrap_or(false) {
            return Err("pending JNI exception".to_string());
        }
        let len = env.get_array_length(points_flat).unwrap_or(0).max(0) as usize;
        if len < 4 || len > 1024 || len % 2 != 0 {
            return Ok(
                "{\"pattern\":\"\",\"action\":\"none\",\"label\":\"未割り当て\"}".to_string(),
            );
        }
        let mut buf = vec![0.0_f32; len];
        env.get_float_array_region(points_flat, 0, &mut buf)
            .map_err(|e| format!("get_float_array_region failed: {e}"))?;
        let lock = ENGINE
            .get()
            .ok_or_else(|| "Engine not initialized".to_string())?;
        let guard = lock.read().map_err(|_| "lock poisoned".to_string())?;
        let res = recognize_sleipnir_gesture(
            &buf,
            view_w_dp,
            view_h_dp,
            guard.state.settings.gesture_sensitivity,
            &guard.state.settings.gesture_map,
            &guard.state.settings.gesture_toggles,
            allow_disabled_for_record,
        );
        serde_json::to_string(&res).map_err(|e| e.to_string())
    })();

    match result {
        Ok(json) => to_jstring(env, &json),
        Err(_) => to_jstring(
            env,
            "{\"pattern\":\"\",\"action\":\"none\",\"label\":\"未割り当て\"}",
        ),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_sleipnir_RustBridge_nativeNormalizeInput<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    input: JString<'local>,
) -> jstring {
    let raw = get_string(&mut env, &input).unwrap_or_default();
    let tmpl = if let Some(lock) = ENGINE.get() {
        lock.read()
            .map(|g| g.state.active_search_template())
            .unwrap_or_else(|_| "https://www.google.com/search?q=%s".to_string())
    } else {
        "https://www.google.com/search?q=%s".to_string()
    };
    let out = normalize_input(&raw, &tmpl);
    to_jstring(&mut env, &out)
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_sleipnir_RustBridge_nativeGetAdblockCount<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jlong {
    adblock_counter().load(std::sync::atomic::Ordering::Relaxed) as jlong
}

// =========================================================================
// High-speed Image Cache & Site Rules JNI (Pixiv / X static CDNs)
// =========================================================================

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_sleipnir_RustBridge_nativeInitImgCache<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    cache_dir: JString<'local>,
) {
    if let Some(dir) = get_string(&mut env, &cache_dir) {
        if !dir.is_empty() {
            img_cache::init_img_cache(PathBuf::from(dir));
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_sleipnir_RustBridge_nativeIsCacheableImageUrl<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    url: JString<'local>,
) -> jboolean {
    let Some(u) = get_string(&mut env, &url) else {
        return JNI_FALSE;
    };
    if site_rules::is_supported_image_host(&u) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_sleipnir_RustBridge_nativeRewriteImageUrl<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    url: JString<'local>,
) -> jstring {
    let Some(u) = get_string(&mut env, &url) else {
        return std::ptr::null_mut();
    };
    match site_rules::rewrite_image_url_for_webview(&u) {
        Some(rewritten) => to_jstring(&mut env, &rewritten),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_sleipnir_RustBridge_nativeGetCachedImagePath<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    url: JString<'local>,
) -> jstring {
    let Some(mgr) = img_cache::get_img_cache() else {
        return std::ptr::null_mut();
    };
    let Some(u) = get_string(&mut env, &url) else {
        return std::ptr::null_mut();
    };
    match mgr.get_cached_disk_path(&u) {
        Some(path) => to_jstring(&mut env, &path),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_sleipnir_RustBridge_nativeFetchImageBytes<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    url: JString<'local>,
) -> jbyteArray {
    let Some(mgr) = img_cache::get_img_cache() else {
        return std::ptr::null_mut();
    };
    let Some(u) = get_string(&mut env, &url) else {
        return std::ptr::null_mut();
    };
    let Some((arc, _mime)) = mgr.fetch_image(&u) else {
        return std::ptr::null_mut();
    };
    match env.byte_array_from_slice(&arc) {
        Ok(arr) => arr.into_raw(),
        Err(_) => {
            let _ = env.exception_clear();
            std::ptr::null_mut()
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_sleipnir_RustBridge_nativePrefetchImages<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    urls: JObjectArray<'local>,
    generation: jlong,
    high_priority: jboolean,
) {
    if urls.is_null() {
        return;
    }
    let Some(mgr) = img_cache::get_img_cache() else {
        return;
    };
    if env.exception_check().unwrap_or(false) {
        let _ = env.exception_clear();
        return;
    }
    let len = env.get_array_length(&urls).unwrap_or(0).clamp(0, 64);
    let mut list = Vec::with_capacity(len as usize);
    for i in 0..len {
        if let Ok(obj) = env.get_object_array_element(&urls, i) {
            let js = JString::from(obj);
            if let Some(s) = get_string(&mut env, &js) {
                if !s.is_empty() {
                    list.push(s);
                }
            }
        }
    }
    if !list.is_empty() {
        mgr.enqueue_prefetch(list, generation.max(0) as u64, high_priority == JNI_TRUE);
    }
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_sleipnir_RustBridge_nativeAdvancePrefetchGen<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jlong {
    img_cache::get_img_cache()
        .map(|m| m.advance_generation() as jlong)
        .unwrap_or(1)
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_sleipnir_RustBridge_nativeTrimImgCache<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    aggressive: jboolean,
) {
    if let Some(mgr) = img_cache::get_img_cache() {
        mgr.trim_ram(aggressive == JNI_TRUE);
    }
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_sleipnir_RustBridge_nativeClearImgCache<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) {
    if let Some(mgr) = img_cache::get_img_cache() {
        mgr.clear_all();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_engine_dispatch_lifecycle() {
        let dir = std::env::temp_dir().join(format!(
            "sleipnir_engine_test_{}_{}",
            std::process::id(),
            now_unix_secs()
        ));
        let _ = std::fs::remove_dir_all(&dir);
        let mut engine = BrowserEngine::init(dir.clone());
        engine.local_adblocker = Some(Arc::new(AdBlocker::new(true, vec![], vec![])));

        let r1_json = engine
            .dispatch_command_json(
                r#"{"cmd":"open_tab","url":"https://example.org","title":"Ex","background":false}"#,
                false,
            )
            .unwrap();
        let r1: serde_json::Value = serde_json::from_str(&r1_json).unwrap();
        assert_eq!(r1["ok"], true);
        let tid = r1["data"]["tab_id"].as_u64().unwrap();

        let r2_json = engine
            .dispatch_command_json(
                &format!(r#"{{"cmd":"toggle_protect_tab","tab_id":{tid}}}"#),
                false,
            )
            .unwrap();
        let r2: serde_json::Value = serde_json::from_str(&r2_json).unwrap();
        assert_eq!(r2["ok"], true);
        assert_eq!(r2["data"]["is_protected"], true);

        let r3_json = engine
            .dispatch_command_json(
                &format!(r#"{{"cmd":"close_tab","tab_id":{tid},"force":false}}"#),
                false,
            )
            .unwrap();
        let r3: serde_json::Value = serde_json::from_str(&r3_json).unwrap();
        assert_eq!(r3["ok"], true);
        assert_eq!(r3["data"]["closed"], false);

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn test_wal_append_replay_and_corruption_tolerance() {
        let dir = std::env::temp_dir().join(format!(
            "sleipnir_wal_test_{}_{}",
            std::process::id(),
            now_unix_secs()
        ));
        let _ = std::fs::remove_dir_all(&dir);
        let engine = BrowserEngine::init(dir.clone());
        engine.persist().unwrap();

        let wal_path = dir.join("state.wal");
        append_wal_record(
            &wal_path,
            r#"{"cmd":"open_tab","url":"https://wal.example/1","title":"WAL1","background":false}"#,
        )
        .unwrap();
        // Append corrupt trailing bytes
        {
            use std::io::Write;
            let mut f = std::fs::OpenOptions::new()
                .append(true)
                .open(&wal_path)
                .unwrap();
            f.write_all(b"GARBAGE").unwrap();
        }

        let reloaded = BrowserEngine::init(dir.clone());
        assert!(reloaded.state.tabs.iter().any(|t| t.url == "https://wal.example/1"));
        assert!(!wal_path.exists());

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn test_incognito_ephemeral_id_preserves_persistent_next_id() {
        let mut st = BrowserState::default();
        let before_next = st.next_id;
        let incog_id = st.open_tab("https://secret.example".to_string(), None, false, true, None);
        assert!(incog_id >= crate::state::EPHEMERAL_ID_BASE);
        assert_eq!(st.next_id, before_next);
        let normal_id = st.open_tab("https://normal.example".to_string(), None, false, false, None);
        assert_eq!(normal_id, before_next);
    }

    #[test]
    fn test_adblock_trailing_dot_and_group_delete_closed_tabs() {
        let blocker = AdBlocker::new(true, vec![], vec![]);
        assert!(blocker.should_block("https://doubleclick.net./ad.js", "news.example.com"));

        let mut st = BrowserState::default();
        let g2 = st.create_group("Sub".to_string(), "#FF0000".to_string());
        st.open_tab("https://keepme.example/page".to_string(), Some("Keep".to_string()), false, false, Some(g2));
        assert!(st.delete_group(g2));
        assert!(st.closed_tabs.iter().any(|c| c.url == "https://keepme.example/page"));
    }

    #[test]
    fn test_hot_path_json_vs_primitive_bench() {
        let dir = std::env::temp_dir().join(format!(
            "sleipnir_bench_test_{}_{}",
            std::process::id(),
            now_unix_secs()
        ));
        let _ = std::fs::remove_dir_all(&dir);
        let mut engine = BrowserEngine::init(dir.clone());
        engine.local_adblocker = Some(Arc::new(AdBlocker::new(true, vec![], vec![])));

        // Populate realistic state: 20 tabs + 50 bookmarks
        for i in 0..20 {
            engine.state.open_tab(
                format!("https://example.org/article/{i}"),
                Some(format!("Article Title Number {i} - Sleipnir")),
                false,
                false,
                None,
            );
        }
        for i in 0..50 {
            let id = engine.state.alloc_id();
            engine.state.bookmarks.push(BookmarkItem {
                id,
                title: format!("Bookmark {i}"),
                url: format!("https://bookmark.example/{i}"),
                folder_id: 1,
                created_at: 1700000000,
            });
        }

        // Verify zero-alloc is_readonly_cmd (including nested string spoofing rejection)
        assert!(is_readonly_cmd(r#"{"cmd":"get_state"}"#));
        assert!(is_readonly_cmd(r#" { "cmd" : "get_history" } "#));
        assert!(!is_readonly_cmd(r#"{"cmd":"switch_relative_tab","delta":1}"#));
        assert!(!is_readonly_cmd(r#"{"title":"\"cmd\":\"get_state\"","cmd":"open_tab","url":"https://x.com"}"#));

        let iters = 2_000u32;
        let t0 = std::time::Instant::now();
        for _ in 0..iters {
            let resp = engine
                .apply_command_str(
                    r#"{"cmd":"switch_relative_tab","delta":1,"persist":false}"#,
                    false,
                    false,
                )
                .unwrap();
            std::hint::black_box(resp);
        }
        let json_ns = t0.elapsed().as_nanos() / iters as u128;

        let t1 = std::time::Instant::now();
        for _ in 0..iters {
            let tid = engine.state.switch_relative_tab(1);
            std::hint::black_box(tid);
        }
        let prim_ns = t1.elapsed().as_nanos() / iters as u128;

        println!(
            "switch_relative_tab JSON dispatch: {} ns/op vs primitive: {} ns/op ({:.1}x faster)",
            json_ns,
            prim_ns,
            json_ns as f64 / prim_ns.max(1) as f64
        );
        assert!(prim_ns < json_ns);
        let _ = std::fs::remove_dir_all(&dir);
    }
}
