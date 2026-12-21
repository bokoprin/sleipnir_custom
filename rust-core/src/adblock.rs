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

/// Fast O(1) dispatch for common two-label public suffixes (zero linear scan).
#[inline]
fn is_two_label_public_suffix(last_two: &str) -> bool {
    let b = last_two.as_bytes();
    let len = b.len();
    if len < 5 || len > 6 {
        return false;
    }
    // Dispatch on last two bytes (ccTLD)
    match (b[len - 2], b[len - 1]) {
        (b'j', b'p') => matches!(
            last_two,
            "co.jp" | "ne.jp" | "or.jp" | "ac.jp" | "go.jp" | "ed.jp" | "gr.jp" | "lg.jp" | "ad.jp"
        ),
        (b'u', b'k') => matches!(
            last_two,
            "co.uk" | "org.uk" | "gov.uk" | "ac.uk" | "me.uk" | "net.uk"
        ),
        (b'a', b'u') => matches!(
            last_two,
            "com.au" | "net.au" | "org.au" | "edu.au" | "gov.au"
        ),
        (b'n', b'z') => matches!(last_two, "co.nz" | "net.nz" | "org.nz"),
        (b'k', b'r') => matches!(last_two, "co.kr" | "or.kr" | "ne.kr" | "go.kr" | "ac.kr"),
        (b'c', b'n') => matches!(last_two, "com.cn" | "net.cn" | "org.cn" | "gov.cn" | "edu.cn"),
        (b't', b'w') => matches!(last_two, "com.tw" | "net.tw" | "org.tw"),
        (b'h', b'k') => matches!(last_two, "com.hk" | "net.hk" | "org.hk"),
        (b's', b'g') => matches!(last_two, "com.sg" | "net.sg" | "org.sg"),
        (b'b', b'r') => matches!(last_two, "com.br" | "net.br" | "org.br"),
        (b'i', b'n') => matches!(last_two, "co.in" | "net.in" | "org.in"),
        (b'i', b'd') => matches!(last_two, "co.id" | "or.id" | "web.id"),
        (b't', b'h') => matches!(last_two, "co.th" | "in.th" | "or.th"),
        (b'm', b'x') => matches!(last_two, "com.mx" | "org.mx"),
        (b'z', b'a') => matches!(last_two, "co.za" | "org.za"),
        _ => false,
    }
}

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
    let bytes = h.as_bytes();
    // Fast IPv4/IPv6 check: only inspect when first byte is digit or ':' or contains ':'
    if bytes[0].is_ascii_digit() && bytes.iter().all(|&b| b.is_ascii_digit() || b == b'.') {
        return h;
    }
    if bytes.contains(&b':') {
        return h;
    }
    let Some(last_dot) = bytes.iter().rposition(|&b| b == b'.') else {
        return h;
    };
    let Some(second_dot) = bytes[..last_dot].iter().rposition(|&b| b == b'.') else {
        return h;
    };
    let last_two = &h[second_dot + 1..];
    if is_two_label_public_suffix(last_two) {
        match bytes[..second_dot].iter().rposition(|&b| b == b'.') {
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
fn ascii_lower_to_buf<'a>(input: &'a str, buf: &'a mut [u8; 256]) -> Option<&'a str> {
    let trimmed = input.trim().trim_end_matches('.');
    let bytes = trimmed.as_bytes();
    if bytes.len() > buf.len() {
        return None;
    }
    // Fast path: if already lowercase ASCII (99%+ of URLs), return slice with zero copy!
    if !bytes.iter().any(|&b| b.is_ascii_uppercase()) {
        return Some(trimmed);
    }
    for (dst, &src) in buf[..bytes.len()].iter_mut().zip(bytes.iter()) {
        *dst = src.to_ascii_lowercase();
    }
    // SAFETY: input is valid UTF-8 and ASCII lowercasing preserves UTF-8 validity
    std::str::from_utf8(&buf[..bytes.len()]).ok()
}

/// Single-pass slash-anchored matcher for ad path patterns.
/// All patterns start with '/', so we only inspect positions starting at '/' and dispatch on the
/// second byte (a, d, p, t) — skipping 95%+ of bytes in a single branchless scan.
#[inline]
fn matches_strict_path_fast(path: &[u8]) -> bool {
    let len = path.len();
    if len < 8 {
        return false;
    }
    let mut i = 0usize;
    while i + 8 <= len {
        if path[i] == b'/' {
            let next = path[i + 1] | 0x20; // fast ASCII lowercase for alpha
            let rem = &path[i..];
            match next {
                b'p' => {
                    if (rem.len() >= 8 && rem[..8].eq_ignore_ascii_case(b"/pagead/"))
                        || (rem.len() >= 9 && rem[..9].eq_ignore_ascii_case(b"/popunder"))
                        || (rem.len() >= 10 && rem[..10].eq_ignore_ascii_case(b"/prebid.js"))
                    {
                        return true;
                    }
                }
                b'a' => {
                    if (rem.len() >= 8 && rem[..8].eq_ignore_ascii_case(b"/ads/js/"))
                        || (rem.len() >= 10 && rem[..10].eq_ignore_ascii_case(b"/adserver/"))
                        || (rem.len() >= 9 && rem[..9].eq_ignore_ascii_case(b"/adsense/"))
                        || (rem.len() >= 18
                            && rem[..18].eq_ignore_ascii_case(b"/adservice.google."))
                    {
                        return true;
                    }
                }
                b'd' => {
                    if rem.len() >= 13 && rem[..13].eq_ignore_ascii_case(b"/doubleclick/") {
                        return true;
                    }
                }
                _ => {}
            }
        }
        i += 1;
    }
    false
}

#[inline]
fn matches_third_party_path_fast(path: &[u8]) -> bool {
    let len = path.len();
    if len < 8 {
        return false;
    }
    let mut i = 0usize;
    while i + 8 <= len {
        if path[i] == b'/' {
            let next = path[i + 1] | 0x20;
            let rem = &path[i..];
            match next {
                b'p' => {
                    if (rem.len() >= 8 && rem[..8].eq_ignore_ascii_case(b"/pagead/"))
                        || (rem.len() >= 9 && rem[..9].eq_ignore_ascii_case(b"/popunder"))
                        || (rem.len() >= 10 && rem[..10].eq_ignore_ascii_case(b"/prebid.js"))
                        || (rem.len() >= 10 && rem[..10].eq_ignore_ascii_case(b"/pixel.gif"))
                    {
                        return true;
                    }
                }
                b'a' => {
                    if (rem.len() >= 8 && rem[..8].eq_ignore_ascii_case(b"/ads/js/"))
                        || (rem.len() >= 10 && rem[..10].eq_ignore_ascii_case(b"/adserver/"))
                        || (rem.len() >= 9 && rem[..9].eq_ignore_ascii_case(b"/adsense/"))
                        || (rem.len() >= 18
                            && rem[..18].eq_ignore_ascii_case(b"/adservice.google."))
                    {
                        return true;
                    }
                }
                b'd' => {
                    if rem.len() >= 13 && rem[..13].eq_ignore_ascii_case(b"/doubleclick/") {
                        return true;
                    }
                }
                b't' => {
                    if rem.len() >= 12 && rem[..12].eq_ignore_ascii_case(b"/tracking.js") {
                        return true;
                    }
                }
                _ => {}
            }
        }
        i += 1;
    }
    false
}

#[inline]
fn extract_path_bytes(url: &str) -> &[u8] {
    let b = url.as_bytes();
    // Skip scheme "http://" or "https://" strictly
    let start = if b.len() >= 7 && b[..7].eq_ignore_ascii_case(b"http://") {
        7
    } else if b.len() >= 8 && b[..8].eq_ignore_ascii_case(b"https://") {
        8
    } else if let Some(pos) = url.find("://") {
        pos + 3
    } else {
        0
    };
    let Some(slash_rel) = b[start..].iter().position(|&c| c == b'/') else {
        return b"";
    };
    let path_start = start + slash_rel;
    let rest = &b[path_start..];
    let path_end = rest
        .iter()
        .position(|&c| c == b'?' || c == b'#')
        .unwrap_or(rest.len());
    &rest[..path_end]
}

/// High-speed, lock-free, zero-allocation domain & URL pattern ad/tracker blocker.
pub struct AdBlocker {
    /// Open-addressing power-of-2 hash table for O(1) builtin domain lookup.
    builtin_table: Box<[(u64, &'static str)]>,
    builtin_mask: usize,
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
        // Build O(1) open-addressing hash table (load factor < 0.35 -> 512 slots for ~170 domains)
        let cap = (BUILTIN_AD_DOMAINS.len() * 3).next_power_of_two().max(512);
        let mask = cap - 1;
        let mut table = vec![(0u64, ""); cap];
        for &d in BUILTIN_AD_DOMAINS {
            let h = hash64_fnv1a(d.as_bytes()) | 1; // ensure non-zero sentinel
            let mut idx = (h as usize) & mask;
            while table[idx].0 != 0 {
                idx = (idx + 1) & mask;
            }
            table[idx] = (h, d);
        }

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
            builtin_table: table.into_boxed_slice(),
            builtin_mask: mask,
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
    /// Zero heap allocation and zero stack-buffer copy on the common lowercase ASCII hot path.
    #[inline]
    pub fn should_block(&self, request_url: &str, page_host: &str) -> bool {
        if !self.enabled {
            return false;
        }

        let mut page_buf = [0u8; 256];
        let page_h = match ascii_lower_to_buf(page_host, &mut page_buf) {
            Some(s) => s,
            None => return false,
        };
        if !self.whitelist_hosts.is_empty()
            && !page_h.is_empty()
            && self.matches_domain_set_str(page_h, &self.whitelist_hosts)
        {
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
            matches_strict_path_fast(extract_path_bytes(request_url))
        } else {
            self.matches_builtin(req_host)
                || self.matches_domain_set_str(req_host, &self.custom_domains)
                || matches_third_party_path_fast(extract_path_bytes(request_url))
        };

        if matched {
            self.blocked_count.fetch_add(1, Ordering::Relaxed);
        }
        matched
    }

    #[inline]
    fn matches_builtin(&self, host_lower: &str) -> bool {
        let mut cur = host_lower;
        let mask = self.builtin_mask;
        loop {
            let h = hash64_fnv1a(cur.as_bytes()) | 1;
            let mut idx = (h as usize) & mask;
            loop {
                let (eh, ed) = self.builtin_table[idx];
                if eh == 0 {
                    break;
                }
                if eh == h && ed == cur {
                    return true;
                }
                idx = (idx + 1) & mask;
            }
            match cur.find('.') {
                Some(dot) => cur = &cur[dot + 1..],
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
        let iters = 200_000usize;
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