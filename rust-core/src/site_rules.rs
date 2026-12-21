use crate::url_utils::extract_host_slice;

/// Strictly validates that `url` is HTTPS, has no userinfo (`@`), uses default port (or no explicit
/// non-443 port), and targets an allowed cookie-free static image CDN (`i.pximg.net` / `pbs.twimg.com`).
pub fn is_supported_image_host(url: &str) -> bool {
    let trimmed = url.trim();
    if trimmed.len() < 9 || !trimmed[..8].eq_ignore_ascii_case("https://") {
        return false;
    }
    let after_scheme = &trimmed[8..];
    let authority_end = after_scheme
        .find(|c| c == '/' || c == '?' || c == '#')
        .unwrap_or(after_scheme.len());
    let authority = &after_scheme[..authority_end];
    if authority.is_empty() || authority.contains('@') || authority.contains('\\') {
        return false;
    }
    let (host_part, port_part) = match authority.find(':') {
        Some(idx) => (&authority[..idx], Some(&authority[idx + 1..])),
        None => (authority, None),
    };
    if let Some(port) = port_part {
        if port != "443" {
            return false;
        }
    }
    let h = host_part.trim_end_matches('.');
    h.eq_ignore_ascii_case("i.pximg.net") || h.eq_ignore_ascii_case("pbs.twimg.com")
}

/// Returns the required Referer header for a supported image CDN URL, if any.
pub fn referer_for_image_url(url: &str) -> Option<&'static str> {
    if !is_supported_image_host(url) {
        return None;
    }
    let host = extract_host_slice(url)?.trim_end_matches('.');
    if host.eq_ignore_ascii_case("i.pximg.net") {
        Some("https://www.pixiv.net/")
    } else {
        None
    }
}

/// Rewrites X (pbs.twimg.com/media/...) timeline image URLs to `format=webp&name=medium`
/// to reduce transfer size and decode time inside WebView.
/// Leaves `name=orig` / `name=large` / non-media URLs untouched so high-res viewer requests pass through.
pub fn rewrite_image_url_for_webview(url: &str) -> Option<String> {
    if !is_supported_image_host(url) {
        return None;
    }
    let host = extract_host_slice(url)?.trim_end_matches('.');
    if !host.eq_ignore_ascii_case("pbs.twimg.com") {
        return None;
    }
    let scheme_idx = url.find("://")?;
    let after_scheme = &url[scheme_idx + 3..];
    let path_rel = after_scheme.find('/')?;
    let path_and_query = &after_scheme[path_rel..];
    if !path_and_query.starts_with("/media/") {
        return None;
    }
    let (path, query) = match path_and_query.find('?') {
        Some(q) => (&path_and_query[..q], &path_and_query[q + 1..]),
        None => (path_and_query, ""),
    };
    let query = query.split('#').next().unwrap_or(query);

    // Do not downgrade explicit orig/large requests or thumbnails
    for pair in query.split('&') {
        if let Some((k, v)) = pair.split_once('=') {
            if k.eq_ignore_ascii_case("name")
                && (v.eq_ignore_ascii_case("orig")
                    || v.eq_ignore_ascii_case("large")
                    || v.eq_ignore_ascii_case("thumb"))
            {
                return None;
            }
        }
    }

    let mut has_webp = false;
    let mut has_medium = false;
    for pair in query.split('&') {
        if let Some((k, v)) = pair.split_once('=') {
            if k.eq_ignore_ascii_case("format") && v.eq_ignore_ascii_case("webp") {
                has_webp = true;
            } else if k.eq_ignore_ascii_case("name") && v.eq_ignore_ascii_case("medium") {
                has_medium = true;
            }
        }
    }
    if has_webp && has_medium {
        return None;
    }

    let clean_path = if let Some(dot) = path.rfind('.') {
        let ext = &path[dot + 1..];
        if ext.eq_ignore_ascii_case("jpg")
            || ext.eq_ignore_ascii_case("jpeg")
            || ext.eq_ignore_ascii_case("png")
            || ext.eq_ignore_ascii_case("webp")
        {
            &path[..dot]
        } else {
            path
        }
    } else {
        path
    };

    Some(format!("https://pbs.twimg.com{clean_path}?format=webp&name=medium"))
}

/// Normalizes a cache key URL by trimming whitespace and stripping any `#fragment`.
#[inline]
pub fn normalize_cache_url(url: &str) -> &str {
    let t = url.trim();
    t.split('#').next().unwrap_or(t)
}

/// Strictly detects a supported image MIME type from magic bytes.
/// Returns `None` for HTML error pages, truncated garbage, or unknown formats.
pub fn detect_image_mime(bytes: &[u8]) -> Option<&'static str> {
    if bytes.len() >= 12 && &bytes[0..4] == b"RIFF" && &bytes[8..12] == b"WEBP" {
        return Some("image/webp");
    }
    if bytes.len() >= 8 && &bytes[0..8] == b"\x89PNG\r\n\x1a\n" {
        return Some("image/png");
    }
    if bytes.len() >= 3 && bytes[0] == 0xFF && bytes[1] == 0xD8 && bytes[2] == 0xFF {
        return Some("image/jpeg");
    }
    if bytes.len() >= 6 && (&bytes[0..6] == b"GIF87a" || &bytes[0..6] == b"GIF89a") {
        return Some("image/gif");
    }
    if bytes.len() >= 12 && &bytes[4..8] == b"ftyp" {
        let brand = &bytes[8..12];
        if brand == b"avif" || brand == b"avis" {
            return Some("image/avif");
        }
    }
    None
}

/// Infers image MIME type from magic bytes first, then falls back to URL extension/query.
pub fn infer_mime_type(url: &str, bytes: &[u8]) -> &'static str {
    if let Some(m) = detect_image_mime(bytes) {
        return m;
    }
    let lower = url.to_ascii_lowercase();
    if lower.contains("format=webp") || lower.ends_with(".webp") {
        "image/webp"
    } else if lower.contains("format=png") || lower.ends_with(".png") {
        "image/png"
    } else if lower.contains("format=gif") || lower.ends_with(".gif") {
        "image/gif"
    } else if lower.contains("format=avif") || lower.ends_with(".avif") {
        "image/avif"
    } else {
        "image/jpeg"
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_supported_hosts_and_referer() {
        assert!(is_supported_image_host(
            "https://i.pximg.net/img-master/img/123_p0_master1200.jpg"
        ));
        assert!(is_supported_image_host(
            "https://i.pximg.net:443/img-master/img/123_p0_master1200.jpg"
        ));
        assert!(is_supported_image_host(
            "https://pbs.twimg.com/media/Abc123?format=jpg&name=small"
        ));
        assert!(!is_supported_image_host("http://i.pximg.net/img-master/1.jpg"));
        assert!(!is_supported_image_host("https://i.pximg.net:8443/img-master/1.jpg"));
        assert!(!is_supported_image_host("https://user@i.pximg.net/img-master/1.jpg"));
        assert!(!is_supported_image_host("https://www.pixiv.net/artworks/123"));
        assert!(!is_supported_image_host("https://x.com/home"));
        assert_eq!(
            referer_for_image_url("https://i.pximg.net/img-original/img/123.png"),
            Some("https://www.pixiv.net/")
        );
        assert_eq!(referer_for_image_url("https://pbs.twimg.com/media/X.jpg"), None);
    }

    #[test]
    fn test_x_webp_rewrite() {
        assert_eq!(
            rewrite_image_url_for_webview(
                "https://pbs.twimg.com/media/AbC123?format=jpg&name=small"
            ),
            Some("https://pbs.twimg.com/media/AbC123?format=webp&name=medium".to_string())
        );
        assert_eq!(
            rewrite_image_url_for_webview("https://pbs.twimg.com/media/AbC123.jpg"),
            Some("https://pbs.twimg.com/media/AbC123?format=webp&name=medium".to_string())
        );
        assert_eq!(
            rewrite_image_url_for_webview(
                "https://pbs.twimg.com/media/AbC123?format=jpg&name=orig"
            ),
            None
        );
        assert_eq!(
            rewrite_image_url_for_webview(
                "https://pbs.twimg.com/media/AbC123?format=webp&name=medium"
            ),
            None
        );
        assert_eq!(
            rewrite_image_url_for_webview(
                "https://pbs.twimg.com/media/AbC123?format=jpg&name=thumb"
            ),
            None
        );
    }

    #[test]
    fn test_infer_and_detect_mime_type() {
        assert_eq!(infer_mime_type("https://i.pximg.net/a", b"\x89PNG\r\n\x1a\nxxxx"), "image/png");
        assert_eq!(infer_mime_type("https://i.pximg.net/a", b"RIFF0000WEBP"), "image/webp");
        assert_eq!(infer_mime_type("https://i.pximg.net/a", b"\xFF\xD8\xFF\xE0"), "image/jpeg");
        assert_eq!(detect_image_mime(b"\x00\x00\x00\x1cftypavif"), Some("image/avif"));
        assert_eq!(detect_image_mime(b"<html>error</html>"), None);
        assert_eq!(infer_mime_type("https://pbs.twimg.com/media/a?format=webp", b""), "image/webp");
    }
}
