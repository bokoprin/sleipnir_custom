package com.shinsuke.sleipnir

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.URLUtil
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

object UrlSecurity {
    fun isSafeWebUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val trimmed = url.trim()
        val lower = trimmed.lowercase()
        return lower == "about:blank" || lower.startsWith("http://") || lower.startsWith("https://")
    }

    fun isHttpOrHttps(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val lower = url.trim().lowercase()
        return lower.startsWith("http://") || lower.startsWith("https://")
    }
}

interface WebViewHostCallbacks {
    fun onPageProgress(tabId: Long, progress: Int)
    fun onPageStarted(tabId: Long, url: String)
    fun onPageFinished(tabId: Long, url: String, title: String)
    fun onTitleReceived(tabId: Long, title: String)
    fun onOpenNewTabRequested(url: String, background: Boolean, incognito: Boolean)
    fun onShowCustomView(view: View, callback: WebChromeClient.CustomViewCallback)
    fun onHideCustomView()
    fun onShowFileChooser(
        filePathCallback: ValueCallback<Array<Uri>>,
        fileChooserParams: WebChromeClient.FileChooserParams,
    ): Boolean
    fun isHoldAndGoEnabled(): Boolean
    fun getCurrentTab(tabId: Long): TabItem?
}

class TabWebViewPool(
    private val context: Context,
    private val container: FrameLayout,
    private val callbacks: WebViewHostCallbacks,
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
    private val mainHandler = Handler(Looper.getMainLooper())

    private var maxSize = 4
    private var currentTabId: Long = -1L
    private var warmWebView: WebView? = null
    private var prewarmScheduled = false

    companion object {
        private val EMPTY_BYTES = ByteArray(0)
        private val CHROME_VERSION_REGEX = Regex("Chrome/([0-9.]+)")
        private val FILE_SANITIZE_REGEX = Regex("[\\\\/:*?\"<>|]")
        private var cachedDefaultUa: String? = null
        private var cachedDesktopUa: String? = null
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
            val iter = pool.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                if (entry.key == currentTabId) continue
                val wv = entry.value
                RustBridge.dispatchLiteAsync(
                    "update_tab_scroll",
                    mapOf("tab_id" to entry.key, "scroll_y" to wv.scrollY),
                )
                pendingScrollRestores.remove(entry.key)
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

    fun getThumbnail(tabId: Long): Bitmap? = if (incognitoTabIds.contains(tabId)) null else thumbnails[tabId]

    fun captureThumbnail(tabId: Long) {
        if (incognitoTabIds.contains(tabId)) return
        val wv = pool[tabId] ?: return
        if (wv.width <= 0 || wv.height <= 0) return
        try {
            val targetW = 160
            val targetH = 88
            val bmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.RGB_565)
            val canvas = Canvas(bmp)
            val scaleX = targetW.toFloat() / wv.width.toFloat()
            val scaleY = targetH.toFloat() / wv.height.toFloat()
            val scale = maxOf(scaleX, scaleY)
            canvas.scale(scale, scale)
            canvas.translate(-wv.scrollX.toFloat(), -wv.scrollY.toFloat())
            wv.draw(canvas)
            thumbnails[tabId] = bmp
        } catch (_: Exception) {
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
                wv.loadUrl(tab.url)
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
        wv.loadUrl(tab.url)
    }

    fun loadUrlInCurrent(url: String) {
        if (!UrlSecurity.isSafeWebUrl(url)) return
        val wv = getCurrentWebView() ?: return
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
        val thumbRemove = thumbnails.keys.filter { !validTabIds.contains(it) }
        for (id in thumbRemove) {
            thumbnails.remove(id)
        }
    }

    fun evictTab(tabId: Long) {
        pendingScrollRestores.remove(tabId)
        activeScrollRestoreTarget.remove(tabId)
        pendingReloadTabs.remove(tabId)
        navGenerations.remove(tabId)
        thumbnails.remove(tabId)
        incognitoTabIds.remove(tabId)
        val wv = pool.remove(tabId) ?: return
        destroyWebView(wv)
    }

    fun evictAll() {
        pendingScrollRestores.clear()
        activeScrollRestoreTarget.clear()
        pendingReloadTabs.clear()
        navGenerations.clear()
        thumbnails.clear()
        incognitoTabIds.clear()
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
    }

    fun onPauseAll() {
        getCurrentWebView()?.onPause()
    }

    fun onResumeActive() {
        getCurrentWebView()?.onResume()
    }

    fun saveScrollPositions() {
        for ((tid, wv) in pool) {
            RustBridge.dispatchLiteAsync(
                "update_tab_scroll",
                mapOf("tab_id" to tid, "scroll_y" to wv.scrollY),
            )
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
            RustBridge.dispatchLiteAsync(
                "update_tab_scroll",
                mapOf("tab_id" to entry.key, "scroll_y" to wv.scrollY),
            )
            pendingScrollRestores.remove(entry.key)
            iter.remove()
            destroyWebView(wv)
        }
    }

    private fun destroyCrashedWebView(wv: WebView) {
        (wv.parent as? ViewGroup)?.removeView(wv)
        wv.setOnLongClickListener(null)
        wv.setDownloadListener(null)
        wv.webChromeClient = null
        wv.webViewClient = WebViewClient()
        wv.removeAllViews()
        wv.destroy()
    }

    private fun destroyWebView(wv: WebView) {
        (wv.parent as? ViewGroup)?.removeView(wv)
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
            enqueueDownload(url, userAgent, contentDisposition, mimetype, tab.isIncognito)
        }

        // Sleipnir Hold And Go + Context Menu (handles both SRC_ANCHOR and SRC_IMAGE_ANCHOR)
        wv.setOnLongClickListener {
            val result = wv.hitTestResult
            val type = result.type
            val extra = result.extra
            if (type == WebView.HitTestResult.SRC_ANCHOR_TYPE) {
                if (!extra.isNullOrBlank() && UrlSecurity.isHttpOrHttps(extra)) {
                    handleAnchorLongPress(extra, tab.isIncognito)
                    return@setOnLongClickListener true
                }
            } else if (type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE) {
                val msg = mainHandler.obtainMessage()
                msg.target = anchorHrefHandler(tab.isIncognito, extra)
                wv.requestFocusNodeHref(msg)
                return@setOnLongClickListener true
            } else if (type == WebView.HitTestResult.IMAGE_TYPE && !extra.isNullOrBlank() && UrlSecurity.isHttpOrHttps(extra)) {
                showImageContextDialog(extra, tab.isIncognito)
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
                    val referer = request.requestHeaders?.get("Referer")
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
                return null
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
                currentHost = extractHostSafe(u)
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

            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?,
            ): Boolean {
                if (view != null) {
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
                            callbacks.onOpenNewTabRequested(
                                target,
                                background = false,
                                incognito = tab.isIncognito,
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

    private fun handleAnchorLongPress(url: String, incognito: Boolean) {
        if (callbacks.isHoldAndGoEnabled()) {
            vibrateShort()
            callbacks.onOpenNewTabRequested(url, background = true, incognito = incognito)
            Toast.makeText(context, "バックグラウンドタブで開きました", Toast.LENGTH_SHORT).show()
        } else {
            showLinkContextDialog(url, incognito)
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
            val intent = if (scheme == "intent") {
                val parsed = Intent.parseUri(s, Intent.URI_INTENT_SCHEME)
                val fallback = parsed.getStringExtra("browser_fallback_url")
                parsed.component = null
                parsed.selector = null
                parsed.addCategory(Intent.CATEGORY_BROWSABLE)
                parsed.flags = Intent.FLAG_ACTIVITY_NEW_TASK
                if (parsed.action == null) parsed.action = Intent.ACTION_VIEW
                if (parsed.resolveActivity(context.packageManager) != null) {
                    context.startActivity(parsed)
                    return true
                }
                if (UrlSecurity.isHttpOrHttps(fallback) && fallback != null) {
                    sourceView?.loadUrl(fallback)
                }
                return true
            } else {
                Intent(Intent.ACTION_VIEW, uri).apply {
                    addCategory(Intent.CATEGORY_BROWSABLE)
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                }
            }
            if (intent.resolveActivity(context.packageManager) != null) {
                context.startActivity(intent)
            }
            true
        } catch (_: Exception) {
            true
        }
    }

    private fun enqueueDownload(
        url: String,
        userAgent: String?,
        contentDisposition: String?,
        mimetype: String?,
        incognito: Boolean,
    ) {
        try {
            val uri = Uri.parse(url)
            val filename = URLUtil.guessFileName(url, contentDisposition, mimetype)
                .replace(FILE_SANITIZE_REGEX, "_")
            val req = DownloadManager.Request(uri).apply {
                setTitle(filename)
                setDescription("ダウンロード中...")
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, filename)
                if (!userAgent.isNullOrBlank()) {
                    addRequestHeader("User-Agent", userAgent)
                }
                if (!incognito) {
                    val cookie = CookieManager.getInstance().getCookie(url)
                    if (!cookie.isNullOrBlank()) {
                        addRequestHeader("Cookie", cookie)
                    }
                }
            }
            val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            dm.enqueue(req)
            Toast.makeText(context, "ダウンロード開始: $filename", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(context, "ダウンロード失敗: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showLinkContextDialog(url: String, incognito: Boolean) {
        val items = arrayOf(
            "バックグラウンドで開く",
            "新しいタブで開く",
            "URLをコピー",
        )
        AlertDialog.Builder(context)
            .setTitle(url.take(64))
            .setItems(items) { _, which ->
                when (which) {
                    0 -> callbacks.onOpenNewTabRequested(url, background = true, incognito = incognito)
                    1 -> callbacks.onOpenNewTabRequested(url, background = false, incognito = incognito)
                    2 -> copyToClipboard(url)
                }
            }
            .show()
    }

    private fun showImageContextDialog(url: String, incognito: Boolean) {
        val items = arrayOf("画像を新しいタブで開く", "画像をダウンロード", "画像URLをコピー")
        AlertDialog.Builder(context)
            .setTitle("画像")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> callbacks.onOpenNewTabRequested(url, background = false, incognito = incognito)
                    1 -> enqueueDownload(url, null, null, "image/*", incognito)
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

    private fun anchorHrefHandler(incognito: Boolean, fallbackExtra: String?): Handler {
        pendingAnchorIncognito = incognito
        pendingAnchorExtra = fallbackExtra
        return sharedAnchorHandler
    }

    private var pendingAnchorIncognito: Boolean = false
    private var pendingAnchorExtra: String? = null
    private val sharedAnchorHandler = Handler(Looper.getMainLooper()) { m ->
        val href = m.data.getString("url")
        val targetUrl = if (!href.isNullOrBlank() && UrlSecurity.isHttpOrHttps(href)) href else pendingAnchorExtra
        if (!targetUrl.isNullOrBlank() && UrlSecurity.isHttpOrHttps(targetUrl)) {
            handleAnchorLongPress(targetUrl, pendingAnchorIncognito)
        }
        true
    }

    private fun extractHostSafe(url: String): String {
        return try {
            Uri.parse(url).host?.lowercase() ?: ""
        } catch (_: Exception) {
            ""
        }
    }
}
