/// URL parsing, normalization, and external scheme detection.

const EXTERNAL_SCHEMES: &[&str] = &[
    "intent:",
    "tel:",
    "mailto:",
    "market:",
    "line:",
    "twitter:",
    "x:",
    "sms:",
    "geo:",
    "maps:",
    "play:",
];

const INTERNAL_OR_SPECIAL_SCHEMES: &[&str] = &[
    "http://",
    "https://",
    "about:blank",
];

/// Converts user omnibox input into a navigable URL or a search URL.
pub fn normalize_input(input: &str, search_url_template: &str) -> String {
    let trimmed = input.trim();
    if trimmed.is_empty() {
        return "about:blank".to_string();
    }

    let lower = trimmed.to_ascii_lowercase();
    for scheme in INTERNAL_OR_SPECIAL_SCHEMES {
        if lower.starts_with(scheme) {
            return trimmed.to_string();
        }
    }

    if is_external_scheme(&lower) {
        return trimmed.to_string();
    }

    if looks_like_host_or_url(trimmed) {
        return format!("https://{}", trimmed);
    }

    let encoded = percent_encode_query(trimmed);
    if search_url_template.contains("%s") {
        search_url_template.replace("%s", &encoded)
    } else {
        format!("{}{}", search_url_template, encoded)
    }
}

/// Extracts lowercase host (without port) from an HTTP(S) or generic URL.
pub fn extract_host(url: &str) -> Option<String> {
    let trimmed = url.trim();
    let after_scheme = if let Some(idx) = trimmed.find("://") {
        &trimmed[idx + 3..]
    } else {
        return None;
    };

    let authority = after_scheme
        .split(['/', '?', '#'])
        .next()
        .unwrap_or("");
    if authority.is_empty() {
        return None;
    }

    let host_port = authority.rsplit('@').next().unwrap_or(authority);
    let host = if host_port.starts_with('[') {
        // IPv6 literal
        host_port
            .split(']')
            .next()
            .map(|h| h.trim_start_matches('['))
            .unwrap_or("")
    } else {
        host_port.split(':').next().unwrap_or("")
    };

    let host_lower = host.trim().to_ascii_lowercase();
    if host_lower.is_empty() {
        None
    } else {
        Some(host_lower)
    }
}

/// Returns true if the URL targets an external app scheme.
pub fn is_external_scheme(url: &str) -> bool {
    let lower = url.trim().to_ascii_lowercase();
    EXTERNAL_SCHEMES.iter().any(|s| lower.starts_with(s))
}

fn looks_like_host_or_url(input: &str) -> bool {
    if input.contains(char::is_whitespace) {
        return false;
    }
    let host_part = input
        .split(['/', '?', '#'])
        .next()
        .unwrap_or("")
        .split(':')
        .next()
        .unwrap_or("");

    if host_part.eq_ignore_ascii_case("localhost") {
        return true;
    }

    // Simple IPv4 check
    let parts: Vec<&str> = host_part.split('.').collect();
    if parts.len() == 4 && parts.iter().all(|p| !p.is_empty() && p.parse::<u8>().is_ok()) {
        return true;
    }

    // Domain-like: at least one dot, valid TLD >= 2 ASCII chars, no empty labels
    if let Some(dot_idx) = host_part.rfind('.') {
        let tld = &host_part[dot_idx + 1..];
        let before = &host_part[..dot_idx];
        if !before.is_empty()
            && !before.starts_with('.')
            && !before.ends_with('.')
            && tld.len() >= 2
            && tld.chars().all(|c| c.is_ascii_alphabetic())
            && host_part
                .chars()
                .all(|c| c.is_ascii_alphanumeric() || c == '.' || c == '-')
        {
            return true;
        }
    }

    false
}

/// Percent-encodes a search query string (UTF-8).
pub fn percent_encode_query(input: &str) -> String {
    let mut out = String::with_capacity(input.len() * 2);
    for byte in input.as_bytes() {
        match *byte {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => {
                out.push(*byte as char);
            }
            b' ' => out.push('+'),
            b => {
                out.push('%');
                const HEX: &[u8; 16] = b"0123456789ABCDEF";
                out.push(HEX[(b >> 4) as usize] as char);
                out.push(HEX[(b & 0x0F) as usize] as char);
            }
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_normalize_urls_and_queries() {
        let tmpl = "https://www.google.com/search?q=%s";
        assert_eq!(normalize_input("https://example.com", tmpl), "https://example.com");
        assert_eq!(normalize_input("example.com/path?a=1", tmpl), "https://example.com/path?a=1");
        assert_eq!(normalize_input("localhost:8080", tmpl), "https://localhost:8080");
        assert_eq!(normalize_input("192.168.1.1/admin", tmpl), "https://192.168.1.1/admin");
        assert_eq!(
            normalize_input("rust android webview", tmpl),
            "https://www.google.com/search?q=rust+android+webview"
        );
        assert_eq!(
            normalize_input("日本語 検索", tmpl),
            "https://www.google.com/search?q=%E6%97%A5%E6%9C%AC%E8%AA%9E+%E6%A4%9C%E7%B4%A2"
        );
    }

    #[test]
    fn test_extract_host_and_external() {
        assert_eq!(
            extract_host("https://Sub.Example.COM:8443/foo/bar?x=1"),
            Some("sub.example.com".to_string())
        );
        assert_eq!(extract_host("about:blank"), None);
        assert!(is_external_scheme("intent://scan/#Intent;end"));
        assert!(is_external_scheme("TEL:09012345678"));
        assert!(!is_external_scheme("https://example.com"));
    }
}
