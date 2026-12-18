pub mod adblock;
pub mod bookmarks;
pub mod gesture;
pub mod state;
pub mod sync;
pub mod url_utils;

use crate::adblock::AdBlocker;
use crate::bookmarks::{BookmarkFolder, BookmarkItem, SearchEngine};
use crate::gesture::{
    default_gesture_toggles, recognize_sleipnir_gesture, GestureAction, GESTURE_TOGGLE_KEYS,
};
use crate::state::{now_unix_secs, BrowserState};
use crate::sync::{export_backup_json, import_backup_json};
use crate::url_utils::normalize_input;
use jni::objects::{JClass, JFloatArray, JString};
use jni::sys::{jboolean, jfloat, jlong, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use serde::{Deserialize, Serialize};
use std::path::PathBuf;
use std::sync::{OnceLock, RwLock};

static ENGINE: OnceLock<RwLock<BrowserEngine>> = OnceLock::new();

pub struct BrowserEngine {
    pub state_path: PathBuf,
    pub state: BrowserState,
    pub adblocker: AdBlocker,
}

impl BrowserEngine {
    pub fn init(storage_path: PathBuf) -> Self {
        let state_path = storage_path.join("state.json");
        let (state, needs_persist, loaded_from_primary) =
            BrowserState::load_from_path_detailed(&state_path);
        let adblocker = AdBlocker::new(
            state.settings.adblock_enabled,
            state.adblock_custom_domains.clone(),
            state.adblock_whitelist.clone(),
        );
        let engine = Self {
            state_path,
            state,
            adblocker,
        };
        if needs_persist {
            // Never overwrite `.bak` with a corrupted primary `state.json`
            let _ = engine
                .state
                .save_to_path_with_backup(&engine.state_path, loaded_from_primary);
        }
        engine
    }

    pub fn persist(&self) -> Result<(), String> {
        self.state.save_to_path(&self.state_path)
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
}

fn default_true() -> bool {
    true
}

fn default_color() -> String {
    "#00B0FF".to_string()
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
    fn dispatch_command_json(&mut self, cmd_json: &str, lite: bool) -> Result<String, String> {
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
                    adblock_blocked_count: self.adblocker.blocked_count(),
                };
                return serde_json::to_string(&resp).map_err(|se| se.to_string());
            }
        };

        let mut ok = true;
        let mut error: Option<String> = None;
        let mut data: Option<serde_json::Value> = None;
        let mut should_persist = false;

        match cmd {
            Command::GetState => {}
            Command::GetHistory => {
                data = Some(serde_json::json!({ "history": self.state.history }));
            }
            Command::SaveState => {
                should_persist = true;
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
                should_persist = true;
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
                    should_persist = true;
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
            }
            Command::UpdateTabScroll { tab_id, scroll_y } => {
                if let Some(t) = self.state.tabs.iter_mut().find(|t| t.id == tab_id) {
                    t.scroll_y = scroll_y.max(0);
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
                if clean_id.is_empty() || clean_name.is_empty() || clean_tmpl.is_empty() {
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
                    self.adblocker.set_enabled(v);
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
                    if !v.trim().is_empty() {
                        self.state.settings.homepage_url = v.trim().to_string();
                    }
                }
                should_persist = true;
            }
            Command::SetGestureMapping { pattern, action } => {
                let key = pattern.trim().to_ascii_uppercase();
                let no_consecutive_dup = key
                    .as_bytes()
                    .windows(2)
                    .all(|w| w[0] != w[1]);
                let is_official = matches!(
                    key.as_str(),
                    "L" | "R" | "UL" | "UR" | "DR" | "DRDR" | "DRU" | "DL"
                        | "CIRCLE" | "CIRCLE2" | "S" | "UD_BOTTOM" | "DIAG_TR" | "DIAG_BL"
                );
                let valid = is_official
                    || (!key.is_empty()
                        && key.len() <= 4
                        && no_consecutive_dup
                        && key.chars().all(|c| matches!(c, 'U' | 'D' | 'L' | 'R')));
                // Allow deleting legacy/invalid custom patterns even if they fail `valid` check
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
            }
            Command::ResetGestureToggles => {
                self.state.settings.gesture_toggles = default_gesture_toggles();
                should_persist = true;
            }
            Command::ToggleWhitelistHost { host } => {
                let whitelisted = self.adblocker.toggle_whitelist(&host);
                self.state.adblock_whitelist = self.adblocker.whitelist_list();
                data = Some(serde_json::json!({ "whitelisted": whitelisted }));
                should_persist = true;
            }
            Command::AddAdblockDomain { domain } => {
                self.adblocker.add_custom_domain(&domain);
                self.state.adblock_custom_domains = self.adblocker.custom_domains_list();
                should_persist = true;
            }
            Command::RemoveAdblockDomain { domain } => {
                self.adblocker.remove_custom_domain(&domain);
                self.state.adblock_custom_domains = self.adblocker.custom_domains_list();
                should_persist = true;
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
                        self.adblocker.set_enabled(self.state.settings.adblock_enabled);
                        self.adblocker.replace_lists(
                            self.state.adblock_custom_domains.clone(),
                            self.state.adblock_whitelist.clone(),
                        );
                        data = serde_json::to_value(summary).ok();
                        should_persist = true;
                    }
                    Err(e) => {
                        ok = false;
                        error = Some(e);
                    }
                }
            }
        }

        if should_persist {
            if let Err(e) = self.persist() {
                ok = false;
                error = Some(error.unwrap_or(e));
            }
        }

        if lite {
            return serde_json::to_string(&LiteResponse { ok, error }).map_err(|e| e.to_string());
        }

        let resp = DispatchResponse {
            ok,
            error,
            data,
            state: StateSummary::from(&self.state),
            adblock_blocked_count: self.adblocker.blocked_count(),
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

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_sleipnir_RustBridge_nativeInit<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    storage_path: JString<'local>,
) -> jstring {
    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let path_str = get_string(&mut env, &storage_path).unwrap_or_default();
        let path = PathBuf::from(path_str);
        let lock = ENGINE.get_or_init(|| RwLock::new(BrowserEngine::init(path)));
        let guard = lock.read().map_err(|_| "lock poisoned".to_string())?;
        let resp = DispatchResponse {
            ok: true,
            error: None,
            data: None,
            state: StateSummary::from(&guard.state),
            adblock_blocked_count: guard.adblocker.blocked_count(),
        };
        serde_json::to_string(&resp).map_err(|e| e.to_string())
    }));

    match result {
        Ok(Ok(json)) => to_jstring(&mut env, &json),
        Ok(Err(e)) => to_jstring(&mut env, &error_json(&e)),
        Err(_) => to_jstring(&mut env, &error_json("panic in nativeInit")),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_sleipnir_RustBridge_nativeDispatch<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    command_json: JString<'local>,
) -> jstring {
    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let cmd_str = get_string(&mut env, &command_json).unwrap_or_default();
        let lock = ENGINE.get().ok_or_else(|| "Engine not initialized".to_string())?;
        let mut guard = lock.write().map_err(|_| "lock poisoned".to_string())?;
        guard.dispatch_command_json(&cmd_str, false)
    }));

    match result {
        Ok(Ok(json)) => to_jstring(&mut env, &json),
        Ok(Err(e)) => to_jstring(&mut env, &error_json(&e)),
        Err(_) => to_jstring(&mut env, &error_json("panic in nativeDispatch")),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_sleipnir_RustBridge_nativeDispatchLite<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    command_json: JString<'local>,
) -> jstring {
    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let cmd_str = get_string(&mut env, &command_json).unwrap_or_default();
        let lock = ENGINE.get().ok_or_else(|| "Engine not initialized".to_string())?;
        let mut guard = lock.write().map_err(|_| "lock poisoned".to_string())?;
        guard.dispatch_command_json(&cmd_str, true)
    }));

    match result {
        Ok(Ok(json)) => to_jstring(&mut env, &json),
        Ok(Err(e)) => to_jstring(&mut env, &error_json(&e)),
        Err(_) => to_jstring(&mut env, &error_json("panic in nativeDispatchLite")),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_sleipnir_RustBridge_nativeShouldBlockUrl<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    url: JString<'local>,
    page_host: JString<'local>,
) -> jboolean {
    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let Some(lock) = ENGINE.get() else {
            return false;
        };
        let req_url = get_string(&mut env, &url).unwrap_or_default();
        let host = get_string(&mut env, &page_host).unwrap_or_default();
        let Ok(guard) = lock.read() else {
            return false;
        };
        guard.adblocker.should_block(&req_url, &host)
    }));

    match result {
        Ok(true) => JNI_TRUE,
        _ => JNI_FALSE,
    }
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
    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        if env.exception_check().unwrap_or(false) {
            return Err("pending JNI exception".to_string());
        }
        let len = env.get_array_length(points_flat).unwrap_or(0).max(0) as usize;
        if len < 4 || len > 1024 || len % 2 != 0 {
            return Ok("{\"pattern\":\"\",\"action\":\"none\",\"label\":\"未割り当て\"}".to_string());
        }
        let mut buf = vec![0.0_f32; len];
        env.get_float_array_region(points_flat, 0, &mut buf)
            .map_err(|e| format!("get_float_array_region failed: {e}"))?;
        let lock = ENGINE.get().ok_or_else(|| "Engine not initialized".to_string())?;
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
    }));

    match result {
        Ok(Ok(json)) => to_jstring(env, &json),
        _ => to_jstring(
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
    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let raw = get_string(&mut env, &input).unwrap_or_default();
        let tmpl = if let Some(lock) = ENGINE.get() {
            lock.read()
                .map(|g| g.state.active_search_template())
                .unwrap_or_else(|_| "https://www.google.com/search?q=%s".to_string())
        } else {
            "https://www.google.com/search?q=%s".to_string()
        };
        normalize_input(&raw, &tmpl)
    }));

    match result {
        Ok(out) => to_jstring(&mut env, &out),
        Err(_) => to_jstring(&mut env, "about:blank"),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_sleipnir_RustBridge_nativeGetAdblockCount<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jlong {
    let count = ENGINE
        .get()
        .and_then(|lock| lock.read().ok().map(|g| g.adblocker.blocked_count()))
        .unwrap_or(0);
    count as jlong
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
}
