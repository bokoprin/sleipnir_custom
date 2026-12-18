use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct BookmarkItem {
    pub id: u64,
    pub title: String,
    pub url: String,
    pub folder_id: u64,
    pub created_at: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct BookmarkFolder {
    pub id: u64,
    pub name: String,
    pub parent_id: Option<u64>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct HistoryEntry {
    pub id: u64,
    pub title: String,
    pub url: String,
    pub visited_at: u64,
    pub visit_count: u32,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SearchEngine {
    pub id: String,
    pub name: String,
    pub template_url: String,
}

pub fn default_search_engines() -> Vec<SearchEngine> {
    vec![
        SearchEngine {
            id: "google".to_string(),
            name: "Google".to_string(),
            template_url: "https://www.google.com/search?q=%s".to_string(),
        },
        SearchEngine {
            id: "ddg".to_string(),
            name: "DuckDuckGo".to_string(),
            template_url: "https://duckduckgo.com/?q=%s".to_string(),
        },
        SearchEngine {
            id: "yahoo_jp".to_string(),
            name: "Yahoo! JAPAN".to_string(),
            template_url: "https://search.yahoo.co.jp/search?p=%s".to_string(),
        },
        SearchEngine {
            id: "bing".to_string(),
            name: "Bing".to_string(),
            template_url: "https://www.bing.com/search?q=%s".to_string(),
        },
        SearchEngine {
            id: "wiki_ja".to_string(),
            name: "Wikipedia (JA)".to_string(),
            template_url: "https://ja.wikipedia.org/w/index.php?search=%s".to_string(),
        },
        SearchEngine {
            id: "youtube".to_string(),
            name: "YouTube".to_string(),
            template_url: "https://m.youtube.com/results?search_query=%s".to_string(),
        },
    ]
}

pub fn default_bookmark_folders() -> Vec<BookmarkFolder> {
    vec![
        BookmarkFolder {
            id: 1,
            name: "ブックマーク".to_string(),
            parent_id: None,
        },
        BookmarkFolder {
            id: 2,
            name: "よく使うサイト".to_string(),
            parent_id: Some(1),
        },
    ]
}

pub const MAX_HISTORY_ENTRIES: usize = 2000;

pub fn record_history_entry(
    history: &mut Vec<HistoryEntry>,
    next_id: &mut u64,
    title: &str,
    url: &str,
    now_secs: u64,
) {
    let clean_url = url.trim();
    let lower = clean_url.to_ascii_lowercase();
    if clean_url.is_empty()
        || lower == "about:blank"
        || lower.starts_with("javascript:")
        || lower.starts_with("data:")
    {
        return;
    }

    let clean_title = if title.trim().is_empty() {
        clean_url.to_string()
    } else {
        title.trim().to_string()
    };

    if let Some(pos) = history.iter().position(|h| h.url == clean_url) {
        let mut entry = history.remove(pos);
        entry.title = clean_title;
        entry.visited_at = now_secs;
        entry.visit_count = entry.visit_count.saturating_add(1);
        history.insert(0, entry);
    } else {
        let id = *next_id;
        *next_id = next_id.saturating_add(1);
        history.insert(
            0,
            HistoryEntry {
                id,
                title: clean_title,
                url: clean_url.to_string(),
                visited_at: now_secs,
                visit_count: 1,
            },
        );
    }

    if history.len() > MAX_HISTORY_ENTRIES {
        history.truncate(MAX_HISTORY_ENTRIES);
    }
}
