use crate::bookmarks::{BookmarkFolder, BookmarkItem, SearchEngine};
use crate::state::{now_unix_secs, AppSettings, BrowserState, Tab, TabGroup};
use crate::url_utils::{is_http_or_https, is_safe_web_url};
use serde::{Deserialize, Serialize};
use std::collections::HashSet;

pub const BACKUP_SCHEMA_VERSION: u32 = 1;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct BackupPayload {
    pub schema_version: u32,
    pub exported_at: u64,
    pub bookmarks: Vec<BookmarkItem>,
    pub bookmark_folders: Vec<BookmarkFolder>,
    pub search_engines: Vec<SearchEngine>,
    pub groups: Vec<TabGroup>,
    pub tabs: Vec<Tab>,
    pub settings: AppSettings,
    pub adblock_custom_domains: Vec<String>,
    pub adblock_whitelist: Vec<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ImportSummary {
    pub bookmarks_imported: usize,
    pub tabs_imported: usize,
    pub groups_imported: usize,
    pub search_engines_imported: usize,
}

pub fn export_backup_json(state: &BrowserState) -> Result<String, String> {
    let non_incognito_tabs: Vec<Tab> = state
        .tabs
        .iter()
        .filter(|t| !t.is_incognito)
        .cloned()
        .collect();

    let payload = BackupPayload {
        schema_version: BACKUP_SCHEMA_VERSION,
        exported_at: now_unix_secs(),
        bookmarks: state.bookmarks.clone(),
        bookmark_folders: state.bookmark_folders.clone(),
        search_engines: state.search_engines.clone(),
        groups: state.groups.clone(),
        tabs: non_incognito_tabs,
        settings: state.settings.clone(),
        adblock_custom_domains: state.adblock_custom_domains.clone(),
        adblock_whitelist: state.adblock_whitelist.clone(),
    };

    serde_json::to_string_pretty(&payload).map_err(|e| format!("export serialize error: {e}"))
}

pub fn import_backup_json(
    state: &mut BrowserState,
    json: &str,
    replace: bool,
) -> Result<ImportSummary, String> {
    if json.len() > 10 * 1024 * 1024 {
        return Err("バックアップファイルが大きすぎます (上限10MB)".to_string());
    }
    let payload: BackupPayload =
        serde_json::from_str(json).map_err(|e| format!("invalid backup JSON: {e}"))?;
    if payload.schema_version == 0 || payload.schema_version > BACKUP_SCHEMA_VERSION {
        return Err(format!("unsupported schema_version: {}", payload.schema_version));
    }

    if replace {
        state.bookmarks = payload
            .bookmarks
            .into_iter()
            .filter(|b| is_http_or_https(&b.url))
            .collect();
        state.bookmark_folders = payload.bookmark_folders;
        let mut seen_se = HashSet::new();
        state.search_engines = payload
            .search_engines
            .into_iter()
            .filter(|se| is_http_or_https(&se.template_url) && seen_se.insert(se.id.clone()))
            .collect();
        let mut seen_gids = HashSet::new();
        state.groups = payload
            .groups
            .into_iter()
            .filter(|g| seen_gids.insert(g.id))
            .collect();
        let mut seen_tids = HashSet::new();
        state.tabs = payload
            .tabs
            .into_iter()
            .filter(|t| !t.is_incognito && is_safe_web_url(&t.url) && seen_tids.insert(t.id))
            .collect();
        state.closed_tabs.clear();
        state.history.clear();
        state.settings = payload.settings;
        if !is_safe_web_url(&state.settings.homepage_url) {
            state.settings.homepage_url = "https://www.google.com/".to_string();
        }
        state.adblock_custom_domains = payload.adblock_custom_domains;
        state.adblock_whitelist = payload.adblock_whitelist;

        let max_id = state
            .bookmarks
            .iter()
            .map(|b| b.id)
            .chain(state.bookmark_folders.iter().map(|f| f.id))
            .chain(state.groups.iter().map(|g| g.id))
            .chain(state.tabs.iter().map(|t| t.id))
            .filter(|&id| id < (i64::MAX as u64 / 2))
            .max()
            .unwrap_or(100);
        state.next_id = max_id.checked_add(1).unwrap_or(101);
        state.ensure_invariants();

        return Ok(ImportSummary {
            bookmarks_imported: state.bookmarks.len(),
            tabs_imported: state.tabs.len(),
            groups_imported: state.groups.len(),
            search_engines_imported: state.search_engines.len(),
        });
    }

    // Merge mode: deduplicate by URL / ID / name
    let mut existing_urls: HashSet<String> =
        state.bookmarks.iter().map(|b| b.url.clone()).collect();
    let mut folder_id_map = std::collections::HashMap::new();
    for f in &payload.bookmark_folders {
        if let Some(existing) = state.bookmark_folders.iter().find(|ef| ef.name == f.name) {
            folder_id_map.insert(f.id, existing.id);
        } else {
            let new_fid = state.alloc_id();
            folder_id_map.insert(f.id, new_fid);
            state.bookmark_folders.push(BookmarkFolder {
                id: new_fid,
                name: f.name.clone(),
                parent_id: Some(1),
            });
        }
    }

    let mut bookmarks_imported = 0;
    for b in payload.bookmarks {
        if !is_http_or_https(&b.url) {
            continue;
        }
        if existing_urls.insert(b.url.clone()) {
            let new_bid = state.alloc_id();
            let mapped_fid = folder_id_map.get(&b.folder_id).copied().unwrap_or(1);
            state.bookmarks.push(BookmarkItem {
                id: new_bid,
                title: b.title,
                url: b.url,
                folder_id: mapped_fid,
                created_at: b.created_at,
            });
            bookmarks_imported += 1;
        }
    }

    let mut search_engines_imported = 0;
    for se in payload.search_engines {
        if !is_http_or_https(&se.template_url) {
            continue;
        }
        if !state.search_engines.iter().any(|e| e.id == se.id) {
            state.search_engines.push(se);
            search_engines_imported += 1;
        }
    }

    let mut group_id_map = std::collections::HashMap::new();
    let mut groups_imported = 0;
    for g in payload.groups {
        if let Some(existing) = state.groups.iter().find(|eg| eg.name == g.name) {
            group_id_map.insert(g.id, existing.id);
        } else {
            let new_gid = state.alloc_id();
            group_id_map.insert(g.id, new_gid);
            state.groups.push(TabGroup {
                id: new_gid,
                name: g.name,
                color_hex: g.color_hex,
                active_tab_id: None,
            });
            groups_imported += 1;
        }
    }

    let mut existing_tab_keys: HashSet<(u64, String)> = state
        .tabs
        .iter()
        .map(|t| (t.group_id, t.url.clone()))
        .collect();
    let mut tabs_imported = 0;
    for t in payload.tabs {
        if t.is_incognito || !is_safe_web_url(&t.url) {
            continue;
        }
        let gid = group_id_map
            .get(&t.group_id)
            .copied()
            .unwrap_or(state.active_group_id);
        if !existing_tab_keys.insert((gid, t.url.clone())) {
            continue;
        }
        let new_tid = state.open_tab(t.url, Some(t.title), true, false, Some(gid));
        if let Some(created) = state.tabs.iter_mut().find(|nt| nt.id == new_tid) {
            created.is_protected = t.is_protected;
            created.desktop_mode = t.desktop_mode;
            created.scroll_y = t.scroll_y;
        }
        tabs_imported += 1;
    }

    for d in payload.adblock_custom_domains {
        if !state.adblock_custom_domains.contains(&d) {
            state.adblock_custom_domains.push(d);
        }
    }
    for w in payload.adblock_whitelist {
        if !state.adblock_whitelist.contains(&w) {
            state.adblock_whitelist.push(w);
        }
    }

    state.ensure_invariants();

    Ok(ImportSummary {
        bookmarks_imported,
        tabs_imported,
        groups_imported,
        search_engines_imported,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_backup_export_import_roundtrip() {
        let mut st = BrowserState::default();
        st.bookmarks.push(BookmarkItem {
            id: 500,
            title: "Rust".to_string(),
            url: "https://www.rust-lang.org/".to_string(),
            folder_id: 1,
            created_at: 1000,
        });
        let json = export_backup_json(&st).unwrap();

        let mut target = BrowserState::default();
        let summary = import_backup_json(&mut target, &json, false).unwrap();
        assert_eq!(summary.bookmarks_imported, 1);
        assert!(target.bookmarks.iter().any(|b| b.url == "https://www.rust-lang.org/"));

        let mut replaced = BrowserState::default();
        let summary2 = import_backup_json(&mut replaced, &json, true).unwrap();
        assert_eq!(summary2.bookmarks_imported, 1);
    }
}
