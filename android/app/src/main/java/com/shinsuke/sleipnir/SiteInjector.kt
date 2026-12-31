package com.shinsuke.sleipnir

import android.net.Uri
import android.webkit.WebMessage
import android.webkit.WebMessagePort
import android.webkit.WebView

/**
 * Lightweight capture-phase image tap hook & engage bridge injector for Pixiv and X (Twitter).
 * Uses `WebView.createWebMessageChannel()` + `postWebMessage()` scoped strictly to the main frame
 * and exact HTTPS origin (zero `addJavascriptInterface` exposure to third-party sites/iframes).
 * Supports both legacy X (`data-testid`) and new X mobile web (`data-engagement-action` / `role="group"`).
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
     * Injects JS hooks and establishes a main-frame `WebMessagePort` scoped to the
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

    private const val BRIDGE_CORE_JS = """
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
      if (!e || e.source !== null) return;
      if (e.data === 'sleipnir-viewer-init' && e.ports && e.ports[0]) {
        bindPort(e.ports[0]);
      }
    });
  }

  var host = (location.hostname || '').toLowerCase();
  var isPixiv = host === 'pixiv.net' || host.endsWith('.pixiv.net');
  var isX = host === 'x.com' || host.endsWith('.x.com') || host === 'twitter.com' || host.endsWith('.twitter.com');

  function isTargetImgUrl(u) {
    if (!u || typeof u !== 'string') return false;
    return u.indexOf('https://i.pximg.net/') === 0 || u.indexOf('https://pbs.twimg.com/media/') === 0;
  }
"""

    private const val X_SITE_JS = """
  function extractMediaId(url) {
    if (!url || typeof url !== 'string') return '';
    var m = url.match(/pbs\.twimg\.com\/media\/([A-Za-z0-9_-]+)/);
    return (m && m[1]) ? m[1] : '';
  }

  function isDisabledEl(el) {
    return !el || el.disabled || el.getAttribute('aria-disabled') === 'true';
  }

  function isLoginWallLink(el) {
    if (!el || el.tagName !== 'A') return false;
    var href = el.getAttribute('href') || '';
    return href.indexOf('launch_app_store=') >= 0 || href.indexOf('/i/flow/login') >= 0 || href.indexOf('/login') === 0;
  }

  function findXMediaContainer(img) {
    if (!img || !img.closest) return null;
    var direct = img.closest('article[data-testid="tweet"]')
      || img.closest('article')
      || img.closest('[data-testid="cellInnerDiv"]');
    if (direct) return direct;
    var cur = img.parentElement;
    for (var depth = 0; depth < 12 && cur; depth++) {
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

  function findXPostContainer(tweetId, mediaId) {
    var safeId = /^\d+$/.test(tweetId || '') ? tweetId : '';
    var safeMediaId = /^[A-Za-z0-9_-]+$/.test(mediaId || '') ? mediaId : '';

    var cachedImg = window.__sleipnirActiveXImg;
    if (cachedImg && document.contains(cachedImg)) {
      var fromImg = findXMediaContainer(cachedImg);
      if (fromImg) return fromImg;
    }

    var cached = window.__sleipnirActiveXArticle;
    if (cached && document.contains(cached)) {
      if (!safeId || cached.querySelector('a[href*="/status/' + safeId + '"]') || location.pathname.indexOf('/status/' + safeId) >= 0) {
        return cached;
      }
    }

    if (safeId) {
      var links = document.querySelectorAll('a[href*="/status/' + safeId + '"]');
      for (var i = 0; i < links.length; i++) {
        var art = links[i].closest('article[data-testid="tweet"]') || links[i].closest('article') || links[i].closest('[data-testid="cellInnerDiv"]');
        if (art) return art;
      }
    }

    if (safeMediaId) {
      var imgs = document.querySelectorAll('img');
      for (var j = 0; j < imgs.length; j++) {
        var u = imgs[j].currentSrc || imgs[j].src || '';
        if (u.indexOf('/media/' + safeMediaId) >= 0) {
          var imArt = findXMediaContainer(imgs[j]);
          if (imArt) return imArt;
        }
      }
    }

    if (safeId && location.pathname.indexOf('/status/' + safeId) >= 0) {
      var mainArt = document.querySelector('main article[data-testid="tweet"]') || document.querySelector('main article') || document.querySelector('article');
      if (mainArt) return mainArt;
    }
    return null;
  }

  function findLikeControls(root) {
    var res = { like: null, unlike: null, loginPrompt: false };
    if (!root || !root.querySelector) return res;

    res.unlike = root.querySelector('[data-testid="unlike"]');
    res.like = root.querySelector('[data-testid="like"]');
    if (res.like || res.unlike) return res;

    // New X mobile web: data-engagement-action="like" / "unlike"
    var actionWrap = root.querySelector('[data-engagement-action="unlike"]');
    if (actionWrap) {
      var uEl = actionWrap.querySelector('button,[role="button"],a') || actionWrap;
      if (isLoginWallLink(uEl)) { res.loginPrompt = true; return res; }
      res.unlike = uEl;
      return res;
    }
    var likeWrap = root.querySelector('[data-engagement-action="like"]');
    if (likeWrap) {
      var lEl = likeWrap.querySelector('button,[role="button"],a') || likeWrap;
      if (isLoginWallLink(lEl)) { res.loginPrompt = true; return res; }
      var lAria = (lEl.getAttribute('aria-label') || '');
      if (/取り消|unlike|liked|いいね済み/i.test(lAria)) {
        res.unlike = lEl;
      } else {
        res.like = lEl;
      }
      return res;
    }

    // Fallback: scan buttons inside role="group" (then entire post) by aria-label
    var scope = root.querySelector('[role="group"]') || root;
    var candidates = scope.querySelectorAll('button,[role="button"],a[aria-label]');
    for (var i = 0; i < candidates.length; i++) {
      var el = candidates[i];
      var aria = (el.getAttribute('aria-label') || '').trim();
      if (!aria) continue;
      if (/(いいねを取り消|いいね済み|\bunlike\b|\bliked\b)/i.test(aria)) {
        if (isLoginWallLink(el)) { res.loginPrompt = true; return res; }
        res.unlike = el;
        break;
      }
      if (/(いいね|\blike\b|\blikes\b)/i.test(aria) && !/(取り消|unlike)/i.test(aria)) {
        if (isLoginWallLink(el)) { res.loginPrompt = true; return res; }
        res.like = el;
        break;
      }
    }
    return res;
  }

  function findRepostControls(root) {
    var res = { repost: null, unrepost: null, loginPrompt: false };
    if (!root || !root.querySelector) return res;

    res.unrepost = root.querySelector('[data-testid="unretweet"]');
    res.repost = root.querySelector('[data-testid="retweet"]');
    if (res.repost || res.unrepost) return res;

    // New X mobile web: data-engagement-action="retweet" / "repost"
    var unWrap = root.querySelector('[data-engagement-action="unretweet"],[data-engagement-action="unrepost"]');
    if (unWrap) {
      var uEl = unWrap.querySelector('button,[role="button"],a') || unWrap;
      if (isLoginWallLink(uEl)) { res.loginPrompt = true; return res; }
      res.unrepost = uEl;
      return res;
    }
    var rtWrap = root.querySelector('[data-engagement-action="retweet"],[data-engagement-action="repost"]');
    if (rtWrap) {
      var rEl = rtWrap.querySelector('button,[role="button"],a') || rtWrap;
      if (isLoginWallLink(rEl)) { res.loginPrompt = true; return res; }
      var rAria = (rEl.getAttribute('aria-label') || '');
      if (/取り消|undo\s+(repost|retweet)|reposted|retweeted/i.test(rAria)) {
        res.unrepost = rEl;
      } else {
        res.repost = rEl;
      }
      return res;
    }

    var scope = root.querySelector('[role="group"]') || root;
    var candidates = scope.querySelectorAll('button,[role="button"],a[aria-label]');
    for (var i = 0; i < candidates.length; i++) {
      var el = candidates[i];
      var aria = (el.getAttribute('aria-label') || '').trim();
      if (!aria) continue;
      if (/(リポストを取り消|リツイートを取り消|undo\s+(repost|retweet)|\breposted\b)/i.test(aria)) {
        if (isLoginWallLink(el)) { res.loginPrompt = true; return res; }
        res.unrepost = el;
        break;
      }
      if (/(リポスト|リツイート|\brepost\b|\breposts\b|\bretweet\b|\bretweets\b)/i.test(aria) && !/(取り消|undo)/i.test(aria)) {
        if (isLoginWallLink(el)) { res.loginPrompt = true; return res; }
        res.repost = el;
        break;
      }
    }
    return res;
  }

  function findRepostConfirmButton() {
    var legacy = document.querySelector('[data-testid="retweetConfirm"]');
    if (legacy) return legacy;
    var items = document.querySelectorAll('[role="menu"] [role="menuitem"], [data-testid="Dropdown"] [role="menuitem"], [role="menu"] button, [role="dialog"] button');
    for (var i = 0; i < items.length; i++) {
      var el = items[i];
      var txt = (el.innerText || el.textContent || '').trim();
      if (!txt || txt.length > 24) continue;
      if (/(引用|quote|取り消|undo|cancel|キャンセル)/i.test(txt)) continue;
      if (/^(リポスト|リツイート|repost|retweet)$/i.test(txt)) {
        return el;
      }
    }
    return null;
  }

  function safeClick(el) {
    if (!el) return false;
    var target = (el.closest && el.closest('button,[role="button"],[role="menuitem"]')) || el;
    target.click();
    return true;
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
    var art = findXPostContainer(targetId, targetMediaId);
    if (!art) {
      finishX('保存しました（対象ポストが見つかりません）');
      return;
    }

    var likeCtrl = findLikeControls(art);
    var rtCtrl = findRepostControls(art);
    if (likeCtrl.loginPrompt || rtCtrl.loginPrompt) {
      finishX('保存しました（Xにログインしてください）');
      return;
    }
    if (!likeCtrl.like && !likeCtrl.unlike && !rtCtrl.repost && !rtCtrl.unrepost) {
      finishX('保存しました（Xにログインしていないか操作ボタンがありません）');
      return;
    }

    var liked = false;
    var alreadyLiked = false;
    if (likeCtrl.unlike) {
      alreadyLiked = true;
    } else if (likeCtrl.like && !isDisabledEl(likeCtrl.like)) {
      safeClick(likeCtrl.like);
      liked = true;
    }

    if (rtCtrl.unrepost) {
      finishX(liked ? '保存 + ♥しました（🔁済み）' : (alreadyLiked ? '保存しました（♥・🔁済み）' : '保存しました（🔁済み）'));
      return;
    }

    if (!rtCtrl.repost || isDisabledEl(rtCtrl.repost)) {
      finishX(liked ? '保存 + ♥しました（リポスト不可）' : (alreadyLiked ? '保存しました（♥済み・リポスト不可）' : '保存しました'));
      return;
    }

    setTimeout(function() {
      var freshArt = findXPostContainer(targetId, targetMediaId);
      if (!freshArt) {
        finishX(liked ? '保存 + ♥しました（🔁対象見失い）' : '保存しました（🔁対象見失い）');
        return;
      }
      var freshRt = findRepostControls(freshArt);
      if (freshRt.unrepost) {
        finishX(liked ? '保存 + ♥しました（🔁済み）' : (alreadyLiked ? '保存しました（♥・🔁済み）' : '保存しました（🔁済み）'));
        return;
      }
      if (!freshRt.repost || !document.contains(freshRt.repost) || isDisabledEl(freshRt.repost)) {
        finishX(liked ? '保存 + ♥しました（リポスト不可）' : (alreadyLiked ? '保存しました（♥済み・リポスト不可）' : '保存しました'));
        return;
      }
      try {
        safeClick(freshRt.repost);
      } catch (e) {
        finishX(liked ? '保存 + ♥しました' : '保存しました');
        return;
      }
      var tries = 0;
      var poll = setInterval(function() {
        tries++;
        var confirmBtn = findRepostConfirmButton();
        if (confirmBtn) {
          clearInterval(poll);
          try { safeClick(confirmBtn); } catch (e) {}
          finishX(liked ? '保存 + ♥・🔁しました' : (alreadyLiked ? '保存 + 🔁しました（♥済み）' : '保存 + 🔁しました'));
        } else if (tries >= 15) {
          clearInterval(poll);
          finishX(liked ? '保存 + ♥しました（🔁確認タイムアウト）' : '保存しました（🔁確認タイムアウト）');
        }
      }, 60);
    }, 180);
  };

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

    window.__sleipnirActiveXImg = img;
    window.__sleipnirActiveXArticle = mediaContainer || null;
    window.__sleipnirActiveXTweetId = tweetId;
    window.__sleipnirActiveXMediaId = extractMediaId(src);

    e.preventDefault();
    e.stopPropagation();
    if (e.stopImmediatePropagation) e.stopImmediatePropagation();
    sendBridge({
      type: 'openViewer',
      site: 'x',
      artworkId: tweetId,
      pages: pages,
      index: startIndex
    });

    try {
      var allImgs = document.querySelectorAll('article img');
      var prefetch = [];
      for (var j = 0; j < allImgs.length && prefetch.length < 8; j++) {
        var puRaw = allImgs[j].currentSrc || allImgs[j].src || '';
        if (puRaw.indexOf('https://pbs.twimg.com/media/') !== 0) continue;
        var pu = toXUrl(puRaw, 'webp', 'medium');
        if (isTargetImgUrl(pu) && !seen[pu]) {
          seen[pu] = true;
          prefetch.push(pu);
        }
      }
      if (prefetch.length > 0) sendBridge({ type: 'prefetchUrls', urls: prefetch });
    } catch (err) {}
    return true;
  }

  var supportsCssTranslate = !!(window.CSS && CSS.supports && CSS.supports('translate', '0px 10px'));
  var xChromeHidden = false;
  var xChromeLastToggleMs = 0;
  var xBarCache = { top: [], bottom: [], fab: [], scannedAt: 0 };
  var xScrollMap = new WeakMap();
  var xScrollRaf = false;
  var xPendingTarget = null;
  var xLastPath = location.pathname;

  function isExcludedChromeEl(el) {
    if (!el || !el.getAttribute) return true;
    var role = (el.getAttribute('role') || '').toLowerCase();
    if (role === 'dialog' || role === 'menu' || role === 'alert' || role === 'alertdialog') return true;
    if (el.closest && el.closest('[role="dialog"],[role="menu"],[role="alertdialog"]')) return true;
    if (el.querySelector && el.querySelector('input,textarea,[contenteditable="true"]')) return true;
    return false;
  }

  function hasAncestorIn(el, list) {
    var cur = el.parentElement;
    while (cur) {
      for (var i = 0; i < list.length; i++) {
        if (list[i] === cur) return true;
      }
      cur = cur.parentElement;
    }
    return false;
  }

  function scanXFixedBars(force) {
    var now = Date.now();
    if (!force && now - xBarCache.scannedAt < 2000 && (xBarCache.top.length > 0 || xBarCache.bottom.length > 0)) {
      var alive = true;
      for (var c = 0; c < xBarCache.top.length; c++) {
        if (!document.contains(xBarCache.top[c])) { alive = false; break; }
      }
      if (alive) {
        for (var c2 = 0; c2 < xBarCache.bottom.length; c2++) {
          if (!document.contains(xBarCache.bottom[c2])) { alive = false; break; }
        }
      }
      if (alive) return xBarCache;
    }

    var vw = window.innerWidth || document.documentElement.clientWidth || 360;
    var vh = window.innerHeight || document.documentElement.clientHeight || 720;
    var topCandidates = [];
    var bottomCandidates = [];
    var fabCandidates = [];

    var nodes = document.querySelectorAll('header, nav, [role="tablist"], a, button, [role="button"], div');
    for (var i = 0; i < nodes.length; i++) {
      var el = nodes[i];
      if (!el || !el.getBoundingClientRect) continue;
      if (el.tagName === 'DIV' && el.children.length === 0) continue;
      var st = window.getComputedStyle(el);
      if (!st) continue;
      if (st.display === 'none' || st.visibility === 'hidden' || parseFloat(st.opacity) === 0) continue;
      var pos = st.position;
      if (pos !== 'fixed' && pos !== 'sticky') continue;
      if (isExcludedChromeEl(el)) continue;

      var rect = el.getBoundingClientRect();
      if (rect.width <= 0 || rect.height <= 0) continue;

      // Top fixed/sticky header bar
      if (rect.top <= 6 && rect.height >= 36 && rect.height <= 200 && rect.width >= vw * 0.65) {
        topCandidates.push(el);
        continue;
      }

      // Bottom fixed/sticky navigation bar (including pill-style floating bar)
      if (vh - rect.bottom <= 40 && rect.height >= 40 && rect.height <= 130 && rect.width >= vw * 0.40) {
        bottomCandidates.push(el);
        continue;
      }

      // Bottom-right floating action button (compose '+' button)
      if (
        pos === 'fixed' &&
        vh - rect.bottom <= 150 &&
        vw - rect.right <= 40 &&
        rect.width >= 40 && rect.width <= 84 &&
        rect.height >= 40 && rect.height <= 84 &&
        (el.tagName === 'A' || el.tagName === 'BUTTON' || el.getAttribute('role') === 'button' || el.querySelector('a,button,[role="button"]'))
      ) {
        fabCandidates.push(el);
      }
    }

    var topBars = [];
    for (var t = 0; t < topCandidates.length; t++) {
      if (!hasAncestorIn(topCandidates[t], topCandidates)) topBars.push(topCandidates[t]);
    }
    var bottomBars = [];
    for (var b = 0; b < bottomCandidates.length; b++) {
      if (!hasAncestorIn(bottomCandidates[b], bottomCandidates)) bottomBars.push(bottomCandidates[b]);
    }
    var fabButtons = [];
    for (var f = 0; f < fabCandidates.length; f++) {
      var fel = fabCandidates[f];
      if (!hasAncestorIn(fel, fabCandidates) && !hasAncestorIn(fel, bottomBars)) {
        fabButtons.push(fel);
      }
    }

    xBarCache = { top: topBars, bottom: bottomBars, fab: fabButtons, scannedAt: now };
    return xBarCache;
  }

  function setBarShift(el, offsetValue, hidePointer) {
    if (!el || !el.style) return;
    if (supportsCssTranslate) {
      el.style.transition = 'translate 180ms ease-out';
      el.style.translate = offsetValue || '';
    } else {
      if (el.dataset && el.dataset.sleipnirOrigTransform === undefined) {
        el.dataset.sleipnirOrigTransform = el.style.transform || '';
      }
      el.style.transition = 'transform 180ms ease-out';
      if (offsetValue) {
        el.style.transform = (el.dataset && el.dataset.sleipnirOrigTransform ? el.dataset.sleipnirOrigTransform + ' ' : '') + 'translateY(' + offsetValue.split(' ')[1] + ')';
      } else {
        el.style.transform = (el.dataset && el.dataset.sleipnirOrigTransform) || '';
      }
    }
    if (hidePointer) {
      el.style.pointerEvents = 'none';
    } else if (el.style.pointerEvents === 'none') {
      el.style.pointerEvents = '';
    }
  }

  function applyXChromeHidden(hidden, forceNotify) {
    var next = !!hidden;
    var changed = next !== xChromeHidden;
    xChromeHidden = next;
    if (changed) xChromeLastToggleMs = Date.now();

    var bars = scanXFixedBars(false);
    for (var i = 0; i < bars.top.length; i++) {
      setBarShift(bars.top[i], next ? '0px calc(-100% - 12px)' : '', next);
    }
    for (var j = 0; j < bars.bottom.length; j++) {
      setBarShift(bars.bottom[j], next ? '0px calc(100% + 28px)' : '', next);
    }
    for (var k = 0; k < bars.fab.length; k++) {
      setBarShift(bars.fab[k], next ? '0px 56px' : '', false);
    }

    if (changed || forceNotify) {
      sendBridge({ type: 'chromeVisibility', visible: !next });
    }
  }

  window.__sleipnirSetXChromeHidden = function(hidden) {
    applyXChromeHidden(hidden, false);
  };

  function getScrollInfo(target) {
    if (!target || target === document || target === window || target === document.documentElement || target === document.body) {
      var se = document.scrollingElement || document.documentElement;
      return {
        key: document.documentElement,
        scrollTop: window.scrollY || (se ? se.scrollTop : 0) || 0,
        scrollHeight: se ? se.scrollHeight : 0,
        clientHeight: window.innerHeight || (se ? se.clientHeight : 0) || 0
      };
    }
    if (!target.getBoundingClientRect) return null;
    var vh = window.innerHeight || 720;
    if (target.clientHeight < vh * 0.5) return null;
    if (target.scrollHeight <= target.clientHeight + 40) return null;
    return {
      key: target,
      scrollTop: target.scrollTop || 0,
      scrollHeight: target.scrollHeight || 0,
      clientHeight: target.clientHeight || 0
    };
  }

  function processXScroll() {
    xScrollRaf = false;
    var info = getScrollInfo(xPendingTarget);
    xPendingTarget = null;
    if (!info) return;

    if (location.pathname !== xLastPath) {
      xLastPath = location.pathname;
      xBarCache.scannedAt = 0;
      xScrollMap.set(info.key, { lastY: info.scrollTop, accum: 0 });
      applyXChromeHidden(false, true);
      return;
    }

    var state = xScrollMap.get(info.key);
    if (!state) {
      xScrollMap.set(info.key, { lastY: info.scrollTop, accum: 0 });
      return;
    }

    var dy = info.scrollTop - state.lastY;
    state.lastY = info.scrollTop;
    if (info.scrollTop <= 40) {
      state.accum = 0;
      if (xChromeHidden) applyXChromeHidden(false, false);
      return;
    }
    if (Math.abs(dy) < 2) return;

    // Ignore rubber-band bounce at the very bottom
    if (info.scrollTop + info.clientHeight >= info.scrollHeight - 4 && dy < 0 && xChromeHidden) {
      return;
    }

    if ((state.accum > 0 && dy < 0) || (state.accum < 0 && dy > 0)) {
      state.accum = 0;
    }
    state.accum += dy;

    var now = Date.now();
    if (now - xChromeLastToggleMs < 220) return;

    if (!xChromeHidden && state.accum >= 32) {
      state.accum = 0;
      applyXChromeHidden(true, false);
    } else if (xChromeHidden && state.accum <= -24) {
      state.accum = 0;
      applyXChromeHidden(false, false);
    }
  }

  function bindXScrollChrome() {
    if (!isX || window.__sleipnirXScrollBound) return;
    window.__sleipnirXScrollBound = true;
    window.addEventListener('scroll', function(e) {
      xPendingTarget = e && e.target ? e.target : document;
      if (!xScrollRaf) {
        xScrollRaf = true;
        requestAnimationFrame(processXScroll);
      }
    }, { passive: true, capture: true });
    window.addEventListener('focusin', function(e) {
      var t = e && e.target;
      if (t && (t.tagName === 'INPUT' || t.tagName === 'TEXTAREA' || t.isContentEditable)) {
        applyXChromeHidden(false, false);
      }
    }, true);
    window.addEventListener('popstate', function() {
      xBarCache.scannedAt = 0;
      applyXChromeHidden(false, true);
    });
    window.addEventListener('resize', function() {
      xBarCache.scannedAt = 0;
    }, { passive: true });
  }
"""

    private const val PIXIV_SITE_JS = """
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

  function handlePixivClick(img, e) {
    var src = img.currentSrc || img.src || '';
    if (src.indexOf('https://i.pximg.net/') !== 0) return false;
    if (src.indexOf('user-profile') >= 0) return false;
    if (img.naturalWidth > 0 && img.naturalWidth < 180 && img.naturalHeight < 180) return false;
    if (img.closest('canvas')) return false;
    var match = location.pathname.match(/\/artworks\/(\d+)/);
    if (!match || !window.__sleipnirPort) return false;

    var illustId = match[1];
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
    if (e.stopImmediatePropagation) e.stopImmediatePropagation();

    var reqSeq = ++window.__sleipnirPixivReqSeq;

    sendBridge({
      type: 'openViewer',
      site: 'pixiv',
      pages: [{ previewUrl: src, highResUrl: src, origUrl: src }],
      index: 0,
      artworkId: illustId
    });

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
"""

    private const val CLICK_DISPATCH_JS = """
  // Remove legacy injected style if present (content-visibility conflicts with X VirtualScroller & Pixiv layout)
  try {
    var existingStyle = document.getElementById('sleipnir-lite-css');
    if (existingStyle && existingStyle.parentNode) {
      existingStyle.parentNode.removeChild(existingStyle);
    }
  } catch (e) {}

  if (isX) {
    bindXScrollChrome();
  }

  if (window.__sleipnirInjected) return;
  window.__sleipnirInjected = true;
  window.__sleipnirPixivReqSeq = 0;

  document.addEventListener('click', function(e) {
    if (!e || !e.target) return;
    if (e.target.closest('video,canvas')) return;
    var img = e.target.tagName === 'IMG'
      ? e.target
      : (e.target.querySelector && e.target.closest('a') ? e.target.closest('a').querySelector('img') : null);
    if (!img) return;
    if (isX) {
      handleXClick(img, e);
    } else if (isPixiv) {
      handlePixivClick(img, e);
    }
  }, true);
"""

    private val INJECT_SCRIPT = "(function() {\n" +
        BRIDGE_CORE_JS +
        X_SITE_JS +
        PIXIV_SITE_JS +
        CLICK_DISPATCH_JS +
        "})();"
}
