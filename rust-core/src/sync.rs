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

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct HtmlBookmarkImportSummary {
    pub bookmarks_imported: usize,
    pub folders_created: usize,
    pub skipped_duplicates: usize,
}

/// Decodes common HTML entities (`&amp;`, `&lt;`, `&gt;`, `&quot;`, `&#39;`, `&#NNN;`, `&#xHHH;`).
fn decode_html_entities(input: &str) -> String {
    if !input.contains('&') {
        return input.to_string();
    }
    let mut out = String::with_capacity(input.len());
    let mut rest = input;
    while let Some(amp) = rest.find('&') {
        out.push_str(&rest[..amp]);
        let after = &rest[amp + 1..];
        let Some(semi) = after.find(';') else {
            out.push('&');
            rest = after;
            continue;
        };
        let ent = &after[..semi];
        if ent.len() > 12 {
            out.push('&');
            rest = after;
            continue;
        }
        let decoded = match ent {
            "amp" => Some('&'),
            "lt" => Some('<'),
            "gt" => Some('>'),
            "quot" => Some('"'),
            "apos" => Some('\''),
            "nbsp" => Some(' '),
            _ if ent.starts_with("#x") || ent.starts_with("#X") => {
                u32::from_str_radix(&ent[2..], 16).ok().and_then(char::from_u32)
            }
            _ if ent.starts_with('#') => ent[1..].parse::<u32>().ok().and_then(char::from_u32),
            _ => None,
        };
        if let Some(ch) = decoded {
            out.push(ch);
            rest = &after[semi + 1..];
        } else {
            out.push('&');
            rest = after;
        }
    }
    out.push_str(rest);
    out
}

const MAX_IMPORT_BOOKMARKS: usize = 50_000;
const MAX_IMPORT_FOLDERS: usize = 5_000;
const MAX_DL_DEPTH: usize = 64;

fn sanitize_label(input: &str) -> String {
    input
        .chars()
        .filter(|&c| {
            c >= ' '
                && c != '\u{007F}'
                && !matches!(c, '\u{202A}'..='\u{202E}' | '\u{2066}'..='\u{2069}')
        })
        .collect::<String>()
        .trim()
        .to_string()
}

/// Finds the closing `>` of an HTML tag starting right after `<`, respecting quoted attribute values.
fn find_tag_end(bytes: &[u8], start: usize) -> Option<usize> {
    let mut i = start;
    let mut quote: u8 = 0;
    while i < bytes.len() {
        let b = bytes[i];
        if quote != 0 {
            if b == quote {
                quote = 0;
            }
        } else if b == b'"' || b == b'\'' {
            quote = b;
        } else if b == b'>' {
            return Some(i);
        }
        i += 1;
    }
    None
}

/// Quote-aware attribute extractor (case-insensitive key) that never matches inside another attribute's value.
fn extract_html_attr(tag_inner: &str, key_lower: &str) -> Option<String> {
    let bytes = tag_inner.as_bytes();
    let len = bytes.len();
    let mut i = 0usize;
    // Skip tag name
    while i < len && !bytes[i].is_ascii_whitespace() {
        i += 1;
    }
    while i < len {
        while i < len && bytes[i].is_ascii_whitespace() {
            i += 1;
        }
        let name_start = i;
        while i < len && !bytes[i].is_ascii_whitespace() && bytes[i] != b'=' && bytes[i] != b'/' {
            i += 1;
        }
        let name_end = i;
        if name_start == name_end {
            i += 1;
            continue;
        }
        while i < len && bytes[i].is_ascii_whitespace() {
            i += 1;
        }
        let value = if i < len && bytes[i] == b'=' {
            i += 1;
            while i < len && bytes[i].is_ascii_whitespace() {
                i += 1;
            }
            if i < len && (bytes[i] == b'"' || bytes[i] == b'\'') {
                let q = bytes[i];
                i += 1;
                let v_start = i;
                while i < len && bytes[i] != q {
                    i += 1;
                }
                let v = &tag_inner[v_start..i];
                if i < len {
                    i += 1;
                }
                Some(v)
            } else {
                let v_start = i;
                while i < len && !bytes[i].is_ascii_whitespace() {
                    i += 1;
                }
                Some(&tag_inner[v_start..i])
            }
        } else {
            None
        };
        if let Some(v) = value {
            if tag_inner[name_start..name_end].eq_ignore_ascii_case(key_lower) {
                return Some(decode_html_entities(v));
            }
        }
    }
    None
}

fn tag_name_of(tag_raw: &str) -> &str {
    let bytes = tag_raw.as_bytes();
    let mut i = if bytes.first() == Some(&b'/') { 1 } else { 0 };
    while i < bytes.len() && !bytes[i].is_ascii_whitespace() && bytes[i] != b'/' {
        i += 1;
    }
    &tag_raw[..i]
}

/// Reads element text until its matching closing tag OR the start of the next structural bookmark tag,
/// preventing a single missing `</A>` or `</H3>` from swallowing subsequent entries.
fn read_text_until_close_or_next(html: &str, lower: &str, start: usize, close_tag: &str) -> (String, usize) {
    let mut scan = start;
    let bytes = html.as_bytes();
    while let Some(rel) = lower[scan..].find('<') {
        let lt = scan + rel;
        if lower[lt..].starts_with("<!--") {
            let text = &html[start..lt];
            return (text.to_string(), lt);
        }
        if let Some(gt) = find_tag_end(bytes, lt + 1) {
            let raw = html[lt + 1..gt].trim();
            let tname = tag_name_of(raw).to_ascii_lowercase();
            if tname == close_tag {
                return (html[start..lt].to_string(), gt + 1);
            }
            if matches!(tname.as_str(), "dt" | "dl" | "/dl" | "a" | "h3" | "p") {
                return (html[start..lt].to_string(), lt);
            }
            scan = gt + 1;
        } else {
            break;
        }
    }
    (html[start..].to_string(), html.len())
}

/// Imports Netscape Bookmark File Format HTML (exported by PC Sleipnir, Chrome, Firefox, Edge, etc.).
/// Runs in O(N) time with quote-aware tag/attribute parsing and comment skipping.
pub fn import_bookmarks_html(
    state: &mut BrowserState,
    raw_html: &str,
) -> Result<HtmlBookmarkImportSummary, String> {
    if raw_html.len() > 10 * 1024 * 1024 {
        return Err("ファイルが大きすぎます (上限10MB)".to_string());
    }
    let html = raw_html.strip_prefix('\u{FEFF}').unwrap_or(raw_html);
    let lower = html.to_ascii_lowercase();
    let bytes = html.as_bytes();

    let mut existing_urls: HashSet<String> =
        state.bookmarks.iter().map(|b| b.url.clone()).collect();
    let mut folder_index: std::collections::HashMap<(Option<u64>, String), u64> = state
        .bookmark_folders
        .iter()
        .map(|f| ((f.parent_id, f.name.clone()), f.id))
        .collect();
    let mut folder_stack: Vec<u64> = vec![1]; // root folder id = 1
    let mut pending_folder_id: Option<u64> = None;

    let mut bookmarks_imported = 0usize;
    let mut folders_created = 0usize;
    let mut skipped_duplicates = 0usize;

    let now = now_unix_secs();
    let mut pos = 0usize;
    while let Some(rel_lt) = lower[pos..].find('<') {
        let lt = pos + rel_lt;
        // Skip HTML comments <!-- ... -->
        if lower[lt..].starts_with("<!--") {
            if let Some(rel_end) = lower[lt + 4..].find("-->") {
                pos = lt + 4 + rel_end + 3;
            } else {
                break;
            }
            continue;
        }
        let Some(gt) = find_tag_end(bytes, lt + 1) else {
            break;
        };
        let tag_raw = html[lt + 1..gt].trim();
        pos = gt + 1;

        if tag_raw.is_empty() || tag_raw.starts_with('!') || tag_raw.starts_with('?') {
            continue;
        }
        let tname = tag_name_of(tag_raw);

        if tname.eq_ignore_ascii_case("dl") {
            if folder_stack.len() < MAX_DL_DEPTH {
                if let Some(fid) = pending_folder_id.take() {
                    folder_stack.push(fid);
                } else {
                    let cur = *folder_stack.last().unwrap_or(&1);
                    folder_stack.push(cur);
                }
            }
        } else if tname.eq_ignore_ascii_case("/dl") {
            if folder_stack.len() > 1 {
                folder_stack.pop();
            }
            pending_folder_id = None;
        } else if tname.eq_ignore_ascii_case("h3") {
            let (raw_name, next_pos) = read_text_until_close_or_next(html, &lower, pos, "/h3");
            pos = next_pos;
            let name = sanitize_label(&decode_html_entities(&raw_name));
            if !name.is_empty() {
                let parent_id = *folder_stack.last().unwrap_or(&1);
                let key = (Some(parent_id), name.clone());
                let fid = if let Some(&existing_id) = folder_index.get(&key) {
                    existing_id
                } else if state.bookmark_folders.len() < MAX_IMPORT_FOLDERS {
                    let new_id = state.alloc_id();
                    state.bookmark_folders.push(BookmarkFolder {
                        id: new_id,
                        name,
                        parent_id: Some(parent_id),
                    });
                    folder_index.insert(key, new_id);
                    folders_created += 1;
                    new_id
                } else {
                    parent_id
                };
                pending_folder_id = Some(fid);
            }
        } else if tname.eq_ignore_ascii_case("a") {
            let href = extract_html_attr(tag_raw, "href").unwrap_or_default();
            let clean_url = href.trim().to_string();
            let (raw_title, next_pos) = read_text_until_close_or_next(html, &lower, pos, "/a");
            pos = next_pos;
            if !is_http_or_https(&clean_url) || bookmarks_imported >= MAX_IMPORT_BOOKMARKS {
                continue;
            }
            if !existing_urls.insert(clean_url.clone()) {
                skipped_duplicates += 1;
                continue;
            }
            let fid = *folder_stack.last().unwrap_or(&1);
            let title = sanitize_label(&decode_html_entities(&raw_title));
            let final_title = if title.is_empty() {
                clean_url.clone()
            } else {
                title
            };
            let bid = state.alloc_id();
            state.bookmarks.push(BookmarkItem {
                id: bid,
                title: final_title,
                url: clean_url,
                folder_id: fid,
                created_at: now,
            });
            bookmarks_imported += 1;
        }
    }

    state.ensure_invariants();
    Ok(HtmlBookmarkImportSummary {
        bookmarks_imported,
        folders_created,
        skipped_duplicates,
    })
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

    #[test]
    fn test_import_bookmarks_html_nested_and_entities() {
        let html = r#"<!DOCTYPE NETSCAPE-Bookmark-file-1>
<META HTTP-EQUIV="Content-Type" CONTENT="text/html; charset=UTF-8">
<TITLE>Bookmarks</TITLE>
<H1>Bookmarks</H1>
<DL><p>
    <DT><H3>お気に入り &amp; ニュース</H3>
    <DL><p>
        <DT><A HREF="https://example.com/a?x=1&amp;y=2">Example &lt;A&gt;</A>
        <DT><A HREF="javascript:alert(1)">Bad JS</A>
        <DT><H3>開発</H3>
        <DL><p>
            <DT><A HREF="https://www.rust-lang.org/">Rust &#x2764;</A>
        </DL><p>
    </DL><p>
    <DT><A HREF="https://example.com/a?x=1&amp;y=2">Duplicate</A>
</DL><p>"#;
        let mut st = BrowserState::default();
        let summary = import_bookmarks_html(&mut st, html).unwrap();
        assert_eq!(summary.bookmarks_imported, 2);
        assert_eq!(summary.folders_created, 2);
        assert_eq!(summary.skipped_duplicates, 1);
        assert!(st.bookmark_folders.iter().any(|f| f.name == "お気に入り & ニュース"));
        assert!(st.bookmark_folders.iter().any(|f| f.name == "開発"));
        assert!(st.bookmarks.iter().any(|b| b.title == "Example <A>" && b.url == "https://example.com/a?x=1&y=2"));
        assert!(st.bookmarks.iter().any(|b| b.url == "https://www.rust-lang.org/"));
        assert!(!st.bookmarks.iter().any(|b| b.url.starts_with("javascript:")));
    }

    #[test]
    fn test_import_bookmarks_html_edge_cases() {
        let html = r#"<!-- <A HREF="https://evil.example/comment">Commented</A> -->
<DL>
  <DT><A HREF="https://a.example/" TITLE="x > y href='https://fake.example'">Unclosed
  <DT><A HREF="https://b.example/">AfterUnclosed</A>
  </DLIST>
  <DT><H3>Nested</H3>
  <DL>
    <DT><A HREF="https://c.example/">Real</A>
  </DL>
</DL>"#;
        let mut st = BrowserState::default();
        let summary = import_bookmarks_html(&mut st, html).unwrap();
        assert_eq!(summary.bookmarks_imported, 3);
        assert!(st.bookmarks.iter().any(|b| b.url == "https://a.example/"));
        assert!(st.bookmarks.iter().any(|b| b.url == "https://b.example/"));
        assert!(st.bookmarks.iter().any(|b| b.url == "https://c.example/"));
        assert!(!st.bookmarks.iter().any(|b| b.url.contains("evil.example")));
        assert!(!st.bookmarks.iter().any(|b| b.url.contains("fake.example")));
    }
}
