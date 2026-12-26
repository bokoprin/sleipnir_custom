package com.shinsuke.sleipnir

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Message
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import java.io.ByteArrayInputStream

interface WebViewHostCallbacks {
    fun onPageProgress(tabId: Long, progress: Int)
    fun onPageStarted(tabId: Long, url: String)
    fun onPageFinished(tabId: Long, url: String, title: String)
    fun onUrlUpdated(tabId: Long, url: String, title: String?)
    fun onTitleReceived(tabId: Long, title: String)
    fun onOpenNewTabRequested(
        url: String,
        background: Boolean,
        incognito: Boolean,
        referer: String? = null,
    )
    fun onShowCustomView(view: View, callback: WebChromeClient.CustomViewCallback)
    fun onHideCustomView()
    fun onShowFileChooser(
        filePathCallback: ValueCallback<Array<Uri>>,
        fileChooserParams: WebChromeClient.FileChooserParams,
    ): Boolean
    fun isHoldAndGoEnabled(): Boolean
    fun getCurrentTab(tabId: Long): TabItem?
    fun onRequestStoragePermission(onResult: (Boolean) -> Unit)
}

class TabWebViewPool(
    private val context: Context,
    private val container: FrameLayout,
    private val callbacks: WebViewHostCallbacks,
    private val viewerBridgeCallbacks: ViewerBridgeCallbacks,
) {
    private val pool = LinkedHashMap<Long, WebView>(8, 0.75f, true)
    private val thumbnails = object : LinkedHashMap<Long, Bitmap>(24, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Bitmap>?): Boolean = size > 24
    }
    private val tempWebViews = HashSet<WebView>()
    private val pendingScrollRestores = HashMap<Long, Int>()
    private val activeScrollRestoreTarget = HashMap<Long, Pair<Int, Int>>()
    private val pendingReloadTabs = HashSet<Long>()
    private val navGenerations = HashMap<Long, Int>()
    private val incognitoTabIds = HashSet<Long>()
    private val crashedTabs = HashSet<Long>()
    private val tabReferers = HashMap<Long, RefererBinding>()
    private val mainHandler = Handler(Looper.getMainLooper())

    private data class RefererBinding(
        val boundHost: String,
        val referer: String,
    )

    private data class AnchorRequest(
        val tabId: Long,
        val incognito: Boolean,
        val fallbackImageUrl: String?,
        val pageUrl: String?,
        val userAgent: String?,
    )

    private var maxSize = 4
    private var currentTabId: Long = -1L
    private var warmWebView: WebView? = null
    private var prewarmScheduled = false

    companion object {
        private val EMPTY_BYTES = ByteArray(0)
        private val CHROME_VERSION_REGEX = Regex("Chrome/([0-9.]+)")
        private var cachedDefaultUa: String? = null
        private var cachedDesktopUa: String? = null
    }

    fun setTabReferer(tabId: Long, referer: String?, targetUrl: String? = null, incognito: Boolean = false) {
        val targetHost = if (!targetUrl.isNullOrBlank()) extractHostSafe(targetUrl) else ""
        val sanitized = if (!targetUrl.isNullOrBlank()) {
            UrlSecurity.sanitizeReferer(referer, targetUrl, incognito)
        } else {
            UrlSecurity.sanitizeHeaderValue(referer)?.takeIf { UrlSecurity.isHttpOrHttps(it) }
        }
        if (!sanitized.isNullOrBlank() && targetHost.isNotEmpty()) {
            tabReferers[tabId] = RefererBinding(boundHost = targetHost, referer = sanitized)
        } else {
            tabReferers.remove(tabId)
        }
    }

    private fun isActivityAlive(): Boolean {
        val act = context as? Activity ?: return true
        return !act.isFinishing && !act.isDestroyed
    }

    fun schedulePrewarm() {
        if (warmWebView != null || prewarmScheduled) return
        prewarmScheduled = true
        Looper.myQueue().addIdleHandler {
            prewarmScheduled = false
            if (warmWebView == null) {
                try {
                    val wv = WebView(context)
                    wv.settings.javaScriptEnabled = true
                    wv.settings.allowFileAccess = false
                    wv.settings.allowContentAccess = false
                    wv.settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                    warmWebView = wv
                } catch (_: Throwable) {
                }
            }
            false
        }
    }

    private fun obtainBaseWebView(): WebView {
        val warm = warmWebView
        if (warm != null) {
            warmWebView = null
            schedulePrewarm()
            return warm
        }
        return WebView(context)
    }

    fun discardWarmWebView() {
        val warm = warmWebView ?: return
        warmWebView = null
        destroyWebView(warm)
    }

    fun trimMemory(level: Int) {
        discardWarmWebView()
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN
        ) {
            thumbnails.clear()
            lastThumbCaptureMs.clear()
            val iter = pool.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                if (entry.key == currentTabId) continue
                val wv = entry.value
                RustBridge.updateTabScrollAsync(entry.key, wv.scrollY)
                pendingScrollRestores.remove(entry.key)
                closeViewerPort(entry.key)
                iter.remove()
                destroyWebView(wv)
            }
        } else if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE) {
            val targetSize = thumbnails.size / 2
            val iter = thumbnails.entries.iterator()
            while (thumbnails.size > targetSize && iter.hasNext()) {
                iter.next()
                iter.remove()
            }
        }
    }

    private val thumbThread = HandlerThread("sleipnir-thumb").apply { start() }
    private val thumbHandler = Handler(thumbThread.looper)
    private val lastThumbCaptureMs = HashMap<Long, Long>()
    private val locBuf = IntArray(2)

    fun getThumbnail(tabId: Long): Bitmap? = if (incognitoTabIds.contains(tabId)) null else thumbnails[tabId]

    /**
     * Captures a downscaled tab thumbnail asynchronously via hardware PixelCopy (API 26+)
     * off the UI thread with 300ms per-tab debounce, eliminating synchronous `WebView.draw(canvas)` jank.
     */
    fun captureThumbnail(tabId: Long) {
        if (incognitoTabIds.contains(tabId)) return
        val now = SystemClock.uptimeMillis()
        val prevMs = lastThumbCaptureMs[tabId] ?: 0L
        if (now - prevMs < 300L) return
        val wv = pool[tabId] ?: return
        if (!wv.isAttachedToWindow || wv.visibility != View.VISIBLE || wv.width <= 0 || wv.height <= 0) return
        val window = (context as? Activity)?.window ?: return
        val decor = window.decorView
        if (decor.width <= 0 || decor.height <= 0) return
        lastThumbCaptureMs[tabId] = now
        try {
            wv.getLocationInWindow(locBuf)
            val left = locBuf[0].coerceIn(0, decor.width)
            val top = locBuf[1].coerceIn(0, decor.height)
            val right = (locBuf[0] + wv.width).coerceIn(0, decor.width)
            val bottom = (locBuf[1] + wv.height).coerceIn(0, decor.height)
            val srcRect = Rect(left, top, right, bottom)
            if (srcRect.isEmpty) return
            val targetW = 160
            val targetH = 88
            val bmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.RGB_565)
            PixelCopy.request(
                window,
                srcRect,
                bmp,
                { copyResult ->
                    if (copyResult == PixelCopy.SUCCESS) {
                        mainHandler.post {
                            if (!incognitoTabIds.contains(tabId) && pool.containsKey(tabId)) {
                                thumbnails[tabId] = bmp
                            } else {
                                bmp.recycle()
                            }
                        }
                    } else {
                        bmp.recycle()
                    }
                },
                thumbHandler,
            )
        } catch (_: Throwable) {
        }
    }

    fun canCurrentScrollHorizontally(direction: Int): Boolean {
        val wv = getCurrentWebView() ?: return false
        return wv.canScrollHorizontally(direction)
    }

    fun setMaxPoolSize(size: Int) {
        maxSize = size.coerceIn(2, 8)
        trimPool()
    }

    fun getCurrentWebView(): WebView? = pool[currentTabId]

    fun getWebView(tabId: Long): WebView? = pool[tabId]

    fun showTab(tab: TabItem) {
        val prevId = currentTabId
        if (prevId != -1L && prevId != tab.id) {
            captureThumbnail(prevId)
            pool[prevId]?.onPause()
        }
        currentTabId = tab.id
        val wv = getOrCreateWebView(tab)

        for (i in container.childCount - 1 downTo 0) {
            val child = container.getChildAt(i)
            if (child !== wv) {
                child.visibility = View.GONE
            }
        }
        if (wv.parent == null) {
            container.addView(
                wv,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
        }
        wv.visibility = View.VISIBLE
        wv.onResume()

        val loadedUrl = wv.url
        if (loadedUrl.isNullOrEmpty() || (loadedUrl == "about:blank" && tab.url != "about:blank")) {
            pendingReloadTabs.remove(tab.id)
            if (UrlSecurity.isSafeWebUrl(tab.url)) {
                applyDesktopMode(wv, tab.desktopMode, reload = false)
                if (tab.scrollY > 0) {
                    pendingScrollRestores[tab.id] = tab.scrollY
                }
                loadWithOptionalReferer(wv, tab.id, tab.url)
            }
        } else if (pendingReloadTabs.remove(tab.id)) {
            wv.reload()
        }
    }

    /** Preloads a Hold And Go background tab within the pool budget. */
    fun preloadBackgroundTab(tab: TabItem) {
        if (!UrlSecurity.isSafeWebUrl(tab.url) || tab.url == "about:blank") return
        if (pool.containsKey(tab.id)) return
        if (pool.size >= maxSize) {
            // Avoid evicting active tabs just for a background preload when already full
            return
        }
        val wv = getOrCreateWebView(tab)
        wv.visibility = View.GONE
        if (wv.parent == null) {
            container.addView(
                wv,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
        }
        applyDesktopMode(wv, tab.desktopMode, reload = false)
        loadWithOptionalReferer(wv, tab.id, tab.url)
    }

    private fun loadWithOptionalReferer(wv: WebView, tabId: Long, url: String) {
        val binding = tabReferers[tabId]
        val targetHost = extractHostSafe(url)
        val incognito = incognitoTabIds.contains(tabId)
        val safeRef = if (binding != null && targetHost.isNotEmpty() && binding.boundHost == targetHost) {
            UrlSecurity.sanitizeReferer(binding.referer, url, incognito)
        } else {
            tabReferers.remove(tabId)
            null
        }
        if (safeRef != null) {
            wv.loadUrl(url, mapOf("Referer" to safeRef))
        } else {
            wv.loadUrl(url)
        }
    }

    fun loadUrlInCurrent(url: String) {
        if (!UrlSecurity.isSafeWebUrl(url)) return
        val wv = getCurrentWebView() ?: return
        if (currentTabId != -1L) {
            val newHost = extractHostSafe(url)
            val bound = tabReferers[currentTabId]
            if (bound != null && bound.boundHost != newHost) {
                tabReferers.remove(currentTabId)
            }
        }
        wv.loadUrl(url)
    }

    fun reloadTabs(tabIds: Set<Long>) {
        for (tid in tabIds) {
            val wv = pool[tid]
            if (wv != null) {
                wv.reload()
            } else {
                pendingReloadTabs.add(tid)
            }
        }
    }

    fun applyDesktopMode(tab: TabItem, reload: Boolean = true) {
        val wv = pool[tab.id] ?: return
        applyDesktopMode(wv, tab.desktopMode, reload)
    }

    private fun applyDesktopMode(wv: WebView, desktop: Boolean, reload: Boolean) {
        val settings = wv.settings
        val defaultUa = cachedDefaultUa ?: WebSettings.getDefaultUserAgent(context).also {
            cachedDefaultUa = it
        }
        if (desktop) {
            val desktopUa = cachedDesktopUa ?: run {
                val chromeVer = CHROME_VERSION_REGEX.find(defaultUa)?.groupValues?.getOrNull(1) ?: "131.0.0.0"
                "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$chromeVer Safari/537.36"
                    .also { cachedDesktopUa = it }
            }
            settings.userAgentString = desktopUa
        } else {
            settings.userAgentString = defaultUa
        }
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = true
        if (reload) {
            wv.reload()
        }
    }

    fun syncWithTabs(validTabIds: Set<Long>) {
        val toRemove = pool.keys.filter { !validTabIds.contains(it) }
        for (id in toRemove) {
            evictTab(id)
        }
        thumbnails.keys.retainAll(validTabIds)
        tabReferers.keys.retainAll(validTabIds)
        incognitoTabIds.retainAll(validTabIds)
        navGenerations.keys.retainAll(validTabIds)
        pendingReloadTabs.retainAll(validTabIds)
        pendingScrollRestores.keys.retainAll(validTabIds)
        activeScrollRestoreTarget.keys.retainAll(validTabIds)
        crashedTabs.retainAll(validTabIds)
    }

    fun evictTab(tabId: Long) {
        pendingScrollRestores.remove(tabId)
        activeScrollRestoreTarget.remove(tabId)
        pendingReloadTabs.remove(tabId)
        navGenerations.remove(tabId)
        thumbnails.remove(tabId)
        lastThumbCaptureMs.remove(tabId)
        incognitoTabIds.remove(tabId)
        tabReferers.remove(tabId)
        closeViewerPort(tabId)
        val wv = pool.remove(tabId) ?: return
        destroyWebView(wv)
    }

    fun evictAll() {
        mainHandler.removeCallbacksAndMessages(null)
        sharedAnchorHandler.removeCallbacksAndMessages(null)
        pendingScrollRestores.clear()
        activeScrollRestoreTarget.clear()
        pendingReloadTabs.clear()
        navGenerations.clear()
        thumbnails.clear()
        lastThumbCaptureMs.clear()
        incognitoTabIds.clear()
        tabReferers.clear()
        closeAllViewerPorts()
        discardWarmWebView()
        val all = pool.values.toList()
        pool.clear()
        for (wv in all) {
            destroyWebView(wv)
        }
        val temps = tempWebViews.toList()
        tempWebViews.clear()
        for (tv in temps) {
            destroyWebView(tv)
        }
        thumbThread.quitSafely()
    }

    fun onPauseAll() {
        getCurrentWebView()?.onPause()
    }

    fun onResumeActive() {
        getCurrentWebView()?.onResume()
    }

    fun saveScrollPositions() {
        for ((tid, wv) in pool) {
            RustBridge.updateTabScrollAsync(tid, wv.scrollY)
        }
    }

    private fun getOrCreateWebView(tab: TabItem): WebView {
        if (tab.isIncognito) {
            incognitoTabIds.add(tab.id)
        }
        pool[tab.id]?.let { return it }
        val wv = createWebView(tab)
        pool[tab.id] = wv
        trimPool()
        return wv
    }

    private fun trimPool() {
        val iter = pool.entries.iterator()
        while (pool.size > maxSize && iter.hasNext()) {
            val entry = iter.next()
            if (entry.key == currentTabId) continue
            val wv = entry.value
            RustBridge.updateTabScrollAsync(entry.key, wv.scrollY)
            pendingScrollRestores.remove(entry.key)
            closeViewerPort(entry.key)
            iter.remove()
            destroyWebView(wv)
        }
    }

    private val viewerPorts = HashMap<Long, android.webkit.WebMessagePort>()

    private fun closeViewerPort(tabId: Long) {
        val port = viewerPorts.remove(tabId) ?: return
        try {
            port.close()
        } catch (_: Throwable) {
        }
    }

    private fun closeAllViewerPorts() {
        val ports = viewerPorts.values.toList()
        viewerPorts.clear()
        for (p in ports) {
            try {
                p.close()
            } catch (_: Throwable) {
            }
        }
    }

    fun sendViewerCommand(tabId: Long, payloadJson: String): Boolean {
        val port = viewerPorts[tabId] ?: return false
        return try {
            port.postMessage(android.webkit.WebMessage(payloadJson))
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun downloadImageUrl(url: String, referer: String?, incognito: Boolean) {
        val ua = getCurrentWebView()?.settings?.userAgentString
        WebDownloadHelper.enqueueDownload(
            context = context,
            url = url,
            userAgent = ua,
            contentDisposition = null,
            mimetype = "image/*",
            incognito = incognito,
            referer = referer,
            onRequestStoragePermission = callbacks::onRequestStoragePermission,
        )
    }

    fun clearBrowserCache() {
        thumbnails.clear()
        lastThumbCaptureMs.clear()
        val anyWv = pool.values.firstOrNull()
        if (anyWv != null) {
            anyWv.clearCache(true)
        } else {
            try {
                val temp = WebView(context)
                temp.clearCache(true)
                temp.destroy()
            } catch (_: Throwable) {
            }
        }
        try {
            CookieManager.getInstance().flush()
        } catch (_: Throwable) {
        }
    }

    private fun destroyCrashedWebView(wv: WebView) {
        (wv.parent as? ViewGroup)?.removeView(wv)
        val tid = pool.entries.firstOrNull { it.value === wv }?.key
        if (tid != null) closeViewerPort(tid)
        wv.setOnLongClickListener(null)
        wv.setDownloadListener(null)
        wv.webChromeClient = null
        wv.webViewClient = WebViewClient()
        wv.removeAllViews()
        wv.destroy()
    }

    private fun destroyWebView(wv: WebView) {
        (wv.parent as? ViewGroup)?.removeView(wv)
        val tid = pool.entries.firstOrNull { it.value === wv }?.key
        if (tid != null) closeViewerPort(tid)
        wv.setOnLongClickListener(null)
        wv.setDownloadListener(null)
        wv.webChromeClient = null
        wv.webViewClient = WebViewClient()
        wv.stopLoading()
        wv.clearHistory()
        wv.removeAllViews()
        wv.destroy()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(tab: TabItem): WebView {
        val wv = obtainBaseWebView()
        val s = wv.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = !tab.isIncognito
        @Suppress("DEPRECATION")
        s.databaseEnabled = !tab.isIncognito
        s.allowFileAccess = false
        s.allowContentAccess = false
        s.setSupportZoom(true)
        s.builtInZoomControls = true
        s.displayZoomControls = false
        s.useWideViewPort = true
        s.loadWithOverviewMode = true
        s.setSupportMultipleWindows(true)
        s.javaScriptCanOpenWindowsAutomatically = false
        s.mediaPlaybackRequiresUserGesture = true
        s.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        @Suppress("DEPRECATION")
        s.saveFormData = !tab.isIncognito
        if (tab.isIncognito) {
            s.cacheMode = WebSettings.LOAD_NO_CACHE
            CookieManager.getInstance().setAcceptThirdPartyCookies(wv, false)
        } else {
            s.cacheMode = WebSettings.LOAD_DEFAULT
            CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)
        }

        wv.setDownloadListener { url, userAgent, contentDisposition, mimetype, _ ->
            if (!UrlSecurity.isHttpOrHttps(url)) return@setDownloadListener
            val ref = resolveReferer(tab.id, wv.url, url, tab.isIncognito)
            val ua = userAgent?.takeIf { it.isNotBlank() } ?: wv.settings.userAgentString
            WebDownloadHelper.enqueueDownload(
                context = context,
                url = url,
                userAgent = ua,
                contentDisposition = contentDisposition,
                mimetype = mimetype,
                incognito = tab.isIncognito,
                referer = ref,
                onRequestStoragePermission = callbacks::onRequestStoragePermission,
            )
        }

        // Sleipnir Hold And Go + Context Menu (handles both SRC_ANCHOR and SRC_IMAGE_ANCHOR)
        wv.setOnLongClickListener {
            val result = wv.hitTestResult
            val type = result.type
            val extra = result.extra
            val pageUrl = wv.url
            val ua = wv.settings.userAgentString
            if (type == WebView.HitTestResult.SRC_ANCHOR_TYPE) {
                if (!extra.isNullOrBlank() && UrlSecurity.isHttpOrHttps(extra)) {
                    handleAnchorLongPress(extra, tab.isIncognito, null, pageUrl, ua, tab.id)
                    return@setOnLongClickListener true
                }
            } else if (type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE) {
                val req = AnchorRequest(
                    tabId = tab.id,
                    incognito = tab.isIncognito,
                    fallbackImageUrl = extra?.takeIf { UrlSecurity.isHttpOrHttps(it) },
                    pageUrl = pageUrl,
                    userAgent = ua,
                )
                val msg = sharedAnchorHandler.obtainMessage(MSG_ANCHOR_HREF, req)
                wv.requestFocusNodeHref(msg)
                return@setOnLongClickListener true
            } else if (type == WebView.HitTestResult.IMAGE_TYPE && !extra.isNullOrBlank() && UrlSecurity.isHttpOrHttps(extra)) {
                val ref = resolveReferer(tab.id, pageUrl, extra, tab.isIncognito)
                showImageContextDialog(extra, tab.isIncognito, ref, ua)
                return@setOnLongClickListener true
            }
            false
        }

        wv.webViewClient = object : WebViewClient() {
            @Volatile
            private var currentHost: String = extractHostSafe(tab.url)

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?,
            ): WebResourceResponse? {
                val reqUrl = request?.url?.toString() ?: return null
                if (!UrlSecurity.isHttpOrHttps(reqUrl)) {
                    return null
                }
                if (request.isForMainFrame) {
                    currentHost = extractHostSafe(reqUrl)
                    return null
                }
                var pageHost = currentHost
                if (pageHost.isEmpty()) {
                    val referer = request.requestHeaders?.entries
                        ?.firstOrNull { it.key.equals("Referer", ignoreCase = true) }
                        ?.value
                    if (!referer.isNullOrEmpty()) {
                        pageHost = extractHostSafe(referer)
                    }
                }
                if (RustBridge.shouldBlockUrlFast(reqUrl, pageHost)) {
                    return WebResourceResponse(
                        "text/plain",
                        "utf-8",
                        ByteArrayInputStream(EMPTY_BYTES),
                    )
                }
                return ImageProxyClient.interceptImageRequest(request, tab.isIncognito)
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?,
            ): Boolean {
                val req = request ?: return false
                val uri = req.url ?: return false
                val scheme = uri.scheme?.lowercase() ?: return true
                if (scheme == "http" || scheme == "https" || scheme == "about") {
                    return false
                }
                // External app scheme only for main-frame user gestures
                if (!req.isForMainFrame || !req.hasGesture()) {
                    return true
                }
                return handleExternalUri(view, uri)
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                val u = url ?: return
                closeViewerPort(tab.id)
                val newHost = extractHostSafe(u)
                currentHost = newHost
                val bound = tabReferers[tab.id]
                if (bound != null && bound.boundHost != newHost) {
                    tabReferers.remove(tab.id)
                }
                val nextGen = (navGenerations[tab.id] ?: 0) + 1
                navGenerations[tab.id] = nextGen
                pendingScrollRestores.remove(tab.id)?.let { sy ->
                    activeScrollRestoreTarget[tab.id] = sy to nextGen
                }
                callbacks.onPageStarted(tab.id, u)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                val u = url ?: return
                crashedTabs.remove(tab.id)
                val t = view?.title?.takeIf { it.isNotBlank() } ?: u
                callbacks.onPageFinished(tab.id, u, t)
                closeViewerPort(tab.id)
                if (!tab.isIncognito && view != null) {
                    attachViewerChannel(view, tab, u)
                }
                val restore = activeScrollRestoreTarget.remove(tab.id)
                val curGen = navGenerations[tab.id] ?: 0
                if (restore != null && restore.first > 0 && view != null && restore.second == curGen) {
                    val targetY = restore.first
                    view.post {
                        if (pool[tab.id] === view && (navGenerations[tab.id] ?: 0) == curGen) {
                            view.scrollTo(0, targetY)
                        }
                    }
                }
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                val u = url ?: return
                currentHost = extractHostSafe(u)
                callbacks.onUrlUpdated(tab.id, u, view?.title)
                if (!tab.isIncognito && view != null && SiteInjector.shouldInject(u) && viewerPorts[tab.id] == null) {
                    attachViewerChannel(view, tab, u)
                }
            }

            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?,
            ): Boolean {
                if (view != null) {
                    closeViewerPort(tab.id)
                    pool.remove(tab.id)
                    destroyCrashedWebView(view)
                }
                val alreadyCrashed = !crashedTabs.add(tab.id)
                if (alreadyCrashed) {
                    Toast.makeText(context, "WebViewプロセスが繰り返し終了しました", Toast.LENGTH_SHORT).show()
                    return true
                }
                Toast.makeText(context, "WebViewプロセスを再起動しました", Toast.LENGTH_SHORT).show()
                callbacks.getCurrentTab(tab.id)?.let { current ->
                    if (currentTabId == tab.id) {
                        showTab(current)
                    }
                }
                return true
            }
        }

        wv.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                callbacks.onPageProgress(tab.id, newProgress)
            }

            override fun onReceivedTitle(view: WebView?, title: String?) {
                if (!title.isNullOrBlank()) {
                    callbacks.onTitleReceived(tab.id, title)
                }
            }

            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?,
            ): Boolean {
                if (!isUserGesture || tempWebViews.size >= 3) return false
                val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                val temp = WebView(context)
                temp.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = false
                    allowFileAccess = false
                    allowContentAccess = false
                    javaScriptCanOpenWindowsAutomatically = false
                    mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                }
                tempWebViews.add(temp)

                val cleanupRunnable = Runnable {
                    if (tempWebViews.remove(temp)) {
                        destroyWebView(temp)
                    }
                }
                mainHandler.postDelayed(cleanupRunnable, 8000)

                temp.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        v: WebView?,
                        request: WebResourceRequest?,
                    ): Boolean {
                        mainHandler.removeCallbacks(cleanupRunnable)
                        val target = request?.url?.toString()
                        if (UrlSecurity.isHttpOrHttps(target) && target != null) {
                            val ref = resolveReferer(tab.id, view?.url, target, tab.isIncognito)
                            callbacks.onOpenNewTabRequested(
                                target,
                                background = false,
                                incognito = tab.isIncognito,
                                referer = ref,
                            )
                        }
                        if (tempWebViews.remove(temp)) {
                            destroyWebView(temp)
                        }
                        return true
                    }
                }
                transport.webView = temp
                resultMsg.sendToTarget()
                return true
            }

            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                if (view != null && callback != null) {
                    callbacks.onShowCustomView(view, callback)
                }
            }

            override fun onHideCustomView() {
                callbacks.onHideCustomView()
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?,
            ): Boolean {
                if (filePathCallback == null || fileChooserParams == null) return false
                return callbacks.onShowFileChooser(filePathCallback, fileChooserParams)
            }
        }

        return wv
    }

    private fun handleAnchorLongPress(
        url: String,
        incognito: Boolean,
        imageUrl: String?,
        pageUrl: String?,
        userAgent: String?,
        tabId: Long,
    ) {
        if (!isActivityAlive()) return
        val linkRef = resolveReferer(tabId, pageUrl, url, incognito)
        val imgRef = imageUrl?.let { resolveReferer(tabId, pageUrl, it, incognito) }
        // For image-wrapped links (SRC_IMAGE_ANCHOR_TYPE, common on pixiv), always offer the menu
        // so users can download the image even when Hold And Go is enabled.
        if (callbacks.isHoldAndGoEnabled() && imageUrl.isNullOrBlank()) {
            vibrateShort()
            callbacks.onOpenNewTabRequested(url, background = true, incognito = incognito, referer = linkRef)
            Toast.makeText(context, "バックグラウンドタブで開きました", Toast.LENGTH_SHORT).show()
        } else {
            showLinkContextDialog(url, incognito, imageUrl, linkRef, imgRef, userAgent)
        }
    }

    private fun handleExternalUri(sourceView: WebView?, uri: Uri): Boolean {
        val allowedSchemes = setOf("tel", "mailto", "sms", "geo", "market", "intent")
        val scheme = uri.scheme?.lowercase() ?: return true
        if (!allowedSchemes.contains(scheme)) {
            return true
        }
        return try {
            val s = uri.toString()
            if (scheme == "intent") {
                val parsed = Intent.parseUri(s, Intent.URI_INTENT_SCHEME)
                val fallback = parsed.getStringExtra("browser_fallback_url")
                val dataScheme = parsed.data?.scheme?.lowercase()
                val blockedDataScheme = dataScheme == "file" || dataScheme == "content" || dataScheme == "javascript"
                val targetsSelf = parsed.`package` == context.packageName
                parsed.component = null
                parsed.selector = null
                parsed.addCategory(Intent.CATEGORY_BROWSABLE)
                parsed.flags = Intent.FLAG_ACTIVITY_NEW_TASK
                if (parsed.action == null) parsed.action = Intent.ACTION_VIEW
                if (!blockedDataScheme && !targetsSelf) {
                    try {
                        context.startActivity(parsed)
                        return true
                    } catch (_: ActivityNotFoundException) {
                    }
                }
                if (UrlSecurity.isHttpOrHttps(fallback) && fallback != null) {
                    sourceView?.loadUrl(fallback)
                }
                return true
            } else {
                val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                    addCategory(Intent.CATEGORY_BROWSABLE)
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                }
                try {
                    context.startActivity(intent)
                } catch (_: ActivityNotFoundException) {
                }
            }
            true
        } catch (_: Exception) {
            true
        }
    }

    private fun attachViewerChannel(view: WebView, tab: TabItem, pageUrlSnapshot: String) {
        val port = SiteInjector.injectWithChannel(
            webView = view,
            url = pageUrlSnapshot,
            isIncognito = false,
            isStillActive = { p -> viewerPorts[tab.id] === p },
        ) { msg ->
            val isActive = pool[tab.id] === getCurrentWebView() && currentTabId == tab.id
            val liveUrl = view.url?.takeIf { it.isNotBlank() } ?: pageUrlSnapshot
            ViewerMessageHandler.handleMessage(
                messageJson = msg,
                isIncognito = tab.isIncognito,
                isActiveTab = isActive,
                fallbackPageUrl = liveUrl,
                callbacks = viewerBridgeCallbacks,
            )
        }
        if (port != null) {
            viewerPorts[tab.id] = port
        }
    }

    private fun resolveReferer(
        tabId: Long,
        currentPageUrl: String?,
        targetUrl: String,
        incognito: Boolean,
    ): String? {
        val targetHost = if (targetUrl.isNotEmpty()) extractHostSafe(targetUrl) else ""
        val pageHost = if (!currentPageUrl.isNullOrBlank()) extractHostSafe(currentPageUrl) else ""
        val binding = tabReferers[tabId]
        val rawRef = if (binding != null &&
            (currentPageUrl.isNullOrBlank() ||
                currentPageUrl == targetUrl ||
                (targetHost.isNotEmpty() && targetHost == pageHost && binding.boundHost == targetHost))
        ) {
            binding.referer
        } else if (UrlSecurity.isHttpOrHttps(currentPageUrl)) {
            currentPageUrl
        } else {
            null
        }
        return UrlSecurity.sanitizeReferer(rawRef, targetUrl, incognito)
    }

    private fun showLinkContextDialog(
        url: String,
        incognito: Boolean,
        imageUrl: String?,
        linkReferer: String?,
        imageReferer: String?,
        userAgent: String?,
    ) {
        if (!isActivityAlive()) return
        val items = if (!imageUrl.isNullOrBlank()) {
            arrayOf(
                "バックグラウンドで開く",
                "新しいタブで開く",
                "URLをコピー",
                "画像を新しいタブで開く",
                "画像をダウンロード",
                "画像URLをコピー",
            )
        } else {
            arrayOf(
                "バックグラウンドで開く",
                "新しいタブで開く",
                "URLをコピー",
            )
        }
        AlertDialog.Builder(context)
            .setTitle(url.take(64))
            .setItems(items) { _, which ->
                when (which) {
                    0 -> callbacks.onOpenNewTabRequested(url, background = true, incognito = incognito, referer = linkReferer)
                    1 -> callbacks.onOpenNewTabRequested(url, background = false, incognito = incognito, referer = linkReferer)
                    2 -> copyToClipboard(url)
                    3 -> imageUrl?.let { callbacks.onOpenNewTabRequested(it, background = false, incognito = incognito, referer = imageReferer) }
                    4 -> imageUrl?.let {
                        WebDownloadHelper.enqueueDownload(
                            context = context,
                            url = it,
                            userAgent = userAgent,
                            contentDisposition = null,
                            mimetype = "image/*",
                            incognito = incognito,
                            referer = imageReferer,
                            onRequestStoragePermission = callbacks::onRequestStoragePermission,
                        )
                    }
                    5 -> imageUrl?.let { copyToClipboard(it) }
                }
            }
            .show()
    }

    private fun showImageContextDialog(
        url: String,
        incognito: Boolean,
        referer: String?,
        userAgent: String?,
    ) {
        if (!isActivityAlive()) return
        val items = arrayOf("画像を新しいタブで開く", "画像をダウンロード", "画像URLをコピー")
        AlertDialog.Builder(context)
            .setTitle("画像")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> callbacks.onOpenNewTabRequested(url, background = false, incognito = incognito, referer = referer)
                    1 -> WebDownloadHelper.enqueueDownload(
                        context = context,
                        url = url,
                        userAgent = userAgent,
                        contentDisposition = null,
                        mimetype = "image/*",
                        incognito = incognito,
                        referer = referer,
                        onRequestStoragePermission = callbacks::onRequestStoragePermission,
                    )
                    2 -> copyToClipboard(url)
                }
            }
            .show()
    }

    private fun copyToClipboard(text: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("url", text))
        Toast.makeText(context, "コピーしました", Toast.LENGTH_SHORT).show()
    }

    @Suppress("DEPRECATION")
    private fun vibrateShort() {
        try {
            val vib = context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vib.vibrate(VibrationEffect.createOneShot(25, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                vib.vibrate(25)
            }
        } catch (_: Exception) {
        }
    }

    private val MSG_ANCHOR_HREF = 101
    private val sharedAnchorHandler = Handler(Looper.getMainLooper()) { m ->
        val req = m.obj as? AnchorRequest ?: return@Handler true
        if (!isActivityAlive()) return@Handler true
        val href = m.data.getString("url")
        val hasValidHref = !href.isNullOrBlank() && UrlSecurity.isHttpOrHttps(href)
        if (!hasValidHref) {
            req.fallbackImageUrl?.let { imgUrl ->
                val imgRef = resolveReferer(req.tabId, req.pageUrl, imgUrl, req.incognito)
                showImageContextDialog(imgUrl, req.incognito, imgRef, req.userAgent)
            }
            return@Handler true
        }
        handleAnchorLongPress(
            url = href!!,
            incognito = req.incognito,
            imageUrl = req.fallbackImageUrl,
            pageUrl = req.pageUrl,
            userAgent = req.userAgent,
            tabId = req.tabId,
        )
        true
    }

    private fun extractHostSafe(url: String): String = UrlSecurity.extractHostSafe(url)
}
