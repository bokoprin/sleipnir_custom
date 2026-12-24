package com.shinsuke.sleipnir

import android.net.Uri
import android.webkit.WebMessage
import android.webkit.WebMessagePort
import android.webkit.WebView
import org.json.JSONArray
import org.json.JSONObject

enum class ViewerSite {
    NONE,
    X,
    PIXIV,
}

/**
 * Callback interface from injected Pixiv / X WebMessagePort into MainActivity / NativeImageViewerOverlay.
 */
interface ViewerBridgeCallbacks {
    fun onOpenViewer(
        pages: List<ViewerPage>,
        startIndex: Int,
        pageReferer: String?,
        artworkId: String?,
        site: ViewerSite,
    )
    fun onUpdateViewerPages(
        pages: List<ViewerPage>,
        artworkId: String?,
        selectedIndex: Int?,
    )
    fun onPrefetchUrls(urls: Array<String>)
    fun onEngageResult(message: String)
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
                    val site = resolveViewerSite(env.optString("site", ""), fallbackPageUrl)
                    callbacks.onOpenViewer(pages, idx, ref, artworkId, site)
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
                "engageResult" -> {
                    val msg = env.optString("message", "").trim()
                    if (msg.isNotEmpty() && msg.length <= 120) {
                        callbacks.onEngageResult(msg)
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun resolveViewerSite(siteHint: String, pageUrl: String?): ViewerSite {
        when (siteHint.lowercase()) {
            "x" -> return ViewerSite.X
            "pixiv" -> return ViewerSite.PIXIV
        }
        if (pageUrl.isNullOrBlank()) return ViewerSite.NONE
        val host = try {
            Uri.parse(pageUrl).host?.lowercase()?.trimEnd('.') ?: return ViewerSite.NONE
        } catch (_: Exception) {
            return ViewerSite.NONE
        }
        return when {
            host == "pixiv.net" || host.endsWith(".pixiv.net") -> ViewerSite.PIXIV
            host == "x.com" || host.endsWith(".x.com") || host == "twitter.com" || host.endsWith(".twitter.com") -> ViewerSite.X
            else -> ViewerSite.NONE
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
 * Supports bidirectional commands (X like+repost, Pixiv bookmark) triggered from NativeImageViewerOverlay.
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
        isStillActive: (WebMessagePort) -> Boolean = { true },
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
            if (!isStillActive(nativePort)) {
                try {
                    jsPort.close()
                } catch (_: Throwable) {
                }
                return@evaluateJavascript
            }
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

  function bindPort(port) {
    if (window.__sleipnirPort && typeof window.__sleipnirPort.close === 'function') {
      try { window.__sleipnirPort.close(); } catch (err) {}
    }
    window.__sleipnirPort = port;
    port.onmessage = function(ev) {
      if (!ev || !ev.data) return;
      try {
        var cmd = JSON.parse(ev.data);
        if (cmd && cmd.type === 'engage') {
          if (cmd.site === 'x' && typeof window.__sleipnirEngageX === 'function') {
            window.__sleipnirEngageX(cmd.itemId || '');
          } else if (cmd.site === 'pixiv' && typeof window.__sleipnirEngagePixiv === 'function') {
            window.__sleipnirEngagePixiv(cmd.itemId || '');
          }
        }
      } catch (err) {}
    };
  }

  if (!window.__sleipnirMsgBound) {
    window.__sleipnirMsgBound = true;
    window.addEventListener('message', function(e) {
      // Only accept WebMessageChannel handshake from native Android postWebMessage (source === null).
      if (!e || e.source !== null) return;
      if (e.data === 'sleipnir-viewer-init' && e.ports && e.ports[0]) {
        bindPort(e.ports[0]);
      }
    });
  }

  var host = (location.hostname || '').toLowerCase();
  var isPixiv = host === 'pixiv.net' || host.endsWith('.pixiv.net');
  var isX = host === 'x.com' || host.endsWith('.x.com') || host === 'twitter.com' || host.endsWith('.twitter.com');

  function extractMediaId(url) {
    if (!url || typeof url !== 'string') return '';
    var m = url.match(/pbs\.twimg\.com\/media\/([A-Za-z0-9_-]+)/);
    return (m && m[1]) ? m[1] : '';
  }

  function hasLikeControl(el) {
    return !!(el && el.querySelector && el.querySelector('[data-testid="like"],[data-testid="unlike"]'));
  }

  function findTweetContainerFromEl(el) {
    if (!el || !el.closest) return null;
    var candidates = [
      el.closest('article[data-testid="tweet"]'),
      el.closest('article'),
      el.closest('[data-testid="cellInnerDiv"]')
    ];
    for (var i = 0; i < candidates.length; i++) {
      if (candidates[i] && hasLikeControl(candidates[i])) {
        return candidates[i];
      }
    }
    var cur = el.parentElement;
    for (var depth = 0; depth < 18 && cur; depth++) {
      if (cur.querySelectorAll) {
        var likes = cur.querySelectorAll('[data-testid="like"],[data-testid="unlike"]');
        if (likes.length === 1) return cur;
        if (likes.length > 1) break;
      }
      cur = cur.parentElement;
    }
    return null;
  }

  function findXArticle(tweetId, mediaId) {
    var safeId = /^\d+$/.test(tweetId || '') ? tweetId : '';
    var safeMediaId = /^[A-Za-z0-9_-]+$/.test(mediaId || '') ? mediaId : '';
    var cached = window.__sleipnirActiveXArticle;
    if (cached && document.contains(cached) && hasLikeControl(cached)) {
      if (!safeId || cached.querySelector('a[href*="/status/' + safeId + '"]')) {
        return cached;
      }
    }
    if (safeId) {
      var links = document.querySelectorAll('a[href*="/status/' + safeId + '"]');
      for (var i = 0; i < links.length; i++) {
        var cont = findTweetContainerFromEl(links[i]);
        if (cont) return cont;
      }
    }
    if (safeMediaId) {
      var imgs = document.querySelectorAll('img[src*="/media/' + safeMediaId + '"]');
      for (var j = 0; j < imgs.length; j++) {
        var imgCont = findTweetContainerFromEl(imgs[j]);
        if (imgCont) return imgCont;
      }
    }
    return null;
  }

  window.__sleipnirEngageX = function(tweetId) {
    if (window.__sleipnirEngagingX) return;
    window.__sleipnirEngagingX = true;
    var finishX = function(msg) {
      window.__sleipnirEngagingX = false;
      sendBridge({ type: 'engageResult', message: msg });
    };

    var targetId = tweetId || window.__sleipnirActiveXTweetId || '';
    var targetMediaId = window.__sleipnirActiveXMediaId || '';
    var art = findXArticle(targetId, targetMediaId);
    if (!art) {
      finishX('保存しました（対象ポストが見つかりません）');
      return;
    }

    var liked = false;
    var alreadyLiked = false;
    var likeBtn = art.querySelector('[data-testid="like"]');
    var unlikeBtn = art.querySelector('[data-testid="unlike"]');
    if (unlikeBtn) {
      alreadyLiked = true;
    } else if (likeBtn && !likeBtn.disabled && likeBtn.getAttribute('aria-disabled') !== 'true') {
      likeBtn.click();
      liked = true;
    }

    var rtBtn = art.querySelector('[data-testid="retweet"]');
    var unrtBtn = art.querySelector('[data-testid="unretweet"]');
    if (unrtBtn) {
      finishX(liked ? '保存 + ♥しました（🔁済み）' : (alreadyLiked ? '保存しました（♥・🔁済み）' : '保存しました（🔁済み）'));
      return;
    }

    if (!rtBtn || rtBtn.disabled || rtBtn.getAttribute('aria-disabled') === 'true') {
      finishX(liked ? '保存 + ♥しました（リポスト不可）' : (alreadyLiked ? '保存しました（♥済み・リポスト不可）' : '保存しました'));
      return;
    }

    setTimeout(function() {
      var freshArt = findXArticle(targetId, targetMediaId);
      if (!freshArt) {
        finishX(liked ? '保存 + ♥しました（🔁対象見失い）' : '保存しました（🔁対象見失い）');
        return;
      }
      if (freshArt.querySelector('[data-testid="unretweet"]')) {
        finishX(liked ? '保存 + ♥しました（🔁済み）' : (alreadyLiked ? '保存しました（♥・🔁済み）' : '保存しました（🔁済み）'));
        return;
      }
      var freshRtBtn = freshArt.querySelector('[data-testid="retweet"]');
      if (!freshRtBtn || !document.contains(freshRtBtn) || freshRtBtn.disabled || freshRtBtn.getAttribute('aria-disabled') === 'true') {
        finishX(liked ? '保存 + ♥しました（リポスト不可）' : (alreadyLiked ? '保存しました（♥済み・リポスト不可）' : '保存しました'));
        return;
      }
      try {
        freshRtBtn.click();
      } catch (e) {
        finishX(liked ? '保存 + ♥しました' : '保存しました');
        return;
      }
      var tries = 0;
      var poll = setInterval(function() {
        tries++;
        var confirmBtn = document.querySelector('[data-testid="retweetConfirm"]');
        if (confirmBtn) {
          clearInterval(poll);
          try { confirmBtn.click(); } catch (e) {}
          finishX(liked ? '保存 + ♥・🔁しました' : (alreadyLiked ? '保存 + 🔁しました（♥済み）' : '保存 + 🔁しました'));
        } else if (tries >= 15) {
          clearInterval(poll);
          finishX(liked ? '保存 + ♥しました（🔁確認タイムアウト）' : '保存しました（🔁確認タイムアウト）');
        }
      }, 60);
    }, 180);
  };

  function isPixivLoggedInDom() {
    try {
      var mg = document.getElementById('meta-global-data');
      if (mg) {
        var parsed = JSON.parse(mg.getAttribute('content') || '{}');
        if (parsed && parsed.userData !== null && parsed.userData !== undefined) return true;
      }
    } catch (e) {}
    return false;
  }

  function extractPixivCsrfToken() {
    try {
      if (window.pixiv && window.pixiv.context && window.pixiv.context.token) {
        return window.pixiv.context.token;
      }
    } catch (e) {}
    try {
      var mg = document.getElementById('meta-global-data');
      if (mg) {
        var parsed = JSON.parse(mg.getAttribute('content') || '{}');
        if (parsed && parsed.token) return parsed.token;
      }
    } catch (e) {}
    try {
      var nodes = document.querySelectorAll('meta[content*="token"],script');
      for (var i = 0; i < nodes.length; i++) {
        var txt = nodes[i].tagName === 'META' ? (nodes[i].getAttribute('content') || '') : (nodes[i].textContent || '');
        if (txt.indexOf('token') < 0) continue;
        var m = txt.match(/\\?"token\\?"\s*:\s*\\?"([a-f0-9]{32})\\?"/i);
        if (m && m[1]) return m[1];
      }
    } catch (e) {}
    return null;
  }

  function clickPixivBookmarkFallback() {
    if (!isPixivLoggedInDom()) return 'not_logged_in';
    var root = document.querySelector('main') || document;
    var btn = root.querySelector('button.gtm-main-bookmark');
    if (!btn) return 'not_found';
    var label = (btn.getAttribute('aria-label') || '') + ' ' + (btn.getAttribute('title') || '');
    if (btn.getAttribute('aria-pressed') === 'true' || label.indexOf('編集') >= 0 || label.indexOf('解除') >= 0 || label.indexOf('Edit') >= 0) {
      return 'already';
    }
    var paths = btn.querySelectorAll('svg path');
    for (var i = 0; i < paths.length; i++) {
      var fill = (window.getComputedStyle(paths[i]).fill || '').toLowerCase();
      if (fill.indexOf('255, 64, 96') >= 0 || fill === '#ff4060' || fill.indexOf('rgb(255, 64, 96)') >= 0) {
        return 'already';
      }
    }
    btn.click();
    return 'clicked';
  }

  window.__sleipnirEngagePixiv = function(illustId) {
    if (window.__sleipnirEngagingPixiv) return;
    window.__sleipnirEngagingPixiv = true;
    var finishPixiv = function(msg) {
      window.__sleipnirEngagingPixiv = false;
      sendBridge({ type: 'engageResult', message: msg });
    };
    var runFallback = function() {
      var fb = clickPixivBookmarkFallback();
      if (fb === 'clicked') {
        finishPixiv('保存 + ブックマークしました');
      } else if (fb === 'already') {
        finishPixiv('保存しました（ブックマーク済み）');
      } else if (fb === 'not_logged_in') {
        finishPixiv('保存しました（Pixiv にログインしてください）');
      } else {
        finishPixiv('保存しました（ブックマーク失敗）');
      }
    };

    var id = /^\d+$/.test(illustId || '') ? illustId : '';
    if (!id) {
      var m = location.pathname.match(/\/artworks\/(\d+)/);
      if (m) id = m[1];
    }
    if (!id) {
      finishPixiv('保存しました（作品ID不明）');
      return;
    }

    var token = extractPixivCsrfToken();
    // Always check existing bookmark state first so we never overwrite private/tag/comment settings.
    fetch('/ajax/illust/' + id, { credentials: 'include' })
      .then(function(r) {
        if (r.status === 401 || r.status === 403) return { __authError: true };
        return r.ok ? r.json() : null;
      })
      .then(function(info) {
        if (info && info.__authError) {
          finishPixiv('保存しました（Pixiv にログインしてください）');
          return null;
        }
        if (info && info.body && info.body.bookmarkData) {
          finishPixiv('保存しました（ブックマーク済み）');
          return null;
        }
        if (!token) {
          runFallback();
          return null;
        }
        return fetch('/ajax/illusts/bookmarks/add', {
          method: 'POST',
          credentials: 'include',
          headers: {
            'Content-Type': 'application/json; charset=utf-8',
            'x-csrf-token': token
          },
          body: JSON.stringify({
            illust_id: String(id),
            restrict: 0,
            comment: '',
            tags: []
          })
        }).then(function(r) {
          if (r.status === 401 || r.status === 403) return { __authError: true };
          return r.ok ? r.json() : null;
        });
      })
      .then(function(data) {
        if (!data) return;
        if (data.__authError) {
          finishPixiv('保存しました（Pixiv にログインしてください）');
        } else if (data.error === false) {
          finishPixiv('保存 + ブックマークしました');
        } else {
          runFallback();
        }
      })
      .catch(function() {
        runFallback();
      });
  };

  if (window.__sleipnirInjected) return;
  window.__sleipnirInjected = true;
  window.__sleipnirPixivReqSeq = 0;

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

  function extractTweetId(article, img) {
    try {
      if (img && img.closest) {
        var imgLink = img.closest('a[href*="/status/"]');
        if (imgLink) {
          var im = (imgLink.getAttribute('href') || '').match(/\/status\/(\d+)/);
          if (im && im[1]) return im[1];
        }
      }
      if (article) {
        var timeEl = article.querySelector('a[href*="/status/"] time');
        if (timeEl) {
          var tLink = timeEl.closest('a[href*="/status/"]');
          if (tLink) {
            var tm = (tLink.getAttribute('href') || '').match(/\/status\/(\d+)/);
            if (tm && tm[1]) return tm[1];
          }
        }
        var photoLink = article.querySelector('a[href*="/photo/"]');
        if (photoLink) {
          var pm = (photoLink.getAttribute('href') || '').match(/\/status\/(\d+)\/photo\//);
          if (pm && pm[1]) return pm[1];
        }
      }
      var pathMatch = location.pathname.match(/\/status\/(\d+)/);
      if (pathMatch && pathMatch[1]) return pathMatch[1];
      if (article) {
        var link = article.querySelector('a[href*="/status/"]');
        if (link) {
          var m = (link.getAttribute('href') || '').match(/\/status\/(\d+)/);
          if (m && m[1]) return m[1];
        }
      }
    } catch (e) {}
    return '';
  }

  function findXMediaContainer(img) {
    if (!img || !img.closest) return null;
    var direct = img.closest('article[data-testid="tweet"]')
      || img.closest('article')
      || img.closest('[data-testid="cellInnerDiv"]');
    if (direct) return direct;
    var cur = img.parentElement;
    for (var depth = 0; depth < 10 && cur; depth++) {
      if (cur.querySelectorAll) {
        var all = cur.querySelectorAll('img');
        var mediaCount = 0;
        for (var i = 0; i < all.length; i++) {
          var u = all[i].currentSrc || all[i].src || '';
          if (u.indexOf('https://pbs.twimg.com/media/') === 0) mediaCount++;
        }
        if (mediaCount >= 2 && mediaCount <= 4) return cur;
        if (mediaCount > 4) return null;
      }
      cur = cur.parentElement;
    }
    return null;
  }

  function handleXClick(img, e) {
    var src = img.currentSrc || img.src || '';
    if (src.indexOf('https://pbs.twimg.com/media/') !== 0) return false;
    if (img.naturalWidth > 0 && img.naturalWidth < 180 && img.naturalHeight < 180) return false;
    if (!window.__sleipnirPort) return false;

    var mediaContainer = findXMediaContainer(img);
    var tweetId = extractTweetId(mediaContainer, img);
    var rawImgs = mediaContainer ? Array.prototype.slice.call(mediaContainer.querySelectorAll('img')) : [img];
    var pages = [];
    var seen = {};
    var startIndex = 0;
    var matchedClicked = false;
    for (var i = 0; i < rawImgs.length && pages.length < 4; i++) {
      var imEl = rawImgs[i];
      var u = imEl.currentSrc || imEl.src || '';
      if (u.indexOf('https://pbs.twimg.com/media/') !== 0) continue;
      if (imEl !== img && tweetId && imEl.closest) {
        var statusLink = imEl.closest('a[href*="/status/"]');
        if (statusLink) {
          var sm = (statusLink.getAttribute('href') || '').match(/\/status\/(\d+)/);
          if (sm && sm[1] && sm[1] !== tweetId) continue;
        }
      }
      var med = toXUrl(u, 'webp', 'medium');
      if (seen[med]) continue;
      seen[med] = true;
      if (imEl === img || u === src) {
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

    var engageArticle = findTweetContainerFromEl(img) || mediaContainer || null;
    window.__sleipnirActiveXArticle = engageArticle;
    window.__sleipnirActiveXTweetId = tweetId;
    window.__sleipnirActiveXMediaId = extractMediaId(src);

    e.preventDefault();
    e.stopPropagation();
    sendBridge({
      type: 'openViewer',
      site: 'x',
      artworkId: tweetId,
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
      site: 'pixiv',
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
