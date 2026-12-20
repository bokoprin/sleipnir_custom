use crate::bookmarks::{
    default_bookmark_folders, default_search_engines, record_history_entry, BookmarkFolder,
    BookmarkItem, HistoryEntry, SearchEngine,
};
use crate::gesture::{default_gesture_map, default_gesture_toggles, GestureAction, GESTURE_TOGGLE_KEYS};
use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use std::fs;
use std::path::Path;
use std::time::{SystemTime, UNIX_EPOCH};

pub const MAX_CLOSED_TABS: usize = 50;
pub const EPHEMERAL_ID_BASE: u64 = 1u64 << 52; // Safely fits in JSON/i64 without colliding with persistent IDs
pub const WAL_MAGIC: u32 = 0x5741_4C31; // "WAL1"
pub const WAL_COMPACT_ENTRIES: usize = 100;
pub const WAL_COMPACT_BYTES: u64 = 64 * 1024;

/// Compact IEEE 802.3 CRC32 (zero dependencies).
pub fn crc32(data: &[u8]) -> u32 {
    let mut crc = 0xFFFF_FFFFu32;
    for &b in data {
        crc ^= b as u32;
        for _ in 0..8 {
            let mask = (crc & 1).wrapping_neg();
            crc = (crc >> 1) ^ (0xEDB8_8320u32 & mask);
        }
    }
    !crc
}

/// Appends a single length-prefixed, CRC32-protected command record to the WAL file.
pub fn append_wal_record(wal_path: &Path, payload: &str) -> Result<u64, String> {
    use std::io::Write;
    if let Some(parent) = wal_path.parent() {
        fs::create_dir_all(parent).map_err(|e| format!("create_dir_all failed: {e}"))?;
    }
    let bytes = payload.as_bytes();
    let len = bytes.len() as u32;
    let sum = crc32(bytes);
    let mut f = fs::OpenOptions::new()
        .create(true)
        .append(true)
        .open(wal_path)
        .map_err(|e| format!("open wal failed: {e}"))?;
    f.write_all(&WAL_MAGIC.to_le_bytes())
        .and_then(|_| f.write_all(&len.to_le_bytes()))
        .and_then(|_| f.write_all(&sum.to_le_bytes()))
        .and_then(|_| f.write_all(bytes))
        .map_err(|e| format!("write wal failed: {e}"))?;
    f.metadata()
        .map(|m| m.len())
        .map_err(|e| format!("wal metadata failed: {e}"))
}

/// Reads all valid WAL records sequentially; stops safely at the first corrupted trailing record.
pub fn read_wal_records(wal_path: &Path) -> Vec<String> {
    let Ok(buf) = fs::read(wal_path) else {
        return Vec::new();
    };
    let mut out = Vec::new();
    let mut pos = 0usize;
    while pos + 12 <= buf.len() {
        let magic = u32::from_le_bytes([buf[pos], buf[pos + 1], buf[pos + 2], buf[pos + 3]]);
        if magic != WAL_MAGIC {
            break;
        }
        let len = u32::from_le_bytes([buf[pos + 4], buf[pos + 5], buf[pos + 6], buf[pos + 7]]) as usize;
        let expected_crc =
            u32::from_le_bytes([buf[pos + 8], buf[pos + 9], buf[pos + 10], buf[pos + 11]]);
        let start = pos + 12;
        let Some(end) = start.checked_add(len) else {
            break;
        };
        if end > buf.len() {
            break;
        }
        let payload = &buf[start..end];
        if crc32(payload) != expected_crc {
            break;
        }
        if let Ok(s) = std::str::from_utf8(payload) {
            out.push(s.to_string());
        } else {
            break;
        }
        pos = end;
    }
    out
}

/// Truncates / removes the WAL file after snapshot compaction.
pub fn truncate_wal(wal_path: &Path) {
    if wal_path.exists() {
        let _ = fs::remove_file(wal_path);
    }
}

pub fn now_unix_secs() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Tab {
    pub id: u64,
    pub title: String,
    pub url: String,
    pub group_id: u64,
    pub is_protected: bool,
    pub is_incognito: bool,
    pub desktop_mode: bool,
    pub scroll_y: i32,
    pub last_accessed_at: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TabGroup {
    pub id: u64,
    pub name: String,
    pub color_hex: String,
    pub active_tab_id: Option<u64>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ClosedTab {
    pub title: String,
    pub url: String,
    pub group_id: u64,
    pub closed_at: u64,
}

pub const CURRENT_GESTURE_MAP_VERSION: u32 = 2;

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(default)]
pub struct AppSettings {
    pub adblock_enabled: bool,
    pub hold_and_go_enabled: bool,
    pub gesture_enabled: bool,
    pub gesture_pad_visible: bool,
    pub gesture_sensitivity: f32,
    pub tab_bar_bottom: bool,
    pub dark_mode: bool,
    pub max_active_webviews: usize,
    pub default_search_engine_id: String,
    pub homepage_url: String,
    pub gesture_map: HashMap<String, GestureAction>,
    #[serde(default)]
    pub gesture_map_version: u32,
    #[serde(default = "default_gesture_toggles")]
    pub gesture_toggles: HashMap<String, bool>,
}

impl Default for AppSettings {
    fn default() -> Self {
        Self {
            adblock_enabled: true,
            hold_and_go_enabled: true,
            gesture_enabled: true,
            gesture_pad_visible: true,
            gesture_sensitivity: 1.0,
            tab_bar_bottom: true,
            dark_mode: true,
            max_active_webviews: 4,
            default_search_engine_id: "google".to_string(),
            homepage_url: "https://www.google.com/".to_string(),
            gesture_map: default_gesture_map(),
            gesture_map_version: CURRENT_GESTURE_MAP_VERSION,
            gesture_toggles: default_gesture_toggles(),
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(default)]
pub struct BrowserState {
    pub next_id: u64,
    pub active_group_id: u64,
    pub groups: Vec<TabGroup>,
    pub tabs: Vec<Tab>,
    pub closed_tabs: Vec<ClosedTab>,
    pub bookmarks: Vec<BookmarkItem>,
    pub bookmark_folders: Vec<BookmarkFolder>,
    pub history: Vec<HistoryEntry>,
    pub search_engines: Vec<SearchEngine>,
    pub settings: AppSettings,
    pub adblock_custom_domains: Vec<String>,
    pub adblock_whitelist: Vec<String>,
    #[serde(skip)]
    pub ephemeral_next_id: u64,
}

impl Default for BrowserState {
    fn default() -> Self {
        let mut s = Self {
            next_id: 100,
            active_group_id: 1,
            groups: vec![TabGroup {
                id: 1,
                name: "メイン".to_string(),
                color_hex: "#00B0FF".to_string(),
                active_tab_id: Some(10),
            }],
            tabs: vec![Tab {
                id: 10,
                title: "Google".to_string(),
                url: "https://www.google.com/".to_string(),
                group_id: 1,
                is_protected: false,
                is_incognito: false,
                desktop_mode: false,
                scroll_y: 0,
                last_accessed_at: now_unix_secs(),
            }],
            closed_tabs: Vec::new(),
            bookmarks: Vec::new(),
            bookmark_folders: default_bookmark_folders(),
            history: Vec::new(),
            search_engines: default_search_engines(),
            settings: AppSettings::default(),
            adblock_custom_domains: Vec::new(),
            adblock_whitelist: Vec::new(),
            ephemeral_next_id: EPHEMERAL_ID_BASE,
        };
        s.ensure_invariants();
        s
    }
}

impl BrowserState {
    pub fn load_from_path(path: &Path) -> Self {
        Self::load_from_path_detailed(path).0
    }

    /// Returns `(state, needs_persist, loaded_from_primary)`.
    /// Avoids overwriting a valid `.bak` when recovering from a corrupted primary `state.json`.
    pub fn load_from_path_detailed(path: &Path) -> (Self, bool, bool) {
        let bak_path = path.with_extension("json.bak");
        let tmp_path = path.with_extension("json.tmp");
        let candidates = [(path, true), (&bak_path, false), (&tmp_path, false)];
        for (candidate, is_primary) in candidates {
            if let Ok(content) = fs::read_to_string(candidate) {
                if let Ok(mut parsed) = serde_json::from_str::<BrowserState>(&content) {
                    let prev_ver = parsed.settings.gesture_map_version;
                    parsed.ensure_invariants();
                    let migrated = prev_ver < CURRENT_GESTURE_MAP_VERSION;
                    return (parsed, migrated || !is_primary, is_primary);
                }
            }
        }
        (Self::default(), false, false)
    }

    pub fn save_to_path(&self, path: &Path) -> Result<(), String> {
        self.save_to_path_with_backup(path, true)
    }

    pub fn save_to_path_with_backup(&self, path: &Path, update_backup: bool) -> Result<(), String> {
        let mut persisted = self.clone();
        // Exclude incognito tabs from disk persistence
        persisted.tabs.retain(|t| !t.is_incognito);
        persisted.ensure_invariants();

        if let Some(parent) = path.parent() {
            fs::create_dir_all(parent).map_err(|e| format!("create_dir_all failed: {e}"))?;
        }
        let json = serde_json::to_string(&persisted)
            .map_err(|e| format!("serialize state failed: {e}"))?;
        let tmp_path = path.with_extension("json.tmp");
        let bak_path = path.with_extension("json.bak");

        {
            use std::io::Write;
            let mut f = fs::File::create(&tmp_path)
                .map_err(|e| format!("create tmp state failed: {e}"))?;
            f.write_all(json.as_bytes())
                .map_err(|e| format!("write tmp state failed: {e}"))?;
            f.sync_all()
                .map_err(|e| format!("sync tmp state failed: {e}"))?;
        }

        if update_backup && path.exists() {
            let _ = fs::copy(path, &bak_path);
        }

        // On Windows fs::rename fails if target exists in some cases; keep bak safe before replacing
        if let Err(_e) = fs::rename(&tmp_path, path) {
            if path.exists() {
                let _ = fs::remove_file(path);
            }
            fs::rename(&tmp_path, path).map_err(|e| format!("rename state failed: {e}"))?;
        }
        Ok(())
    }

    pub fn alloc_id(&mut self) -> u64 {
        let id = self.next_id.max(1);
        self.next_id = id.checked_add(1).unwrap_or(100);
        id
    }

    /// Allocates an in-memory ID for incognito tabs so persistent `next_id` stays deterministic for WAL replay.
    pub fn alloc_ephemeral_id(&mut self) -> u64 {
        if self.ephemeral_next_id < EPHEMERAL_ID_BASE {
            self.ephemeral_next_id = EPHEMERAL_ID_BASE;
        }
        let id = self.ephemeral_next_id;
        self.ephemeral_next_id = id.checked_add(1).unwrap_or(EPHEMERAL_ID_BASE);
        id
    }

    pub fn ensure_invariants(&mut self) {
        if self.search_engines.is_empty() {
            self.search_engines = default_search_engines();
        }
        if self.bookmark_folders.is_empty() {
            self.bookmark_folders = default_bookmark_folders();
        }
        if self.groups.is_empty() {
            let gid = self.alloc_id();
            self.groups.push(TabGroup {
                id: gid,
                name: "メイン".to_string(),
                color_hex: "#00B0FF".to_string(),
                active_tab_id: None,
            });
            self.active_group_id = gid;
        }
        if !self.groups.iter().any(|g| g.id == self.active_group_id) {
            self.active_group_id = self.groups[0].id;
        }
        if self.tabs.is_empty() {
            let tid = self.alloc_id();
            let gid = self.active_group_id;
            let home = self.settings.homepage_url.clone();
            self.tabs.push(Tab {
                id: tid,
                title: "新しいタブ".to_string(),
                url: home,
                group_id: gid,
                is_protected: false,
                is_incognito: false,
                desktop_mode: false,
                scroll_y: 0,
                last_accessed_at: now_unix_secs(),
            });
        }
        // Ensure every tab belongs to an existing group
        let valid_gids: Vec<u64> = self.groups.iter().map(|g| g.id).collect();
        let fallback_gid = self.active_group_id;
        for t in &mut self.tabs {
            if !valid_gids.contains(&t.group_id) {
                t.group_id = fallback_gid;
            }
        }
        // Ensure active_tab_id in each group points to a tab in that group if any exists
        for g in &mut self.groups {
            let valid = g
                .active_tab_id
                .map(|tid| self.tabs.iter().any(|t| t.id == tid && t.group_id == g.id))
                .unwrap_or(false);
            if !valid {
                g.active_tab_id = self.tabs.iter().find(|t| t.group_id == g.id).map(|t| t.id);
            }
        }
        // Ensure active group has at least one tab
        if !self.tabs.iter().any(|t| t.group_id == self.active_group_id) {
            let tid = self.alloc_id();
            let gid = self.active_group_id;
            let home = self.settings.homepage_url.clone();
            self.tabs.push(Tab {
                id: tid,
                title: "新しいタブ".to_string(),
                url: home,
                group_id: gid,
                is_protected: false,
                is_incognito: false,
                desktop_mode: false,
                scroll_y: 0,
                last_accessed_at: now_unix_secs(),
            });
            if let Some(g) = self.groups.iter_mut().find(|g| g.id == gid) {
                g.active_tab_id = Some(tid);
            }
        }
        self.settings.max_active_webviews = self.settings.max_active_webviews.clamp(2, 8);
        self.settings.gesture_sensitivity = self.settings.gesture_sensitivity.clamp(0.4, 2.5);
        // Migrate legacy v1.0.0 gesture_map (where UL was ShowTabList, UR was NewTab, etc.)
        // to the official Sleipnir 12-gesture defaults once.
        if self.settings.gesture_map_version < CURRENT_GESTURE_MAP_VERSION {
            self.settings.gesture_map = default_gesture_map();
            self.settings.gesture_map_version = CURRENT_GESTURE_MAP_VERSION;
        }
        for (pat, act) in default_gesture_map() {
            self.settings.gesture_map.entry(pat).or_insert(act);
        }
        for &k in GESTURE_TOGGLE_KEYS {
            self.settings.gesture_toggles.entry(k.to_string()).or_insert(true);
        }
    }

    pub fn active_tab(&self) -> Option<&Tab> {
        let g = self.groups.iter().find(|g| g.id == self.active_group_id)?;
        let tid = g.active_tab_id?;
        self.tabs.iter().find(|t| t.id == tid)
    }

    pub fn active_search_template(&self) -> String {
        self.search_engines
            .iter()
            .find(|se| se.id == self.settings.default_search_engine_id)
            .or_else(|| self.search_engines.first())
            .map(|se| se.template_url.clone())
            .unwrap_or_else(|| "https://www.google.com/search?q=%s".to_string())
    }

    pub fn open_tab(
        &mut self,
        url: String,
        title: Option<String>,
        background: bool,
        incognito: bool,
        group_id: Option<u64>,
    ) -> u64 {
        let gid = group_id
            .filter(|id| self.groups.iter().any(|g| g.id == *id))
            .unwrap_or(self.active_group_id);
        let tid = if incognito {
            self.alloc_ephemeral_id()
        } else {
            self.alloc_id()
        };
        let now = now_unix_secs();
        let tab_title = title
            .filter(|t| !t.trim().is_empty())
            .unwrap_or_else(|| if url == "about:blank" { "新しいタブ".to_string() } else { url.clone() });

        // Insert right after current active tab in the same group (Sleipnir behavior)
        let insert_idx = self
            .groups
            .iter()
            .find(|g| g.id == gid)
            .and_then(|g| g.active_tab_id)
            .and_then(|active_id| self.tabs.iter().position(|t| t.id == active_id))
            .map(|pos| pos + 1)
            .unwrap_or(self.tabs.len());

        self.tabs.insert(
            insert_idx,
            Tab {
                id: tid,
                title: tab_title,
                url,
                group_id: gid,
                is_protected: false,
                is_incognito: incognito,
                desktop_mode: false,
                scroll_y: 0,
                last_accessed_at: now,
            },
        );

        if !background {
            self.active_group_id = gid;
            if let Some(g) = self.groups.iter_mut().find(|g| g.id == gid) {
                g.active_tab_id = Some(tid);
            }
        }
        self.ensure_invariants();
        tid
    }

    pub fn select_tab(&mut self, tab_id: u64) -> bool {
        let Some(pos) = self.tabs.iter().position(|t| t.id == tab_id) else {
            return false;
        };
        let gid = self.tabs[pos].group_id;
        self.tabs[pos].last_accessed_at = now_unix_secs();
        self.active_group_id = gid;
        if let Some(g) = self.groups.iter_mut().find(|g| g.id == gid) {
            g.active_tab_id = Some(tab_id);
        }
        true
    }

    pub fn switch_relative_tab(&mut self, delta: isize) -> Option<u64> {
        let gid = self.active_group_id;
        let group_tab_ids: Vec<u64> = self
            .tabs
            .iter()
            .filter(|t| t.group_id == gid)
            .map(|t| t.id)
            .collect();
        if group_tab_ids.is_empty() {
            return None;
        }
        let active_id = self
            .groups
            .iter()
            .find(|g| g.id == gid)
            .and_then(|g| g.active_tab_id)
            .unwrap_or(group_tab_ids[0]);
        let cur_idx = group_tab_ids
            .iter()
            .position(|&id| id == active_id)
            .unwrap_or(0) as isize;
        let len = group_tab_ids.len() as isize;
        let next_idx = ((cur_idx + delta) % len + len) % len;
        let target_id = group_tab_ids[next_idx as usize];
        self.select_tab(target_id);
        Some(target_id)
    }

    /// Closes a tab. Protected tabs are not closed unless `force == true`.
    /// Returns `Ok(true)` if closed, `Ok(false)` if protected and skipped.
    pub fn close_tab(&mut self, tab_id: u64, force: bool) -> Result<bool, String> {
        let Some(pos) = self.tabs.iter().position(|t| t.id == tab_id) else {
            return Err("tab not found".to_string());
        };
        if self.tabs[pos].is_protected && !force {
            return Ok(false);
        }
        let tab = self.tabs.remove(pos);
        if !tab.is_incognito && tab.url != "about:blank" {
            self.closed_tabs.insert(
                0,
                ClosedTab {
                    title: tab.title,
                    url: tab.url,
                    group_id: tab.group_id,
                    closed_at: now_unix_secs(),
                },
            );
            if self.closed_tabs.len() > MAX_CLOSED_TABS {
                self.closed_tabs.truncate(MAX_CLOSED_TABS);
            }
        }

        // Pick neighboring tab in same group
        if let Some(g) = self.groups.iter_mut().find(|g| g.id == tab.group_id) {
            if g.active_tab_id == Some(tab_id) {
                let next_in_group = self
                    .tabs
                    .iter()
                    .enumerate()
                    .filter(|(_, t)| t.group_id == tab.group_id)
                    .min_by_key(|(idx, _)| idx.abs_diff(pos))
                    .map(|(_, t)| t.id);
                g.active_tab_id = next_in_group;
            }
        }

        self.ensure_invariants();
        Ok(true)
    }

    pub fn close_other_tabs(&mut self, keep_tab_id: u64) -> usize {
        let Some(gid) = self
            .tabs
            .iter()
            .find(|t| t.id == keep_tab_id)
            .map(|t| t.group_id)
        else {
            return 0;
        };
        let mut closed = 0;
        let ids_to_close: Vec<u64> = self
            .tabs
            .iter()
            .filter(|t| t.group_id == gid && t.id != keep_tab_id && !t.is_protected)
            .map(|t| t.id)
            .collect();
        for id in ids_to_close {
            if matches!(self.close_tab(id, false), Ok(true)) {
                closed += 1;
            }
        }
        closed
    }

    pub fn close_all_tabs_in_group(&mut self, group_id: u64) -> usize {
        let ids: Vec<u64> = self
            .tabs
            .iter()
            .filter(|t| t.group_id == group_id && !t.is_protected)
            .map(|t| t.id)
            .collect();
        let mut closed = 0;
        for id in ids {
            if matches!(self.close_tab(id, false), Ok(true)) {
                closed += 1;
            }
        }
        closed
    }

    pub fn restore_closed_tab(&mut self) -> Option<u64> {
        if self.closed_tabs.is_empty() {
            return None;
        }
        let ct = self.closed_tabs.remove(0);
        let gid = if self.groups.iter().any(|g| g.id == ct.group_id) {
            ct.group_id
        } else {
            self.active_group_id
        };
        let tid = self.open_tab(ct.url, Some(ct.title), false, false, Some(gid));
        Some(tid)
    }

    pub fn toggle_protect_tab(&mut self, tab_id: u64) -> Option<bool> {
        let tab = self.tabs.iter_mut().find(|t| t.id == tab_id)?;
        tab.is_protected = !tab.is_protected;
        Some(tab.is_protected)
    }

    pub fn toggle_desktop_mode(&mut self, tab_id: u64) -> Option<bool> {
        let tab = self.tabs.iter_mut().find(|t| t.id == tab_id)?;
        tab.desktop_mode = !tab.desktop_mode;
        Some(tab.desktop_mode)
    }

    pub fn update_tab_meta(&mut self, tab_id: u64, url: Option<String>, title: Option<String>, record_hist: bool) {
        let Some(pos) = self.tabs.iter().position(|t| t.id == tab_id) else {
            return;
        };
        if let Some(u) = url {
            if !u.trim().is_empty() {
                self.tabs[pos].url = u;
            }
        }
        if let Some(t) = title {
            if !t.trim().is_empty() {
                self.tabs[pos].title = t;
            }
        }
        let now = now_unix_secs();
        self.tabs[pos].last_accessed_at = now;
        let is_incog = self.tabs[pos].is_incognito;
        let cur_title = self.tabs[pos].title.clone();
        let cur_url = self.tabs[pos].url.clone();

        if record_hist && !is_incog {
            record_history_entry(&mut self.history, &mut self.next_id, &cur_title, &cur_url, now);
        }
    }

    pub fn create_group(&mut self, name: String, color_hex: String) -> u64 {
        let gid = self.alloc_id();
        let clean_name = if name.trim().is_empty() {
            format!("グループ {}", self.groups.len() + 1)
        } else {
            name.trim().to_string()
        };
        let valid_hex = color_hex.starts_with('#')
            && (color_hex.len() == 7 || color_hex.len() == 9)
            && color_hex[1..].chars().all(|c| c.is_ascii_hexdigit());
        let clean_color = if valid_hex {
            color_hex
        } else {
            "#00B0FF".to_string()
        };
        self.groups.push(TabGroup {
            id: gid,
            name: clean_name,
            color_hex: clean_color,
            active_tab_id: None,
        });
        self.active_group_id = gid;
        self.ensure_invariants();
        gid
    }

    pub fn select_group(&mut self, group_id: u64) -> bool {
        if self.groups.iter().any(|g| g.id == group_id) {
            self.active_group_id = group_id;
            self.ensure_invariants();
            true
        } else {
            false
        }
    }

    pub fn rename_group(&mut self, group_id: u64, new_name: &str) -> bool {
        let trimmed = new_name.trim();
        if trimmed.is_empty() {
            return false;
        }
        if let Some(g) = self.groups.iter_mut().find(|g| g.id == group_id) {
            g.name = trimmed.to_string();
            true
        } else {
            false
        }
    }

    pub fn delete_group(&mut self, group_id: u64) -> bool {
        if self.groups.len() <= 1 {
            return false;
        }
        let Some(pos) = self.groups.iter().position(|g| g.id == group_id) else {
            return false;
        };
        self.groups.remove(pos);
        let fallback_gid = self.groups[0].id;
        let now = now_unix_secs();
        // Save dropped non-incognito unprotected tabs to closed_tabs so users can restore them
        let mut dropped = Vec::new();
        for t in &self.tabs {
            if t.group_id == group_id && !t.is_protected && !t.is_incognito && t.url != "about:blank" {
                dropped.push(ClosedTab {
                    title: t.title.clone(),
                    url: t.url.clone(),
                    group_id: fallback_gid,
                    closed_at: now,
                });
            }
        }
        for ct in dropped.into_iter().rev() {
            self.closed_tabs.insert(0, ct);
        }
        if self.closed_tabs.len() > MAX_CLOSED_TABS {
            self.closed_tabs.truncate(MAX_CLOSED_TABS);
        }
        // Preserve protected tabs by moving them to fallback group; drop unprotected tabs
        self.tabs.retain(|t| t.group_id != group_id || t.is_protected);
        for t in &mut self.tabs {
            if t.group_id == group_id && t.is_protected {
                t.group_id = fallback_gid;
            }
        }
        self.ensure_invariants();
        true
    }

    pub fn move_tab_to_group(&mut self, tab_id: u64, target_group_id: u64) -> bool {
        if !self.groups.iter().any(|g| g.id == target_group_id) {
            return false;
        }
        let Some(tab) = self.tabs.iter_mut().find(|t| t.id == tab_id) else {
            return false;
        };
        tab.group_id = target_group_id;
        self.ensure_invariants();
        true
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_protected_tab_and_restore() {
        let mut st = BrowserState::default();
        let t1 = st.tabs[0].id;
        let t2 = st.open_tab("https://example.com".to_string(), Some("Example".to_string()), false, false, None);
        st.toggle_protect_tab(t1);
        assert_eq!(st.close_tab(t1, false), Ok(false));
        assert_eq!(st.close_tab(t2, false), Ok(true));
        assert_eq!(st.closed_tabs.len(), 1);
        let restored = st.restore_closed_tab().unwrap();
        assert!(st.tabs.iter().any(|t| t.id == restored && t.url == "https://example.com"));
    }

    #[test]
    fn test_incognito_not_persisted() {
        let mut st = BrowserState::default();
        let incog_id = st.open_tab("https://secret.example".to_string(), None, false, true, None);
        let dir = std::env::temp_dir().join(format!(
            "sleipnir_test_state_{}_{}",
            std::process::id(),
            now_unix_secs()
        ));
        let path = dir.join("state.json");
        st.save_to_path(&path).unwrap();
        let loaded = BrowserState::load_from_path(&path);
        assert!(!loaded.tabs.iter().any(|t| t.id == incog_id));
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn test_legacy_gesture_map_migration_and_custom_preserved() {
        let legacy_json = r#"{
            "settings": {
                "gesture_map": {
                    "UL": "show_tab_list",
                    "UR": "new_tab",
                    "DL": "restore_closed_tab",
                    "RL": "go_back",
                    "LR": "go_forward"
                }
            }
        }"#;
        let mut st: BrowserState = serde_json::from_str(legacy_json).unwrap();
        assert_eq!(st.settings.gesture_map_version, 0);
        st.ensure_invariants();
        assert_eq!(st.settings.gesture_map_version, CURRENT_GESTURE_MAP_VERSION);
        assert_eq!(st.settings.gesture_map.get("UL"), Some(&GestureAction::GoBack));
        assert_eq!(st.settings.gesture_map.get("UR"), Some(&GestureAction::GoForward));
        assert_eq!(st.settings.gesture_map.get("DL"), Some(&GestureAction::NewTab));
        assert!(!st.settings.gesture_map.contains_key("RL"));

        // After migration, user customization to UL must be preserved across ensure_invariants()
        st.settings.gesture_map.insert("UL".to_string(), GestureAction::ShowTabList);
        st.ensure_invariants();
        assert_eq!(st.settings.gesture_map.get("UL"), Some(&GestureAction::ShowTabList));
    }
}
