use crate::url_utils::extract_host;
use std::collections::HashSet;
use std::sync::atomic::{AtomicU64, Ordering};

/// High-speed domain & URL pattern ad/tracker blocker.
pub struct AdBlocker {
    builtin_domains: HashSet<&'static str>,
    custom_domains: HashSet<String>,
    whitelist_hosts: HashSet<String>,
    enabled: bool,
    blocked_count: AtomicU64,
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
    // Japan Ad Networks (sleipnir mobile users frequently browse JP sites)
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

const AD_PATH_PATTERNS: &[&str] = &[
    "/pagead/",
    "/ads/js/",
    "/adserver/",
    "/adservice.",
    "/adsense/",
    "/doubleclick/",
    "/popunder",
    "/pixel.gif",
    "/tracking.js",
    "/prebid.js",
];

impl AdBlocker {
    pub fn new(enabled: bool, custom_domains: Vec<String>, whitelist_hosts: Vec<String>) -> Self {
        let builtin_domains: HashSet<&'static str> = BUILTIN_AD_DOMAINS.iter().copied().collect();
        let custom_domains = custom_domains
            .into_iter()
            .map(|d| d.trim().to_ascii_lowercase())
            .filter(|d| !d.is_empty())
            .collect();
        let whitelist_hosts = whitelist_hosts
            .into_iter()
            .map(|h| h.trim().to_ascii_lowercase())
            .filter(|h| !h.is_empty())
            .collect();

        Self {
            builtin_domains,
            custom_domains,
            whitelist_hosts,
            enabled,
            blocked_count: AtomicU64::new(0),
        }
    }

    pub fn set_enabled(&mut self, enabled: bool) {
        self.enabled = enabled;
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

    pub fn add_custom_domain(&mut self, domain: &str) -> bool {
        let d = domain.trim().to_ascii_lowercase();
        if d.is_empty() {
            return false;
        }
        self.custom_domains.insert(d)
    }

    pub fn remove_custom_domain(&mut self, domain: &str) -> bool {
        self.custom_domains.remove(&domain.trim().to_ascii_lowercase())
    }

    pub fn custom_domains_list(&self) -> Vec<String> {
        let mut v: Vec<String> = self.custom_domains.iter().cloned().collect();
        v.sort();
        v
    }

    pub fn toggle_whitelist(&mut self, host: &str) -> bool {
        let h = host.trim().to_ascii_lowercase();
        if h.is_empty() {
            return false;
        }
        if self.whitelist_hosts.contains(&h) {
            self.whitelist_hosts.remove(&h);
            false
        } else {
            self.whitelist_hosts.insert(h);
            true
        }
    }

    pub fn is_whitelisted(&self, host: &str) -> bool {
        let h = host.trim().to_ascii_lowercase();
        self.matches_domain_set_str(&h, &self.whitelist_hosts)
    }

    pub fn whitelist_list(&self) -> Vec<String> {
        let mut v: Vec<String> = self.whitelist_hosts.iter().cloned().collect();
        v.sort();
        v
    }

    pub fn replace_lists(&mut self, custom: Vec<String>, whitelist: Vec<String>) {
        self.custom_domains = custom
            .into_iter()
            .map(|d| d.trim().to_ascii_lowercase())
            .filter(|d| !d.is_empty())
            .collect();
        self.whitelist_hosts = whitelist
            .into_iter()
            .map(|h| h.trim().to_ascii_lowercase())
            .filter(|h| !h.is_empty())
            .collect();
    }

    /// Returns true if `request_url` should be blocked when loaded from `page_host`.
    pub fn should_block(&self, request_url: &str, page_host: &str) -> bool {
        if !self.enabled {
            return false;
        }

        let page_h = page_host.trim().to_ascii_lowercase();
        if !page_h.is_empty() && self.matches_domain_set_str(&page_h, &self.whitelist_hosts) {
            return false;
        }

        let Some(req_host) = extract_host(request_url) else {
            return false;
        };

        // For same-host subresources, only apply strict ad path rules (never block first-party host itself)
        let is_same_host = !page_h.is_empty() && req_host == page_h;
        let matched = if is_same_host {
            Self::matches_path_pattern(request_url)
        } else {
            self.matches_builtin(&req_host)
                || self.matches_domain_set_str(&req_host, &self.custom_domains)
                || Self::matches_path_pattern(request_url)
        };

        if matched {
            self.blocked_count.fetch_add(1, Ordering::Relaxed);
        }
        matched
    }

    fn matches_builtin(&self, host: &str) -> bool {
        let mut cur = host;
        loop {
            if self.builtin_domains.contains(cur) {
                return true;
            }
            match cur.find('.') {
                Some(idx) => cur = &cur[idx + 1..],
                None => return false,
            }
        }
    }

    fn matches_domain_set_str(&self, host: &str, set: &HashSet<String>) -> bool {
        if set.is_empty() || host.is_empty() {
            return false;
        }
        let mut cur = host;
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

    fn matches_path_pattern(url: &str) -> bool {
        // Match only against the URL path (before '?' or '#') to avoid false positives in query strings
        let after_scheme = url.find("://").map(|i| &url[i + 3..]).unwrap_or(url);
        let path_start = after_scheme.find('/').map(|i| &after_scheme[i..]).unwrap_or("");
        let path_only = path_start.split(['?', '#']).next().unwrap_or("");
        let lower = path_only.to_ascii_lowercase();
        AD_PATH_PATTERNS.iter().any(|p| lower.contains(p))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_adblock_domains_and_whitelist() {
        let mut blocker = AdBlocker::new(true, vec!["evilads.example".to_string()], vec![]);
        assert!(blocker.should_block("https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js", "news.example.com"));
        assert!(blocker.should_block("https://sub.evilads.example/banner.png", "news.example.com"));
        assert!(!blocker.should_block("https://news.example.com/main.js", "news.example.com"));
        assert_eq!(blocker.blocked_count(), 2);

        // Whitelist page host
        assert!(blocker.toggle_whitelist("news.example.com"));
        assert!(!blocker.should_block("https://sub.doubleclick.net/ad", "news.example.com"));
    }
}
