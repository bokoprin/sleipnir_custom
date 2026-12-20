use crate::url_utils::extract_host_slice;
use std::collections::HashSet;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;

/// Number of `u64` words in the 16KB Bloom filter (131,072 bits).
pub const BLOOM_WORDS: usize = 2048;
const BLOOM_BITS_MASK: u64 = (BLOOM_WORDS as u64 * 64) - 1;
const BLOOM_HASHES: usize = 3;

const FNV_OFFSET: u64 = 0xcbf29ce484222325;
const FNV_PRIME: u64 = 0x100000001b3;
const MIX_MUL: u64 = 0x517cc1b727220a95;

/// Common two-label public suffixes for lightweight eTLD+1 extraction (zero dependencies).
const TWO_LABEL_PUBLIC_SUFFIXES: &[&str] = &[
    "co.jp", "ne.jp", "or.jp", "ac.jp", "go.jp", "ed.jp", "gr.jp", "lg.jp", "ad.jp",
    "co.uk", "org.uk", "gov.uk", "ac.uk", "me.uk", "net.uk",
    "com.au", "net.au", "org.au", "edu.au", "gov.au",
    "co.nz", "net.nz", "org.nz",
    "co.kr", "or.kr", "ne.kr", "go.kr", "ac.kr",
    "com.cn", "net.cn", "org.cn", "gov.cn", "edu.cn",
    "com.tw", "net.tw", "org.tw",
    "com.hk", "net.hk", "org.hk",
    "com.sg", "net.sg", "org.sg",
    "com.br", "net.br", "org.br",
    "co.in", "net.in", "org.in",
    "co.id", "or.id", "web.id",
    "co.th", "in.th", "or.th",
    "com.mx", "org.mx",
    "co.za", "org.za",
];

/// FNV-1a 64-bit hash for ASCII-lowercased bytes (must match Kotlin implementation bit-for-bit).
#[inline]
pub fn hash64_fnv1a(bytes: &[u8]) -> u64 {
    let mut h = FNV_OFFSET;
    for &b in bytes {
        h ^= b as u64;
        h = h.wrapping_mul(FNV_PRIME);
    }
    h
}

/// Secondary 64-bit hash derived via wrapping multiplication and rotation (must match Kotlin).
#[inline]
pub fn hash64_secondary(primary: u64) -> u64 {
    let x = (primary ^ (primary >> 33)).wrapping_mul(MIX_MUL);
    let y = (x ^ (x >> 29)).wrapping_mul(0xff51afd7ed558ccd);
    (y ^ (y >> 32)) | 1
}

/// Returns the registrable domain (eTLD+1) for a lowercase ASCII host.
#[inline]
pub fn registrable_domain(host: &str) -> &str {
    let h = host.trim_end_matches('.');
    if h.is_empty() {
        return h;
    }
    // Check if IPv4 literal or IPv6 literal
    if h.contains(':') || h.bytes().all(|b| b.is_ascii_digit() || b == b'.') {
        return h;
    }
    let Some(last_dot) = h.rfind('.') else {
        return h;
    };
    let before_last = &h[..last_dot];
    let Some(second_dot) = before_last.rfind('.') else {
        return h;
    };
    let last_two = &h[second_dot + 1..];
    if TWO_LABEL_PUBLIC_SUFFIXES.contains(&last_two) {
        let before_second = &h[..second_dot];
        match before_second.rfind('.') {
            Some(third_dot) => &h[third_dot + 1..],
            None => h,
        }
    } else {
        last_two
    }
}

#[inline]
pub fn is_same_site(req_host: &str, page_host: &str) -> bool {
    if req_host.is_empty() || page_host.is_empty() {
        return false;
    }
    if req_host == page_host {
        return true;
    }
    registrable_domain(req_host) == registrable_domain(page_host)
}

#[inline]
fn ascii_lower_to_buf<'a>(input: &str, buf: &'a mut [u8; 256]) -> Option<&'a str> {
    let trimmed = input.trim().trim_end_matches('.');
    let bytes = trimmed.as_bytes();
    if bytes.len() > buf.len() {
        return None;
    }
    for (dst, &src) in buf[..bytes.len()].iter_mut().zip(bytes.iter()) {
        *dst = src.to_ascii_lowercase();
    }
    // SAFETY: input is valid UTF-8 and ASCII lowercasing preserves UTF-8 validity
    std::str::from_utf8(&buf[..bytes.len()]).ok()
}

#[inline]
fn contains_ascii_case_insensitive(haystack: &[u8], needle_lower: &[u8]) -> bool {
    let n_len = needle_lower.len();
    if n_len == 0 {
        return true;
    }
    if haystack.len() < n_len {
        return false;
    }
    let first_lo = needle_lower[0];
    let first_hi = first_lo.to_ascii_uppercase();
    let limit = haystack.len() - n_len;
    let mut i = 0;
    while i <= limit {
        let b = haystack[i];
        if b == first_lo || b == first_hi {
            if haystack[i..i + n_len].eq_ignore_ascii_case(needle_lower) {
                return true;
            }
        }
        i += 1;
    }
    false
}

/// High-speed, lock-free, zero-allocation domain & URL pattern ad/tracker blocker.
pub struct AdBlocker {
    builtin_sorted: Box<[(u64, &'static str)]>,
    custom_domains: HashSet<String>,
    whitelist_hosts: HashSet<String>,
    bloom: Box<[u64; BLOOM_WORDS]>,
    enabled: bool,
    blocked_count: Arc<AtomicU64>,
}

const BUILTIN_AD_DOMAINS: &[&str] = &[
    // Google / DoubleClick
    "doubleclick.net",
    "googlesyndication.com",
    "googleadservices.com",
    "googletagservices.com",
    "googletagmanager.com",
    "google-analytics.com",
    "adservice.google.com",
    "adservice.google.co.jp",
    "pagead2.googlesyndication.com",
    "tpc.googlesyndication.com",
    "fundingchoicesmessages.google.com",
    // Global Ad Networks & Exchanges
    "adnxs.com",
    "adsrvr.org",
    "advertising.com",
    "adform.net",
    "adtech.de",
    "adtechus.com",
    "amazon-adsystem.com",
    "assoc-amazon.com",
    "appnexus.com",
    "bidswitch.net",
    "casalemedia.com",
    "contextweb.com",
    "criteo.com",
    "criteo.net",
    "demdex.net",
    "dotomi.com",
    "everesttech.net",
    "exelator.com",
    "fastclick.net",
    "flashtalking.com",
    "indexww.com",
    "innovid.com",
    "krxd.net",
    "liadm.com",
    "mathtag.com",
    "mediamath.com",
    "moatads.com",
    "openx.net",
    "outbrain.com",
    "outbrainimg.com",
    "pubmatic.com",
    "quantserve.com",
    "revcontent.com",
    "richrelevance.com",
    "rlcdn.com",
    "rubiconproject.com",
    "scorecardresearch.com",
    "serving-sys.com",
    "sharethrough.com",
    "simpli.fi",
    "smartadserver.com",
    "sonobi.com",
    "spotxchange.com",
    "taboola.com",
    "tapad.com",
    "teads.tv",
    "tidaltv.com",
    "tribalfusion.com",
    "turn.com",
    "undertone.com",
    "yieldmo.com",
    "zedo.com",
    "33across.com",
    "3lift.com",
    "2mdn.net",
    // Trackers & Analytics
    "adjust.com",
    "app.adjust.com",
    "appsflyer.com",
    "branch.io",
    "chartbeat.com",
    "chartbeat.net",
    "clicktale.net",
    "crazyegg.com",
    "flurry.com",
    "fullstory.com",
    "heapanalytics.com",
    "hotjar.com",
    "inspectlet.com",
    "kissmetrics.com",
    "kochava.com",
    "mixpanel.com",
    "mouseflow.com",
    "newrelic.com",
    "nr-data.net",
    "omtrdc.net",
    "optimizely.com",
    "parsely.com",
    "pingdom.net",
    "segment.com",
    "segment.io",
    "singular.net",
    "statcounter.com",
    // Social Trackers
    "connect.facebook.net",
    "pixel.facebook.com",
    "ads-twitter.com",
    "analytics.twitter.com",
    "ads.linkedin.com",
    "px.ads.linkedin.com",
    "ads.tiktok.com",
    "analytics.tiktok.com",
    "tr.snapchat.com",
    "sc-static.net",
    "ct.pinterest.com",
    "trk.pinterest.com",
    // Japan Ad Networks
    "microad.jp",
    "microad.net",
    "send.microad.jp",
    "i-mobile.co.jp",
    "sp.i-mobile.co.jp",
    "nend.net",
    "geniee.jp",
    "gsspcln.jp",
    "adstir.com",
    "js.ad-stir.com",
    "adingo.jp",
    "fluct.jp",
    "im-apps.net",
    "fout.jp",
    "dsp.fout.jp",
    "popin.cc",
    "api.popin.cc",
    "logly.co.jp",
    "l.logly.co.jp",
    "uzou.jp",
    "speee-ad.akamaized.net",
    "a8.net",
    "accesstrade.net",
    "valuecommerce.com",
    "vc.valuecommerce.com",
    "linksynergy.com",
    "felmat.net",
    "af.moshimo.com",
    "rentracks.jp",
    "trafficgate.net",
    "ad-nex.com",
    "adcrops.net",
    "admatrix.jp",
    "bypass.jp",
    "kauli.net",
    "ladsp.com",
    "nakanohito.jp",
    "adm.shinobi.jp",
    "yads.c.yimg.jp",
    "yads.yahoo.co.jp",
    "b92.yahoo.co.jp",
    "b97.yahoo.co.jp",
    "ads.yahoo.com",
    "rakuten-ad.com",
    "grp10.ias.rakuten.co.jp",
    "ad.line.me",
    "tr.line.me",
    "scdn.line-apps.com",
    "fam-8.com",
    "zucks.net",
    "sh.zucks.net",
    "maist.jp",
    "amoad.com",
    "mediba.jp",
    "d.mediba.jp",
    "smart-c.jp",
    "seedapp.jp",
    "ad-cloud.jp",
    "ax.adingo.jp",
    "glossom.co.jp",
    "impact-ad.jp",
    "kau.li",
    "taxel.jp",
    "ad-brix.com",
];

/// Path patterns safe to match even on first-party / same-site hosts.
const STRICT_AD_PATH_PATTERNS: &[&[u8]] = &[
    b"/pagead/",
    b"/ads/js/",
    b"/adserver/",
    b"/adservice.google.",
    b"/adsense/",
    b"/doubleclick/",
    b"/popunder",
    b"/prebid.js",
];

/// Slightly broader path patterns applied only to third-party requests.
const THIRD_PARTY_AD_PATH_PATTERNS: &[&[u8]] = &[
    b"/pixel.gif",
    b"/tracking.js",
];

fn insert_bloom(bloom: &mut [u64; BLOOM_WORDS], domain_lower: &str) {
    let h1 = hash64_fnv1a(domain_lower.as_bytes());
    let h2 = hash64_secondary(h1);
    for i in 0..BLOOM_HASHES {
        let bit = (h1.wrapping_add((i as u64).wrapping_mul(h2))) & BLOOM_BITS_MASK;
        bloom[(bit >> 6) as usize] |= 1u64 << (bit & 63);
    }
}

impl AdBlocker {
    pub fn new(enabled: bool, custom_domains: Vec<String>, whitelist_hosts: Vec<String>) -> Self {
        Self::with_counter(
            enabled,
            custom_domains,
            whitelist_hosts,
            Arc::new(AtomicU64::new(0)),
        )
    }

    pub fn with_counter(
        enabled: bool,
        custom_domains: Vec<String>,
        whitelist_hosts: Vec<String>,
        blocked_count: Arc<AtomicU64>,
    ) -> Self {
        let mut builtin_vec: Vec<(u64, &'static str)> = BUILTIN_AD_DOMAINS
            .iter()
            .map(|&d| (hash64_fnv1a(d.as_bytes()), d))
            .collect();
        builtin_vec.sort_unstable_by_key(|&(h, d)| (h, d));

        let custom_set: HashSet<String> = custom_domains
            .into_iter()
            .map(|d| d.trim().to_ascii_lowercase())
            .filter(|d| !d.is_empty())
            .collect();
        let whitelist_set: HashSet<String> = whitelist_hosts
            .into_iter()
            .map(|h| h.trim().to_ascii_lowercase())
            .filter(|h| !h.is_empty())
            .collect();

        let mut bloom = Box::new([0u64; BLOOM_WORDS]);
        for &d in BUILTIN_AD_DOMAINS {
            insert_bloom(&mut bloom, d);
        }
        for d in &custom_set {
            insert_bloom(&mut bloom, d);
        }

        Self {
            builtin_sorted: builtin_vec.into_boxed_slice(),
            custom_domains: custom_set,
            whitelist_hosts: whitelist_set,
            bloom,
            enabled,
            blocked_count,
        }
    }

    pub fn counter_handle(&self) -> Arc<AtomicU64> {
        Arc::clone(&self.blocked_count)
    }

    pub fn export_bloom_words(&self) -> &[u64; BLOOM_WORDS] {
        &self.bloom
    }

    #[inline]
    pub fn bloom_might_match(&self, host_lower: &str) -> bool {
        let mut cur = host_lower;
        loop {
            let h1 = hash64_fnv1a(cur.as_bytes());
            let h2 = hash64_secondary(h1);
            let mut hit = true;
            for i in 0..BLOOM_HASHES {
                let bit = (h1.wrapping_add((i as u64).wrapping_mul(h2))) & BLOOM_BITS_MASK;
                if (self.bloom[(bit >> 6) as usize] & (1u64 << (bit & 63))) == 0 {
                    hit = false;
                    break;
                }
            }
            if hit {
                return true;
            }
            match cur.find('.') {
                Some(idx) => cur = &cur[idx + 1..],
                None => return false,
            }
        }
    }

    pub fn is_enabled(&self) -> bool {
        self.enabled
    }

    pub fn blocked_count(&self) -> u64 {
        self.blocked_count.load(Ordering::Relaxed)
    }

    pub fn reset_count(&self) {
        self.blocked_count.store(0, Ordering::Relaxed);
    }

    /// Returns true if `request_url` should be blocked when loaded from `page_host`.
    /// Zero heap allocation on the hot path for hosts <= 256 bytes.
    pub fn should_block(&self, request_url: &str, page_host: &str) -> bool {
        if !self.enabled {
            return false;
        }

        let mut page_buf = [0u8; 256];
        let page_h = match ascii_lower_to_buf(page_host, &mut page_buf) {
            Some(s) => s,
            None => return false,
        };
        if !page_h.is_empty() && self.matches_domain_set_str(page_h, &self.whitelist_hosts) {
            return false;
        }

        let Some(req_host_raw) = extract_host_slice(request_url) else {
            return false;
        };
        let mut req_buf = [0u8; 256];
        let req_host = match ascii_lower_to_buf(req_host_raw, &mut req_buf) {
            Some(s) => s,
            None => return false,
        };

        // First-party / same-site (eTLD+1 match): only apply strict ad path patterns
        let same_site = is_same_site(req_host, page_h);
        let matched = if same_site {
            Self::matches_path_patterns(request_url, STRICT_AD_PATH_PATTERNS)
        } else {
            self.matches_builtin(req_host)
                || self.matches_domain_set_str(req_host, &self.custom_domains)
                || Self::matches_path_patterns(request_url, STRICT_AD_PATH_PATTERNS)
                || Self::matches_path_patterns(request_url, THIRD_PARTY_AD_PATH_PATTERNS)
        };

        if matched {
            self.blocked_count.fetch_add(1, Ordering::Relaxed);
        }
        matched
    }

    #[inline]
    fn matches_builtin(&self, host_lower: &str) -> bool {
        let mut cur = host_lower;
        loop {
            let h = hash64_fnv1a(cur.as_bytes());
            if let Ok(mut idx) = self.builtin_sorted.binary_search_by_key(&h, |&(entry_h, _)| entry_h) {
                // Scan left/right in the unlikely event of a 64-bit hash collision
                while idx > 0 && self.builtin_sorted[idx - 1].0 == h {
                    idx -= 1;
                }
                while idx < self.builtin_sorted.len() && self.builtin_sorted[idx].0 == h {
                    if self.builtin_sorted[idx].1 == cur {
                        return true;
                    }
                    idx += 1;
                }
            }
            match cur.find('.') {
                Some(idx) => cur = &cur[idx + 1..],
                None => return false,
            }
        }
    }

    #[inline]
    fn matches_domain_set_str(&self, host_lower: &str, set: &HashSet<String>) -> bool {
        if set.is_empty() || host_lower.is_empty() {
            return false;
        }
        let mut cur = host_lower;
        loop {
            if set.contains(cur) {
                return true;
            }
            match cur.find('.') {
                Some(idx) => cur = &cur[idx + 1..],
                None => return false,
            }
        }
    }

    #[inline]
    fn matches_path_patterns(url: &str, patterns: &[&[u8]]) -> bool {
        // Match only against the URL path (before '?' or '#') to avoid false positives in query strings
        let after_scheme = url.find("://").map(|i| &url[i + 3..]).unwrap_or(url);
        let path_start = after_scheme.find('/').map(|i| &after_scheme[i..]).unwrap_or("");
        let path_end = path_start
            .find(|c| c == '?' || c == '#')
            .unwrap_or(path_start.len());
        let path_bytes = path_start[..path_end].as_bytes();
        patterns
            .iter()
            .any(|p| contains_ascii_case_insensitive(path_bytes, p))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_adblock_domains_same_site_and_whitelist() {
        let blocker = AdBlocker::new(true, vec!["evilads.example".to_string()], vec![]);
        assert!(blocker.should_block(
            "https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js",
            "news.example.com"
        ));
        assert!(blocker.should_block(
            "https://sub.evilads.example/banner.png",
            "news.example.com"
        ));
        assert!(!blocker.should_block("https://news.example.com/main.js", "news.example.com"));
        // Same-site subdomain (eTLD+1 match) must not be blocked even with third-party pixel.gif
        assert!(!blocker.should_block(
            "https://cdn.example.co.jp/images/pixel.gif",
            "www.example.co.jp"
        ));
        assert!(blocker.should_block(
            "https://tracker.other.example/pixel.gif",
            "www.example.co.jp"
        ));
        // Bloom filter must have zero false negatives
        assert!(blocker.bloom_might_match("pagead2.googlesyndication.com"));
        assert!(blocker.bloom_might_match("sub.evilads.example"));
        assert_eq!(blocker.blocked_count(), 3);

        // Whitelist page host
        let whitelisted = AdBlocker::new(
            true,
            vec!["evilads.example".to_string()],
            vec!["news.example.com".to_string()],
        );
        assert!(!whitelisted.should_block("https://sub.doubleclick.net/ad", "news.example.com"));
    }

    #[test]
    fn test_registrable_domain() {
        assert_eq!(registrable_domain("www.example.co.jp"), "example.co.jp");
        assert_eq!(registrable_domain("a.b.example.com"), "example.com");
        assert_eq!(registrable_domain("example.com"), "example.com");
        assert_eq!(registrable_domain("localhost"), "localhost");
        assert!(is_same_site("cdn.yahoo.co.jp", "news.yahoo.co.jp"));
        assert!(!is_same_site("doubleclick.net", "news.yahoo.co.jp"));
    }

    #[test]
    fn test_adblock_hot_path_bench() {
        let blocker = AdBlocker::new(true, vec![], vec![]);
        let url = "https://cdn.static.example.co.jp/assets/app.bundle.js?v=12345";
        let page = "www.example.co.jp";
        let iters = 100_000usize;
        let start = std::time::Instant::now();
        let mut hits = 0usize;
        for _ in 0..iters {
            if blocker.should_block(url, page) {
                hits += 1;
            }
        }
        let elapsed = start.elapsed();
        assert_eq!(hits, 0);
        let ns_per_op = elapsed.as_nanos() / iters as u128;
        eprintln!("adblock::should_block (same-site allow): {ns_per_op} ns/op");
    }
}