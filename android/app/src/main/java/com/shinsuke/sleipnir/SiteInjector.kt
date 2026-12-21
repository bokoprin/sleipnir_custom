package com.shinsuke.sleipnir

import android.net.Uri
import android.webkit.WebMessage
import android.webkit.WebMessagePort
import android.webkit.WebView
import org.json.JSONArray
import org.json.JSONObject

/**
 * Callback interface from injected Pixiv / X WebMessagePort into MainActivity / NativeImageViewerOverlay.
 */
interface ViewerBridgeCallbacks {
    fun onOpenViewer(
        pages: List<ViewerPage>,
        startIndex: Int,
        pageReferer: String?,
        artworkId: String?,
    )
    fun onUpdateViewerPages(
        pages: List<ViewerPage>,
        artworkId: String?,
        selectedIndex: Int?,
    )
    fun onPrefetchUrls(urls: Array<String>)
}

/**
 * Parses and validates JSON messages arriving on a per-WebView main-frame `WebMessagePort`.
 */
object ViewerMessageHandler {
    private const val MAX_PAYLOAD_BYTES = 128 * 1024

    fun handleMessage(
        messageJson: String,
        isIncognito: Boolean,
        isActiveTab: Boolean,
        fallbackPageUrl: String?,
        callbacks: ViewerBridgeCallbacks,
    ) {
        if (isIncognito || !isActiveTab) return
        if (messageJson.isEmpty() || messageJson.length > MAX_PAYLOAD_BYTES) return
        try {
            val env = JSONObject(messageJson)
            when (env.optString("type")) {
                "openViewer" -> {
                    val pages = parseValidatedPages(env.optJSONArray("pages"))
                    if (pages.isEmpty()) return
                    val idx = env.optInt("index", 0).coerceIn(0, pages.size - 1)
                    val artworkId = env.optString("artworkId", "").takeIf { it.isNotBlank() && it.length <= 32 }
                    val ref = safeSiteReferer(fallbackPageUrl)
                    callbacks.onOpenViewer(pages, idx, ref, artworkId)
                }
                "updatePages" -> {
                    val pages = parseValidatedPages(env.optJSONArray("pages"))
                    if (pages.isEmpty()) return
                    val artworkId = env.optString("artworkId", "").takeIf { it.isNotBlank() && it.length <= 32 }
                    val selectedIndex = if (env.has("index") && !env.isNull("index")) {
                        env.optInt("index", 0).coerceIn(0, pages.size - 1)
                    } else {
                        null
                    }
                    callbacks.onUpdateViewerPages(pages, artworkId, selectedIndex)
                }
                "prefetchUrls" -> {
                    val arr = env.optJSONArray("urls") ?: return
                    val limit = arr.length().coerceAtMost(24)
                    val list = ArrayList<String>(limit)
                    for (i in 0 until limit) {
                        val u = arr.optString(i, "")
                        if (ImageProxyClient.isSupportedImageHostFast(u)) {
                            list.add(u)
                        }
                    }
                    if (list.isNotEmpty()) {
                        callbacks.onPrefetchUrls(list.toTypedArray())
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun safeSiteReferer(pageUrl: String?): String? {
        if (pageUrl.isNullOrBlank()) return null
        val host = try {
            Uri.parse(pageUrl).host?.lowercase()?.trimEnd('.') ?: return null
        } catch (_: Exception) {
            return null
        }
        return when {
            host == "pixiv.net" || host.endsWith(".pixiv.net") -> "https://www.pixiv.net/"
            host == "x.com" || host.endsWith(".x.com") -> "https://x.com/"
            host == "twitter.com" || host.endsWith(".twitter.com") -> "https://twitter.com/"
            else -> null
        }
    }

    private fun parseValidatedPages(arr: JSONArray?): List<ViewerPage> {
        if (arr == null) return emptyList()
        val limit = arr.length().coerceAtMost(200)
        val result = ArrayList<ViewerPage>(limit)
        for (i in 0 until limit) {
            val p = arr.optJSONObject(i) ?: continue
            val preview = p.optString("previewUrl", "")
            val high = p.optString("highResUrl", preview)
            val orig = p.optString("origUrl", high)
            if (!ImageProxyClient.isSupportedImageHostFast(preview)) continue
            val validHigh = if (ImageProxyClient.isSupportedImageHostFast(high)) high else preview
            val validOrig = if (ImageProxyClient.isSupportedImageHostFast(orig)) orig else validHigh
            result.add(ViewerPage(previewUrl = preview, highResUrl = validHigh, origUrl = validOrig))
        }
        return result
    }
}

/**
 * Lightweight CSS + capture-phase image tap hook injector for Pixiv and X (Twitter).
 * Uses `WebView.createWebMessageChannel()` + `postWebMessage()` scoped strictly to the main frame
 * and exact HTTPS origin (zero `addJavascriptInterface` exposure to third-party sites/iframes).
 * Preserves native `<video>` and Pixiv ugoira `<canvas>` playback untouched.
 */
object SiteInjector {
    private const val PORT_HANDSHAKE_TYPE = "sleipnir-viewer-init"

    fun allowedOrigin(url: String?): Uri? {
        if (url.isNullOrBlank()) return null
        val uri = try {
            Uri.parse(url)
        } catch (_: Exception) {
            return null
        }
        if (!"https".equals(uri.scheme, ignoreCase = true)) return null
        val host = uri.host?.lowercase()?.trimEnd('.') ?: return null
        val allowed = host == "pixiv.net" ||
            host.endsWith(".pixiv.net") ||
            host == "x.com" ||
            host.endsWith(".x.com") ||
            host == "twitter.com" ||
            host.endsWith(".twitter.com")
        if (!allowed) return null
        return Uri.parse("https://$host")
    }

    fun shouldInject(url: String?): Boolean = allowedOrigin(url) != null

    /**
     * Injects lightweight CSS/JS and establishes a main-frame `WebMessagePort` scoped to the
     * exact HTTPS origin of Pixiv / X. Disabled for incognito tabs.
     * Returns the native-side `WebMessagePort` so the caller can close it on navigation/destroy.
     */
    fun injectWithChannel(
        webView: WebView?,
        url: String?,
        isIncognito: Boolean,
        onMessage: (String) -> Unit,
    ): WebMessagePort? {
        if (isIncognito) return null
        val wv = webView ?: return null
        val origin = allowedOrigin(url) ?: return null

        val ports = try {
            wv.createWebMessageChannel()
        } catch (_: Throwable) {
            return null
        }
        val nativePort = ports[0]
        val jsPort = ports[1]
        nativePort.setWebMessageCallback(object : WebMessagePort.WebMessageCallback() {
            override fun onMessage(port: WebMessagePort, message: WebMessage) {
                val data = message.data ?: return
                onMessage(data)
            }
        })

        wv.evaluateJavascript(INJECT_SCRIPT) {
            try {
                wv.postWebMessage(WebMessage(PORT_HANDSHAKE_TYPE, arrayOf(jsPort)), origin)
            } catch (_: Throwable) {
                try {
                    nativePort.close()
                } catch (_: Throwable) {
                }
            }
        }
        return nativePort
    }

    private const val INJECT_SCRIPT = """
(function() {
  if (!window.__sleipnirMsgBound) {
    window.__sleipnirMsgBound = true;
    window.addEventListener('message', function(e) {
      if (e && e.data === 'sleipnir-viewer-init' && e.ports && e.ports[0]) {
        if (window.__sleipnirPort && typeof window.__sleipnirPort.close === 'function') {
          try { window.__sleipnirPort.close(); } catch (err) {}
        }
        window.__sleipnirPort = e.ports[0];
      }
    });
  }

  if (window.__sleipnirInjected) return;
  window.__sleipnirInjected = true;
  window.__sleipnirPixivReqSeq = 0;

  var host = (location.hostname || '').toLowerCase();
  var isPixiv = host === 'pixiv.net' || host.endsWith('.pixiv.net');
  var isX = host === 'x.com' || host.endsWith('.x.com') || host === 'twitter.com' || host.endsWith('.twitter.com');

  function sendBridge(obj) {
    var p = window.__sleipnirPort;
    if (!p || typeof p.postMessage !== 'function') return false;
    try {
      p.postMessage(JSON.stringify(obj));
      return true;
    } catch (e) {
      return false;
    }
  }

  // Lightweight CSS: apply content-visibility ONLY on X tweets.
  // On Pixiv, generic selectors (li[class*="sc-"], section[role="region"]) collapse/overlap
  // the footer text ("お知らせ 利用規約 ... 日本語 English ...") across artwork images.
  try {
    var existingStyle = document.getElementById('sleipnir-lite-css');
    if (isX) {
      if (!existingStyle) {
        var style = document.createElement('style');
        style.id = 'sleipnir-lite-css';
        style.textContent = 'article[data-testid="tweet"]{content-visibility:auto;contain-intrinsic-size:auto 280px;}';
        (document.head || document.documentElement).appendChild(style);
      }
    } else if (existingStyle && existingStyle.parentNode) {
      existingStyle.parentNode.removeChild(existingStyle);
    }
  } catch (e) {}

  function isTargetImgUrl(u) {
    if (!u || typeof u !== 'string') return false;
    return u.indexOf('https://i.pximg.net/') === 0 || u.indexOf('https://pbs.twimg.com/media/') === 0;
  }

  function toXUrl(u, fmt, name) {
    try {
      var parsed = new URL(u);
      if (parsed.hostname !== 'pbs.twimg.com' || parsed.pathname.indexOf('/media/') !== 0) return u;
      var extMatch = parsed.pathname.match(/\.(jpg|jpeg|png|webp)$/i);
      var targetFmt = fmt || parsed.searchParams.get('format') || (extMatch ? extMatch[1].toLowerCase().replace('jpeg', 'jpg') : 'jpg');
      parsed.pathname = parsed.pathname.replace(/\.(jpg|jpeg|png|webp)$/i, '');
      parsed.searchParams.set('format', targetFmt);
      parsed.searchParams.set('name', name);
      return parsed.toString();
    } catch (e) {
      return u;
    }
  }

  function handleXClick(img, e) {
    var src = img.currentSrc || img.src || '';
    if (src.indexOf('https://pbs.twimg.com/media/') !== 0) return false;
    if (img.naturalWidth > 0 && img.naturalWidth < 180 && img.naturalHeight < 180) return false;
    if (!window.__sleipnirPort) return false;

    var article = img.closest('article[data-testid="tweet"]');
    var imgs = article ? Array.prototype.slice.call(article.querySelectorAll('img[src*="pbs.twimg.com/media/"]')) : [img];
    var pages = [];
    var seen = {};
    var startIndex = 0;
    var matchedClicked = false;
    for (var i = 0; i < imgs.length && pages.length < 4; i++) {
      var u = imgs[i].currentSrc || imgs[i].src || '';
      if (!isTargetImgUrl(u)) continue;
      var med = toXUrl(u, 'webp', 'medium');
      if (seen[med]) continue;
      seen[med] = true;
      if (imgs[i] === img || u === src) {
        startIndex = pages.length;
        matchedClicked = true;
      }
      pages.push({
        previewUrl: med,
        highResUrl: toXUrl(u, 'jpg', 'large'),
        origUrl: toXUrl(u, null, 'orig')
      });
    }
    if (pages.length === 0 || !matchedClicked) return false;

    e.preventDefault();
    e.stopPropagation();
    sendBridge({
      type: 'openViewer',
      pages: pages,
      index: startIndex
    });

    // Prefetch nearby timeline images in background
    try {
      var allImgs = document.querySelectorAll('article[data-testid="tweet"] img[src*="pbs.twimg.com/media/"]');
      var prefetch = [];
      for (var j = 0; j < allImgs.length && prefetch.length < 8; j++) {
        var pu = toXUrl(allImgs[j].currentSrc || allImgs[j].src || '', 'webp', 'medium');
        if (isTargetImgUrl(pu) && !seen[pu]) {
          seen[pu] = true;
          prefetch.push(pu);
        }
      }
      if (prefetch.length > 0) sendBridge({ type: 'prefetchUrls', urls: prefetch });
    } catch (err) {}
    return true;
  }

  function handlePixivClick(img, e) {
    var src = img.currentSrc || img.src || '';
    if (src.indexOf('https://i.pximg.net/') !== 0) return false;
    if (src.indexOf('user-profile') >= 0) return false;
    if (img.naturalWidth > 0 && img.naturalWidth < 180 && img.naturalHeight < 180) return false;
    if (img.closest('canvas')) return false;
    var match = location.pathname.match(/\/artworks\/(\d+)/);
    if (!match || !window.__sleipnirPort) return false;

    var illustId = match[1];
    // Reject unrelated/recommended artwork thumbnails whose URL does not belong to this artwork ID
    if (src.indexOf('/' + illustId + '_') < 0) return false;
    var link = img.closest('a[href*="/artworks/"]');
    if (link) {
      var lm = (link.getAttribute('href') || '').match(/\/artworks\/(\d+)/);
      if (lm && lm[1] !== illustId) return false;
    }

    var rect = img.getBoundingClientRect();
    if (rect.width < 160 || rect.height < 160) return false;

    var pageMatch = src.match(/_p(\d+)/);
    var tappedPage = pageMatch ? parseInt(pageMatch[1], 10) : 0;

    e.preventDefault();
    e.stopPropagation();

    var reqSeq = ++window.__sleipnirPixivReqSeq;

    // Stage 1: Open immediately using currently displayed preview image (already in Rust L1 RAM)
    sendBridge({
      type: 'openViewer',
      pages: [{ previewUrl: src, highResUrl: src, origUrl: src }],
      index: 0,
      artworkId: illustId
    });

    // Stage 2: Fetch full pages list using authenticated same-origin WebView session
    fetch('/ajax/illust/' + illustId + '/pages', { credentials: 'include' })
      .then(function(r) { return r.ok ? r.json() : null; })
      .then(function(data) {
        if (reqSeq !== window.__sleipnirPixivReqSeq) return;
        if (!data || data.error || !Array.isArray(data.body) || data.body.length === 0) return;
        var pages = [];
        var pref = [];
        for (var i = 0; i < data.body.length; i++) {
          var item = data.body[i];
          var urls = item && item.urls;
          if (!urls) continue;
          var reg = urls.regular || urls.small || urls.original;
          var orig = urls.original || reg;
          if (!isTargetImgUrl(reg)) continue;
          pages.push({ previewUrl: reg, highResUrl: reg, origUrl: orig });
          if (i >= tappedPage && i < tappedPage + 3 && isTargetImgUrl(reg)) pref.push(reg);
        }
        if (pages.length > 0 && window.__sleipnirPort) {
          var targetIdx = tappedPage < pages.length ? tappedPage : 0;
          sendBridge({ type: 'updatePages', pages: pages, artworkId: illustId, index: targetIdx });
          if (pref.length > 0) sendBridge({ type: 'prefetchUrls', urls: pref });
        }
      })
      .catch(function() {});
    return true;
  }

  document.addEventListener('click', function(e) {
    if (!e || !e.target) return;
    if (e.target.closest('video,canvas')) return;
    var img = e.target.tagName === 'IMG' ? e.target : (e.target.querySelector && e.target.closest('a') ? e.target.closest('a').querySelector('img') : null);
    if (!img) return;
    if (isX) {
      handleXClick(img, e);
    } else if (isPixiv) {
      handlePixivClick(img, e);
    }
  }, true);
})();
"""
}
