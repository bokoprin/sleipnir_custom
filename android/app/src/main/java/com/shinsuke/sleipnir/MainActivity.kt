package com.shinsuke.sleipnir

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import android.webkit.CookieManager
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebStorage
import android.webkit.WebView
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity(), WebViewHostCallbacks, TabBarCallbacks, ViewerBridgeCallbacks {

    private lateinit var outerLayout: FrameLayout
    private lateinit var rootLayout: LinearLayout
    private lateinit var urlBar: LinearLayout
    private lateinit var bookmarkBtn: TextView
    private lateinit var urlDisplayBox: LinearLayout
    private lateinit var titleText: TextView
    private lateinit var subUrlText: TextView
    private lateinit var urlEditRow: LinearLayout
    private lateinit var searchEngineBadge: TextView
    private lateinit var urlInput: EditText
    private lateinit var searchIconBtn: TextView
    private lateinit var reloadBtn: TextView
    private lateinit var menuBtn: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var findBar: LinearLayout
    private lateinit var findInput: EditText
    private lateinit var findCountText: TextView
    private lateinit var webContainer: FrameLayout
    private lateinit var gestureOverlay: GestureOverlayView
    private lateinit var tabBar: TabBarView
    private lateinit var fullscreenContainer: FrameLayout
    private lateinit var fullscreenControlsBar: LinearLayout
    private lateinit var fullscreenGridBtn: SleipnirGridIconView
    private lateinit var fullscreenExitBtn: SleipnirFullscreenIconView
    private lateinit var nativeImageViewer: NativeImageViewerOverlay
    private var quickMenuSheet: QuickMenuSheet? = null
    private var activeBookmarksDialog: android.app.Dialog? = null
    private val uiHandler = Handler(Looper.getMainLooper())
    private val hideFullscreenControlsRunnable = Runnable {
        if (browserFullscreenMode && quickMenuSheet == null) {
            fullscreenControlsBar.visibility = View.GONE
        }
    }

    private lateinit var webViewPool: TabWebViewPool
    private lateinit var snapshot: BrowserSnapshot

    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var fileUploadCallback: ValueCallback<Array<Uri>>? = null
    private var pendingImportReplace: Boolean = false
    private var lastTabBarBottom: Boolean = true
    private var lastAppliedDarkMode: Boolean? = null
    private var lastRenderedActiveTabId: Long? = null
    private var isEditingUrl: Boolean = false
    private var isPageLoading: Boolean = false
    private var browserFullscreenMode: Boolean = false
    private var backInvokedCallback: OnBackInvokedCallback? = null
    private var pendingStorageCallback: ((Boolean) -> Unit)? = null
    private var cachedLeftInset: Int = 0
    private var cachedTopInset: Int = 0
    private var cachedRightInset: Int = 0
    private var cachedBottomInset: Int = 0
    private var cachedNavLeftInset: Int = 0
    private var cachedNavRightInset: Int = 0
    private var cachedNavBottomInset: Int = 0

    companion object {
        private const val REQ_FILE_CHOOSER = 1001
        private const val REQ_EXPORT_BACKUP = 1002
        private const val REQ_IMPORT_BACKUP = 1003
        private const val REQ_WRITE_STORAGE = 1004
        private const val REQ_IMPORT_BOOKMARKS_HTML = 1005
        private const val PREFS_UI = "sleipnir_ui_prefs"
        private const val KEY_FS_BAR_TX_DP = "fs_bar_tx_dp"
        private const val KEY_FS_BAR_TY_DP = "fs_bar_ty_dp"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val initOut = RustBridge.init(filesDir.absolutePath)
        snapshot = initOut.snapshot
        RustBridge.initImgCache(cacheDir.absolutePath)
        ImageProxyClient.installServiceWorkerHook()

        buildUi()
        webViewPool = TabWebViewPool(this, webContainer, this, this)
        applySnapshot(reloadActiveTab = true)
        webViewPool.schedulePrewarm()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val cb = OnBackInvokedCallback {
                if (!handleBackNavigation()) {
                    finish()
                }
            }
            backInvokedCallback = cb
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                cb,
            )
        }

        handleIncomingIntent(intent)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) {
            setIntent(intent)
            handleIncomingIntent(intent)
        }
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_VIEW) {
            val dataUrl = intent.dataString ?: return
            if (!UrlSecurity.isHttpOrHttps(dataUrl)) {
                Toast.makeText(this, "安全でないURLスキームは開けません", Toast.LENGTH_SHORT).show()
                return
            }
            val fromShortcut = intent.getBooleanExtra(HomeShortcutHelper.EXTRA_FROM_HOME_SHORTCUT, false)
            if (fromShortcut) {
                val existing = snapshot.tabs.firstOrNull { !it.isIncognito && it.url == dataUrl }
                if (existing != null) {
                    onSelectTab(existing.id)
                    return
                }
            }
            val out = RustBridge.dispatch(
                "open_tab",
                mapOf("url" to dataUrl, "background" to false, "incognito" to false),
            )
            snapshot = out.snapshot
            applySnapshot(reloadActiveTab = true)
        }
    }

    private fun buildUi() {
        val d = resources.displayMetrics.density

        rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        // URL Bar (Sleipnir 2-line style: ☆ | Title + 🔒URL | 🔍 | ↻ | ⋮)
        urlBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((6 * d).toInt(), (4 * d).toInt(), (4 * d).toInt(), (4 * d).toInt())
        }

        bookmarkBtn = TextView(this).apply {
            text = "☆"
            textSize = 20f
            setPadding((8 * d).toInt(), (4 * d).toInt(), (8 * d).toInt(), (4 * d).toInt())
            setOnClickListener { quickToggleBookmark() }
        }
        urlBar.addView(bookmarkBtn)

        urlDisplayBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((4 * d).toInt(), (2 * d).toInt(), (4 * d).toInt(), (2 * d).toInt())
            setOnClickListener { enterUrlEditMode() }
        }
        titleText = TextView(this).apply {
            textSize = 14f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setSingleLine(true)
        }
        subUrlText = TextView(this).apply {
            textSize = 11.5f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setSingleLine(true)
        }
        urlDisplayBox.addView(titleText)
        urlDisplayBox.addView(subUrlText)
        urlBar.addView(urlDisplayBox, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        urlEditRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }

        searchEngineBadge = TextView(this).apply {
            text = "G"
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding((8 * d).toInt(), (6 * d).toInt(), (8 * d).toInt(), (6 * d).toInt())
            setOnClickListener { showSearchEnginePicker() }
        }
        urlEditRow.addView(searchEngineBadge)

        urlInput = EditText(this).apply {
            hint = "URL または検索語を入力"
            textSize = 14f
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_GO
            setPadding((8 * d).toInt(), (6 * d).toInt(), (8 * d).toInt(), (6 * d).toInt())
            setSelectAllOnFocus(true)
            setOnFocusChangeListener { _, hasFocus ->
                if (!hasFocus && isEditingUrl) {
                    exitUrlEditMode()
                }
            }
            setOnEditorActionListener { _, actionId, event ->
                if (actionId == EditorInfo.IME_ACTION_GO ||
                    (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
                ) {
                    navigateFromInput(text.toString())
                    true
                } else {
                    false
                }
            }
        }
        urlEditRow.addView(urlInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        urlBar.addView(urlEditRow, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        searchIconBtn = TextView(this).apply {
            text = "🔍"
            textSize = 16f
            setPadding((8 * d).toInt(), (4 * d).toInt(), (8 * d).toInt(), (4 * d).toInt())
            setOnClickListener {
                if (isEditingUrl) {
                    navigateFromInput(urlInput.text.toString())
                } else {
                    enterUrlEditMode()
                }
            }
            setOnLongClickListener {
                openFindBar()
                true
            }
        }
        urlBar.addView(searchIconBtn)

        reloadBtn = TextView(this).apply {
            text = "↻"
            textSize = 19f
            setPadding((8 * d).toInt(), (4 * d).toInt(), (8 * d).toInt(), (4 * d).toInt())
            setOnClickListener {
                val wv = webViewPool.getCurrentWebView()
                if (isPageLoading) wv?.stopLoading() else wv?.reload()
            }
        }
        urlBar.addView(reloadBtn)

        menuBtn = TextView(this).apply {
            text = "⋮"
            textSize = 20f
            setPadding((8 * d).toInt(), (4 * d).toInt(), (8 * d).toInt(), (4 * d).toInt())
            setOnClickListener { showMainMenu() }
        }
        urlBar.addView(menuBtn)

        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.GONE
        }

        // Find in page bar
        findBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding((8 * d).toInt(), (4 * d).toInt(), (8 * d).toInt(), (4 * d).toInt())
        }
        findInput = EditText(this).apply {
            hint = "ページ内検索"
            isSingleLine = true
            textSize = 14f
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    webViewPool.getCurrentWebView()?.findAllAsync(s?.toString() ?: "")
                }
                override fun afterTextChanged(s: Editable?) {}
            })
        }
        findCountText = TextView(this).apply {
            text = ""
            textSize = 12f
            setPadding((6 * d).toInt(), 0, (6 * d).toInt(), 0)
        }
        val findPrev = TextView(this).apply {
            text = "▲"
            textSize = 15f
            setPadding((10 * d).toInt(), (4 * d).toInt(), (10 * d).toInt(), (4 * d).toInt())
            setOnClickListener { webViewPool.getCurrentWebView()?.findNext(false) }
        }
        val findNext = TextView(this).apply {
            text = "▼"
            textSize = 15f
            setPadding((10 * d).toInt(), (4 * d).toInt(), (10 * d).toInt(), (4 * d).toInt())
            setOnClickListener { webViewPool.getCurrentWebView()?.findNext(true) }
        }
        val findClose = TextView(this).apply {
            text = "✕"
            textSize = 16f
            setPadding((10 * d).toInt(), (4 * d).toInt(), (10 * d).toInt(), (4 * d).toInt())
            setOnClickListener { closeFindBar() }
        }
        findBar.addView(findInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        findBar.addView(findCountText)
        findBar.addView(findPrev)
        findBar.addView(findNext)
        findBar.addView(findClose)

        // WebView Container + Gesture Overlay
        webContainer = FrameLayout(this)
        gestureOverlay = GestureOverlayView(
            context = this,
            canScrollHorizontally = { dir -> webViewPool.canCurrentScrollHorizontally(dir) },
            onGestureAction = { action, _ -> executeGestureAction(action) },
        )
        gestureOverlay.onAnyTouchDown = {
            if (browserFullscreenMode && quickMenuSheet == null) {
                showFullscreenControlsTemporarily()
            }
        }
        gestureOverlay.addView(
            webContainer,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )

        tabBar = TabBarView(this, this)

        lastTabBarBottom = snapshot.settings.tabBarBottom
        assembleRootChildren(lastTabBarBottom)

        outerLayout = FrameLayout(this)
        outerLayout.addView(
            rootLayout,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        fullscreenContainer = FrameLayout(this).apply {
            visibility = View.GONE
            setBackgroundColor(Color.BLACK)
        }
        outerLayout.addView(
            fullscreenContainer,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        // Official Sleipnir fullscreen floating controls (shown on touch, auto-hidden after 3.5s, draggable & saved)
        val fsTouchSlop = android.view.ViewConfiguration.get(this).scaledTouchSlop.toFloat()
        fullscreenControlsBar = object : LinearLayout(this) {
            private var downRawX = 0f
            private var downRawY = 0f
            private var startTx = 0f
            private var startTy = 0f
            private var dragging = false

            override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downRawX = ev.rawX
                        downRawY = ev.rawY
                        startTx = translationX
                        startTy = translationY
                        dragging = false
                        uiHandler.removeCallbacks(hideFullscreenControlsRunnable)
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = ev.rawX - downRawX
                        val dy = ev.rawY - downRawY
                        if (kotlin.math.hypot(dx.toDouble(), dy.toDouble()) > fsTouchSlop) {
                            dragging = true
                            parent?.requestDisallowInterceptTouchEvent(true)
                            return true
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (!dragging && browserFullscreenMode) {
                            showFullscreenControlsTemporarily()
                        }
                    }
                }
                return false
            }

            override fun onTouchEvent(ev: MotionEvent): Boolean {
                when (ev.actionMasked) {
                    MotionEvent.ACTION_MOVE -> {
                        if (dragging) {
                            translationX = startTx + (ev.rawX - downRawX)
                            translationY = startTy + (ev.rawY - downRawY)
                            clampFullscreenControlsPosition()
                            return true
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (dragging) {
                            clampFullscreenControlsPosition()
                            getSharedPreferences(PREFS_UI, MODE_PRIVATE).edit()
                                .putFloat(KEY_FS_BAR_TX_DP, translationX / d)
                                .putFloat(KEY_FS_BAR_TY_DP, translationY / d)
                                .apply()
                            dragging = false
                        }
                        if (browserFullscreenMode) {
                            showFullscreenControlsTemporarily()
                        }
                        return true
                    }
                }
                return super.onTouchEvent(ev)
            }
        }.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setBackgroundColor(Color.parseColor("#E62B2B2B"))
            elevation = 8f * d
            val btnW = (48 * d).toInt()
            val btnH = (48 * d).toInt()
            fullscreenGridBtn = SleipnirGridIconView(this@MainActivity).apply {
                contentDescription = "クイックメニュー"
                setIconColor(Color.parseColor("#B0B5BC"))
                setOnClickListener {
                    uiHandler.removeCallbacks(hideFullscreenControlsRunnable)
                    onOpenQuickMenu()
                }
            }
            fullscreenExitBtn = SleipnirFullscreenIconView(this@MainActivity).apply {
                contentDescription = "全画面表示を終了"
                exitMode = true
                setIconColor(Color.parseColor("#B0B5BC"), Color.parseColor("#2B2B2B"))
                setOnClickListener { setBrowserFullscreen(false) }
            }
            addView(fullscreenGridBtn, LinearLayout.LayoutParams(btnW, btnH))
            addView(fullscreenExitBtn, LinearLayout.LayoutParams(btnW, btnH))
        }
        outerLayout.addView(
            fullscreenControlsBar,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.START,
            ),
        )
        restoreFullscreenControlsPosition()
        nativeImageViewer = NativeImageViewerOverlay(
            context = this,
            onSaveImage = { url, ref ->
                val isIncog = snapshot.activeTab()?.isIncognito ?: false
                webViewPool.downloadImageUrl(url, ref, isIncog)
            },
            onSaveAndEngage = { url, ref, site, itemId, sourceTabId ->
                val activeTab = snapshot.activeTab()
                val isIncog = activeTab?.isIncognito ?: false
                webViewPool.downloadImageUrl(url, ref, isIncog)
                if (!isIncog && activeTab != null && activeTab.id == sourceTabId && site != ViewerSite.NONE) {
                    val siteStr = when (site) {
                        ViewerSite.X -> "x"
                        ViewerSite.PIXIV -> "pixiv"
                        ViewerSite.NONE -> ""
                    }
                    val payload = org.json.JSONObject().apply {
                        put("type", "engage")
                        put("site", siteStr)
                        put("itemId", itemId.orEmpty())
                    }.toString()
                    val sent = webViewPool.sendViewerCommand(activeTab.id, payload)
                    if (!sent) {
                        Toast.makeText(
                            this,
                            "保存しました（連動処理に接続できませんでした）",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
            },
            onClosed = {
                if (browserFullscreenMode) {
                    showFullscreenControlsTemporarily()
                }
            },
        )
        outerLayout.addView(
            nativeImageViewer,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        outerLayout.setOnApplyWindowInsetsListener { _, insets ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val sysWithIme = insets.getInsets(
                    WindowInsets.Type.systemBars() or
                        WindowInsets.Type.displayCutout() or
                        WindowInsets.Type.ime(),
                )
                val navOnly = insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
                )
                cachedLeftInset = sysWithIme.left
                cachedTopInset = sysWithIme.top
                cachedRightInset = sysWithIme.right
                cachedBottomInset = sysWithIme.bottom
                cachedNavLeftInset = navOnly.left
                cachedNavRightInset = navOnly.right
                cachedNavBottomInset = navOnly.bottom
                if (browserFullscreenMode) {
                    rootLayout.setPadding(navOnly.left, 0, navOnly.right, 0)
                } else {
                    rootLayout.setPadding(sysWithIme.left, sysWithIme.top, sysWithIme.right, sysWithIme.bottom)
                }
                val fLp = fullscreenControlsBar.layoutParams as? FrameLayout.LayoutParams
                if (fLp != null && (fLp.leftMargin != navOnly.left || fLp.bottomMargin != navOnly.bottom)) {
                    fLp.leftMargin = navOnly.left
                    fLp.bottomMargin = navOnly.bottom
                    fullscreenControlsBar.layoutParams = fLp
                }
            } else {
                @Suppress("DEPRECATION")
                run {
                    cachedLeftInset = insets.systemWindowInsetLeft
                    cachedTopInset = insets.systemWindowInsetTop
                    cachedRightInset = insets.systemWindowInsetRight
                    cachedBottomInset = insets.systemWindowInsetBottom
                    cachedNavLeftInset = cachedLeftInset
                    cachedNavRightInset = cachedRightInset
                    cachedNavBottomInset = cachedBottomInset
                    if (browserFullscreenMode) {
                        rootLayout.setPadding(cachedLeftInset, 0, cachedRightInset, 0)
                    } else {
                        rootLayout.setPadding(
                            cachedLeftInset,
                            cachedTopInset,
                            cachedRightInset,
                            cachedBottomInset,
                        )
                    }
                    val fLp = fullscreenControlsBar.layoutParams as? FrameLayout.LayoutParams
                    if (fLp != null && (fLp.leftMargin != cachedNavLeftInset || fLp.bottomMargin != cachedNavBottomInset)) {
                        fLp.leftMargin = cachedNavLeftInset
                        fLp.bottomMargin = cachedNavBottomInset
                        fullscreenControlsBar.layoutParams = fLp
                    }
                }
            }
            insets
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
        }
        setContentView(outerLayout)
        outerLayout.requestApplyInsets()
    }

    private fun assembleRootChildren(tabBarBottom: Boolean) {
        val d = resources.displayMetrics.density
        rootLayout.removeAllViews()
        rootLayout.addView(urlBar, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ))
        rootLayout.addView(progressBar, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            (2.5f * d).toInt(),
        ))
        rootLayout.addView(findBar, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ))
        if (!tabBarBottom) {
            rootLayout.addView(tabBar)
        }
        rootLayout.addView(gestureOverlay, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            0,
            1f,
        ))
        if (tabBarBottom) {
            rootLayout.addView(tabBar)
        }
    }

    private fun applySnapshot(reloadActiveTab: Boolean) {
        val st = snapshot.settings
        if (st.tabBarBottom != lastTabBarBottom) {
            lastTabBarBottom = st.tabBarBottom
            assembleRootChildren(lastTabBarBottom)
        }

        val dark = st.darkMode
        val textCol = if (dark) Color.WHITE else Color.parseColor("#15181E")
        if (lastAppliedDarkMode != dark) {
            lastAppliedDarkMode = dark
            val barBg = if (dark) Color.parseColor("#2C2C2C") else Color.parseColor("#F1F4F8")
            val navBg = if (dark) Color.parseColor("#2B2B2B") else Color.parseColor("#D5D8DD")
            val hintCol = if (dark) Color.parseColor("#9AA0A6") else Color.parseColor("#6E7785")
            val inputBg = if (dark) Color.parseColor("#383A3E") else Color.WHITE

            outerLayout.setBackgroundColor(barBg)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                    WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                window.insetsController?.setSystemBarsAppearance(if (dark) 0 else mask, mask)
            }
            @Suppress("DEPRECATION")
            run {
                window.statusBarColor = barBg
                window.navigationBarColor = navBg
            }

            urlBar.setBackgroundColor(barBg)
            findBar.setBackgroundColor(barBg)
            titleText.setTextColor(textCol)
            subUrlText.setTextColor(hintCol)
            urlInput.setBackgroundColor(inputBg)
            urlInput.setTextColor(textCol)
            urlInput.setHintTextColor(hintCol)
            findInput.setTextColor(textCol)
            findInput.setHintTextColor(hintCol)
            searchIconBtn.setTextColor(textCol)
            reloadBtn.setTextColor(textCol)
            menuBtn.setTextColor(textCol)
            searchEngineBadge.setTextColor(if (dark) Color.parseColor("#80D8FF") else Color.parseColor("#0277BD"))
        }
        searchEngineBadge.text = snapshot.activeSearchEngine()?.name?.take(2) ?: "G"

        gestureOverlay.gestureEnabled = st.gestureEnabled
        gestureOverlay.gestureToggles = st.gestureToggles

        webViewPool.setMaxPoolSize(st.maxActiveWebviews)
        webViewPool.syncWithTabs(snapshot.tabs.map { it.id }.toSet())

        val active = snapshot.activeTab()
        val activeId = active?.id
        if (lastRenderedActiveTabId != null && lastRenderedActiveTabId != activeId) {
            if (::nativeImageViewer.isInitialized && nativeImageViewer.isOpen) {
                nativeImageViewer.close()
            }
        }
        lastRenderedActiveTabId = activeId
        if (active != null) {
            if (reloadActiveTab) {
                webViewPool.showTab(active)
                val wv = webViewPool.getCurrentWebView()
                val prog = wv?.progress ?: 100
                if (prog in 1..99 && !browserFullscreenMode) {
                    isPageLoading = true
                    reloadBtn.text = "✕"
                    progressBar.visibility = View.VISIBLE
                    progressBar.progress = prog
                } else {
                    isPageLoading = prog in 1..99
                    reloadBtn.text = if (isPageLoading) "✕" else "↻"
                    progressBar.visibility = View.GONE
                }
            }
            updateAddressDisplay(active)
            if (!urlInput.hasFocus()) {
                urlInput.setText(if (active.url == "about:blank") "" else active.url)
            }
            bookmarkBtn.text = if (snapshot.isBookmarked(active.url)) "★" else "☆"
            bookmarkBtn.setTextColor(
                if (snapshot.isBookmarked(active.url)) Color.parseColor("#FFD54F") else textCol,
            )
        }
        tabBar.render(snapshot)
    }

    private fun updateAddressDisplay(tab: TabItem) {
        titleText.text = tab.title.ifBlank { tab.url }
        val formatted = formatDisplayUrl(tab.url)
        subUrlText.text = formatted
    }

    private fun formatDisplayUrl(url: String): String {
        if (url.isBlank() || url == "about:blank") return ""
        return try {
            val uri = Uri.parse(url)
            val prefix = if (uri.scheme == "https") "🔒 " else ""
            val host = uri.host ?: return url
            val portPart = if (uri.port != -1 && uri.port != 80 && uri.port != 443) ":${uri.port}" else ""
            val path = uri.encodedPath?.takeIf { it != "/" } ?: ""
            "$prefix$host$portPart$path"
        } catch (_: Exception) {
            url
        }
    }

    private fun enterUrlEditMode() {
        if (browserFullscreenMode) setBrowserFullscreen(false)
        if (findBar.visibility == View.VISIBLE) closeFindBar()
        if (!isEditingUrl) {
            isEditingUrl = true
            urlDisplayBox.visibility = View.GONE
            urlEditRow.visibility = View.VISIBLE
            snapshot.activeTab()?.let {
                urlInput.setText(if (it.url == "about:blank") "" else it.url)
            }
            urlInput.selectAll()
        }
        urlInput.requestFocus()
        urlInput.post {
            val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(urlInput, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun exitUrlEditMode() {
        isEditingUrl = false
        urlEditRow.visibility = View.GONE
        urlDisplayBox.visibility = View.VISIBLE
        hideKeyboard()
    }

    private fun dispatchAndRender(cmd: String, params: Map<String, Any?> = emptyMap(), reloadTab: Boolean = false): DispatchOutcome {
        val out = RustBridge.dispatch(cmd, params)
        snapshot = out.snapshot
        if (!out.ok && !out.error.isNullOrBlank()) {
            Toast.makeText(this, out.error, Toast.LENGTH_SHORT).show()
        }
        applySnapshot(reloadActiveTab = reloadTab)
        return out
    }

    private fun navigateFromInput(raw: String) {
        val normalized = RustBridge.normalizeInputSafe(raw)
        if (!UrlSecurity.isSafeWebUrl(normalized)) {
            Toast.makeText(this, "許可されていないURLです", Toast.LENGTH_SHORT).show()
            return
        }
        urlInput.clearFocus()
        exitUrlEditMode()
        webViewPool.loadUrlInCurrent(normalized)
    }

    private fun hideKeyboard() {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(urlInput.windowToken, 0)
    }

    private fun executeGestureAction(action: String) {
        when (action) {
            "close_tab" -> snapshot.activeTab()?.let { onCloseTab(it.id) }
            "close_all_tabs" -> {
                AlertDialog.Builder(this)
                    .setTitle("すべてのタブを閉じる")
                    .setMessage("保護タブ以外の現在のグループのタブをすべて閉じますか？")
                    .setPositiveButton("すべて閉じる") { _, _ ->
                        val gid = snapshot.activeGroupId
                        dispatchAndRender("close_all_tabs_in_group", mapOf("group_id" to gid), reloadTab = true)
                    }
                    .setNegativeButton("キャンセル", null)
                    .show()
            }
            "restore_closed_tab" -> dispatchAndRender("restore_closed_tab", reloadTab = true)
            "next_tab" -> switchRelativeTab(1, persist = false)
            "prev_tab" -> switchRelativeTab(-1, persist = false)
            "commit_tab_state" -> {
                webViewPool.saveScrollPositions()
                RustBridge.dispatchLite("save_state")
            }
            "go_back" -> {
                val wv = webViewPool.getCurrentWebView()
                if (wv != null && wv.canGoBack()) wv.goBack()
            }
            "go_forward" -> {
                val wv = webViewPool.getCurrentWebView()
                if (wv != null && wv.canGoForward()) wv.goForward()
            }
            "reload" -> webViewPool.getCurrentWebView()?.reload()
            "reload_group" -> {
                val ids = snapshot.tabsInActiveGroup().map { it.id }.toSet()
                webViewPool.reloadTabs(ids)
                Toast.makeText(this, "グループ内のタブを更新しました", Toast.LENGTH_SHORT).show()
            }
            "open_bookmarks" -> openBookmarksDialog()
            "enter_fullscreen" -> setBrowserFullscreen(true)
            "exit_fullscreen" -> setBrowserFullscreen(false)
            "scroll_top" -> webViewPool.getCurrentWebView()?.scrollTo(0, 0)
            "scroll_bottom" -> webViewPool.getCurrentWebView()?.pageDown(true)
            "new_tab" -> onNewTab()
            "show_tab_list" -> showTabListDialog()
            "toggle_desktop_mode" -> {
                snapshot.activeTab()?.let { tab ->
                    val out = dispatchAndRender("toggle_desktop_mode", mapOf("tab_id" to tab.id))
                    out.snapshot.activeTab()?.let { updated ->
                        webViewPool.applyDesktopMode(updated, reload = true)
                        Toast.makeText(
                            this,
                            if (updated.desktopMode) "PC版表示 ON" else "モバイル版表示",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
            }
            "find_in_page" -> openFindBar()
            "focus_search" -> enterUrlEditMode()
        }
    }

    private fun clampFullscreenControlsPosition() {
        val parentW = outerLayout.width
        val parentH = outerLayout.height
        val barW = fullscreenControlsBar.width
        val barH = fullscreenControlsBar.height
        if (parentW <= 0 || parentH <= 0 || barW <= 0 || barH <= 0) return
        val lp = fullscreenControlsBar.layoutParams as? FrameLayout.LayoutParams
        val leftM = lp?.leftMargin ?: cachedNavLeftInset
        val bottomM = lp?.bottomMargin ?: cachedNavBottomInset
        val maxTx = (parentW - leftM - cachedNavRightInset - barW).coerceAtLeast(0).toFloat()
        val minTy = -(parentH - cachedTopInset - bottomM - barH).coerceAtLeast(0).toFloat()
        fullscreenControlsBar.translationX = fullscreenControlsBar.translationX.coerceIn(0f, maxTx)
        fullscreenControlsBar.translationY = fullscreenControlsBar.translationY.coerceIn(minTy, 0f)
    }

    private fun restoreFullscreenControlsPosition() {
        val d = resources.displayMetrics.density
        val prefs = getSharedPreferences(PREFS_UI, MODE_PRIVATE)
        val txDp = prefs.getFloat(KEY_FS_BAR_TX_DP, 0f)
        val tyDp = prefs.getFloat(KEY_FS_BAR_TY_DP, 0f)
        fullscreenControlsBar.translationX = txDp * d
        fullscreenControlsBar.translationY = tyDp * d
        fullscreenControlsBar.post { clampFullscreenControlsPosition() }
    }

    private fun showFullscreenControlsTemporarily() {
        uiHandler.removeCallbacks(hideFullscreenControlsRunnable)
        fullscreenControlsBar.visibility = View.VISIBLE
        fullscreenControlsBar.post { clampFullscreenControlsPosition() }
        uiHandler.postDelayed(hideFullscreenControlsRunnable, 3500L)
    }

    override fun onOpenQuickMenu() {
        if (quickMenuSheet != null) {
            closeQuickMenu()
            return
        }
        if (isEditingUrl) exitUrlEditMode()
        uiHandler.removeCallbacks(hideFullscreenControlsRunnable)
        if (browserFullscreenMode) {
            fullscreenControlsBar.visibility = View.GONE
        }
        val sheet = QuickMenuSheet(
            context = this,
            isFullscreen = browserFullscreenMode,
            isDesktopMode = snapshot.activeTab()?.desktopMode == true,
            initialLeftInset = cachedNavLeftInset,
            initialRightInset = cachedNavRightInset,
            initialBottomInset = cachedNavBottomInset,
            onAction = { act -> executeQuickMenuAction(act) },
            onEdit = {
                AlertDialog.Builder(this)
                    .setTitle("クイックメニュー設定")
                    .setItems(arrayOf("ブラウザ設定を開く", "ジェスチャ設定を開く")) { _, w ->
                        when (w) {
                            0 -> showSettings()
                            1 -> openGestureConfigScreen()
                        }
                    }
                    .setNegativeButton("閉じる", null)
                    .show()
            },
            onDismiss = { closeQuickMenu() },
        )
        quickMenuSheet = sheet
        outerLayout.addView(
            sheet,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
    }

    private fun closeQuickMenu() {
        val sheet = quickMenuSheet ?: return
        quickMenuSheet = null
        outerLayout.removeView(sheet)
        if (browserFullscreenMode) {
            showFullscreenControlsTemporarily()
        }
    }

    private fun executeQuickMenuAction(actionId: String) {
        when (actionId) {
            "toggle_desktop_mode" -> executeGestureAction("toggle_desktop_mode")
            "restore_closed_tab" -> dispatchAndRender("restore_closed_tab", reloadTab = true)
            "new_tab" -> onNewTab()
            "exit_app" -> {
                webViewPool.saveScrollPositions()
                RustBridge.ioExecutor.execute {
                    try {
                        RustBridge.nativeFlushState(300L)
                    } catch (_: Throwable) {
                    }
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            finishAffinity()
                        }
                    }
                }
            }
            "encoding" -> showEncodingPicker()
            "share" -> shareCurrentPage()
            "toggle_fullscreen" -> setBrowserFullscreen(!browserFullscreenMode)
            "find_in_page" -> openFindBar()
            "go_back" -> {
                val wv = webViewPool.getCurrentWebView()
                if (wv != null && wv.canGoBack()) wv.goBack()
            }
            "go_forward" -> {
                val wv = webViewPool.getCurrentWebView()
                if (wv != null && wv.canGoForward()) wv.goForward()
            }
            "tab_groups" -> onShowGroupDialog()
            "focus_search" -> enterUrlEditMode()
        }
    }

    private fun showEncodingPicker() {
        val labels = arrayOf("UTF-8（標準）", "Shift_JIS", "EUC-JP", "ISO-2022-JP")
        val charsets = arrayOf("UTF-8", "Shift_JIS", "EUC-JP", "ISO-2022-JP")
        AlertDialog.Builder(this)
            .setTitle("文字エンコード")
            .setItems(labels) { _, which ->
                val wv = webViewPool.getCurrentWebView() ?: return@setItems
                wv.settings.defaultTextEncodingName = charsets[which]
                wv.reload()
                Toast.makeText(this, "エンコード: ${charsets[which]}", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun shareCurrentPage() {
        val tab = snapshot.activeTab() ?: return
        if (!UrlSecurity.isHttpOrHttps(tab.url)) {
            Toast.makeText(this, "共有できるURLがありません", Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, tab.title)
            putExtra(Intent.EXTRA_TEXT, tab.url)
        }
        try {
            startActivity(Intent.createChooser(intent, "共有"))
        } catch (_: Exception) {
            Toast.makeText(this, "共有アプリが見つかりません", Toast.LENGTH_SHORT).show()
        }
    }

    private fun setBrowserFullscreen(enabled: Boolean) {
        if (browserFullscreenMode == enabled) return
        browserFullscreenMode = enabled
        if (enabled) {
            if (isEditingUrl) exitUrlEditMode()
            if (findBar.visibility == View.VISIBLE) closeFindBar()
            urlBar.visibility = View.GONE
            tabBar.visibility = View.GONE
            progressBar.visibility = View.GONE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                window.insetsController?.apply {
                    hide(WindowInsets.Type.systemBars())
                    systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                }
            } else {
                @Suppress("DEPRECATION")
                window.decorView.systemUiVisibility = (
                    View.SYSTEM_UI_FLAG_FULLSCREEN or
                        View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                        View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                        View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                        View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                        View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    )
            }
            showFullscreenControlsTemporarily()
            rootLayout.setPadding(cachedLeftInset, 0, cachedRightInset, 0)
            val host = snapshot.activeTab()?.url?.let {
                try { Uri.parse(it).host } catch (_: Exception) { null }
            } ?: ""
            Toast.makeText(
                this,
                "${if (host.isNotEmpty()) "$host - " else ""}全画面表示を終了するには、全画面終了ボタンをタップ、または画面の右上から左下になぞります。",
                Toast.LENGTH_LONG,
            ).show()
        } else {
            uiHandler.removeCallbacks(hideFullscreenControlsRunnable)
            fullscreenControlsBar.visibility = View.GONE
            urlBar.visibility = View.VISIBLE
            tabBar.visibility = View.VISIBLE
            rootLayout.setPadding(cachedLeftInset, cachedTopInset, cachedRightInset, cachedBottomInset)
            if (isPageLoading) {
                progressBar.visibility = View.VISIBLE
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                window.insetsController?.show(WindowInsets.Type.systemBars())
            } else {
                @Suppress("DEPRECATION")
                window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
            }
        }
    }

    private fun openBookmarksDialog() {
        val cur = snapshot.activeTab()
        activeBookmarksDialog?.let {
            if (it.isShowing) it.dismiss()
        }
        activeBookmarksDialog = BookmarksScreen.show(
            context = this,
            getSnapshot = { snapshot },
            currentTitle = cur?.title ?: "",
            currentUrl = cur?.url ?: "",
            onOpenUrl = { url, bg ->
                if (!UrlSecurity.isSafeWebUrl(url)) {
                    Toast.makeText(this, "安全でないURLです", Toast.LENGTH_SHORT).show()
                } else if (bg) {
                    val incog = snapshot.activeTab()?.isIncognito ?: false
                    onOpenNewTabRequested(url, background = true, incognito = incog)
                } else {
                    webViewPool.loadUrlInCurrent(url)
                }
            },
            onAddBookmark = { title, url, fid ->
                dispatchAndRender("add_bookmark", mapOf("title" to title, "url" to url, "folder_id" to fid))
            },
            onRemoveBookmark = { id ->
                dispatchAndRender("remove_bookmark", mapOf("id" to id))
            },
            onCreateFolder = { name ->
                dispatchAndRender("create_bookmark_folder", mapOf("name" to name))
            },
            onRemoveHistory = { id ->
                dispatchAndRender("remove_history", mapOf("id" to id))
            },
            onClearHistory = {
                dispatchAndRender("clear_history")
            },
            onRestoreClosedTab = {
                dispatchAndRender("restore_closed_tab", reloadTab = true)
            },
            onImportHtmlBookmarks = {
                startImportBookmarksHtml()
            },
            onLoadHistoryAsync = { cb ->
                RustBridge.ioExecutor.execute {
                    val list = try {
                        RustBridge.fetchHistory()
                    } catch (_: Exception) {
                        emptyList()
                    }
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            cb(list)
                        }
                    }
                }
            },
        )
    }

    private fun openFindBar() {
        findBar.visibility = View.VISIBLE
        findInput.requestFocus()
        webViewPool.getCurrentWebView()?.setFindListener { activeMatchOrdinal, numberOfMatches, _ ->
            findCountText.text = if (numberOfMatches > 0) "${activeMatchOrdinal + 1}/$numberOfMatches" else "0/0"
        }
    }

    private fun closeFindBar() {
        findBar.visibility = View.GONE
        findInput.setText("")
        findCountText.text = ""
        webViewPool.getCurrentWebView()?.apply {
            clearMatches()
            setFindListener(null)
        }
        hideKeyboard()
    }

    private fun quickToggleBookmark() {
        val active = snapshot.activeTab() ?: return
        val existing = snapshot.bookmarks.firstOrNull { it.url == active.url }
        if (existing != null) {
            dispatchAndRender("remove_bookmark", mapOf("id" to existing.id))
            Toast.makeText(this, "ブックマークを削除しました", Toast.LENGTH_SHORT).show()
        } else {
            dispatchAndRender(
                "add_bookmark",
                mapOf("title" to active.title, "url" to active.url, "folder_id" to 1L),
            )
            Toast.makeText(this, "ブックマークに追加しました", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showMainMenu() {
        val active = snapshot.activeTab()
        val items = arrayOf(
            "新しいタブ",
            "シークレットタブ",
            "タブ一覧・グループ (${snapshot.tabs.size})",
            "閉じたタブを復元 (${snapshot.closedTabs.size})",
            "ブックマーク (${snapshot.bookmarks.size})",
            "履歴",
            "ページ内検索",
            "ホーム画面に追加",
            if (active?.desktopMode == true) "モバイル版表示に切替" else "PC版表示に切替",
            "ジェスチャ設定",
            "再読み込み",
            "設定・移行バックアップ",
        )
        AlertDialog.Builder(this)
            .setItems(items) { _, w ->
                when (w) {
                    0 -> onNewTab()
                    1 -> {
                        dispatchAndRender(
                            "open_tab",
                            mapOf("url" to snapshot.settings.homepage_url(), "incognito" to true),
                            reloadTab = true,
                        )
                    }
                    2 -> showTabListDialog()
                    3 -> dispatchAndRender("restore_closed_tab", reloadTab = true)
                    4 -> openBookmarksDialog()
                    5 -> {
                        val history = RustBridge.fetchHistory()
                        BrowserDialogs.showHistoryDialog(
                            context = this,
                            history = history,
                            onOpenUrl = { url ->
                                if (UrlSecurity.isSafeWebUrl(url)) {
                                    webViewPool.loadUrlInCurrent(url)
                                }
                            },
                            onClearHistory = { dispatchAndRender("clear_history") },
                        )
                    }
                    6 -> openFindBar()
                    7 -> {
                        val wv = webViewPool.getCurrentWebView()
                        val url = wv?.url?.takeIf { UrlSecurity.isHttpOrHttps(it) } ?: active?.url.orEmpty()
                        val title = wv?.title?.takeIf { it.isNotBlank() } ?: active?.title.orEmpty()
                        HomeShortcutHelper.showAddToHomeDialog(this, url, title, wv?.favicon)
                    }
                    8 -> executeGestureAction("toggle_desktop_mode")
                    9 -> openGestureConfigScreen()
                    10 -> webViewPool.getCurrentWebView()?.reload()
                    11 -> showSettings()
                }
            }
            .show()
    }

    private fun AppSettingsState.homepage_url(): String = homepageUrl.ifBlank { "https://www.google.com/" }

    private fun showTabListDialog() {
        BrowserDialogs.showTabManagerDialog(
            context = this,
            snapshot = snapshot,
            onSelectTab = { tid -> onSelectTab(tid) },
            onCloseTab = { tid -> onCloseTab(tid) },
            onRestoreClosed = { dispatchAndRender("restore_closed_tab", reloadTab = true) },
            onNewIncognito = {
                dispatchAndRender(
                    "open_tab",
                    mapOf("url" to snapshot.settings.homepage_url(), "incognito" to true),
                    reloadTab = true,
                )
            },
            onCloseAllInGroup = { gid ->
                dispatchAndRender("close_all_tabs_in_group", mapOf("group_id" to gid), reloadTab = true)
            },
            onManageGroups = { onShowGroupDialog() },
        )
    }

    private fun showSearchEnginePicker() {
        BrowserDialogs.showSearchEngineDialog(
            context = this,
            snapshot = snapshot,
            onSelect = { id -> dispatchAndRender("update_settings", mapOf("default_search_engine_id" to id)) },
            onAddCustom = { id, name, tmpl ->
                dispatchAndRender("add_search_engine", mapOf("id" to id, "name" to name, "template_url" to tmpl))
            },
        )
    }

    private fun showSettings() {
        val currentHost = try {
            Uri.parse(snapshot.activeTab()?.url ?: "").host?.lowercase() ?: ""
        } catch (_: Exception) {
            ""
        }
        BrowserDialogs.showSettingsDialog(
            context = this,
            snapshot = snapshot,
            currentHost = currentHost,
            onDispatch = { cmd, params -> dispatchAndRender(cmd, params) },
            onClearBrowserCache = {
                webViewPool.getCurrentWebView()?.clearCache(true)
                CookieManager.getInstance().removeAllCookies(null)
                WebStorage.getInstance().deleteAllData()
                Thread({
                    RustBridge.clearImgCache()
                }, "sleipnir-img-clear").apply { isDaemon = true }.start()
            },
            onExportBackup = { startExportBackup() },
            onImportBackup = { replace -> startImportBackup(replace) },
            onImportBookmarksHtml = { startImportBookmarksHtml() },
            onEditGestures = { openGestureConfigScreen() },
            onSelectSearchEngine = { showSearchEnginePicker() },
        )
    }

    private fun openGestureConfigScreen() {
        BrowserDialogs.showGestureConfigDialog(
            context = this,
            getSnapshot = { snapshot },
            onSetToggle = { key, enabled ->
                dispatchAndRender("set_gesture_toggle", mapOf("key" to key, "enabled" to enabled)).ok
            },
            onSetMapping = { pat, act ->
                dispatchAndRender("set_gesture_mapping", mapOf("pattern" to pat, "action" to act)).ok
            },
            onSetSensitivity = { sens ->
                dispatchAndRender("update_settings", mapOf("gesture_sensitivity" to sens)).ok
            },
            onResetDefaults = { dispatchAndRender("reset_gesture_mappings").ok },
        )
    }

    private fun startExportBackup() {
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/json"
            putExtra(Intent.EXTRA_TITLE, "sleipnir_lite_backup.json")
        }
        startActivityForResult(intent, REQ_EXPORT_BACKUP)
    }

    private fun startImportBackup(replace: Boolean) {
        pendingImportReplace = replace
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        startActivityForResult(intent, REQ_IMPORT_BACKUP)
    }

    private fun startImportBookmarksHtml() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("text/html", "application/xhtml+xml", "*/*"))
        }
        try {
            startActivityForResult(intent, REQ_IMPORT_BOOKMARKS_HTML)
        } catch (_: Exception) {
            Toast.makeText(this, "ファイル選択アプリが見つかりません", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_FILE_CHOOSER) {
            val cb = fileUploadCallback ?: return
            fileUploadCallback = null
            val uris = WebChromeClient.FileChooserParams.parseResult(resultCode, data)
            cb.onReceiveValue(uris)
            return
        }
        if (resultCode != RESULT_OK || data?.data == null) return
        val uri = data.data ?: return

        if (requestCode == REQ_EXPORT_BACKUP) {
            RustBridge.ioExecutor.execute {
                try {
                    val out = RustBridge.dispatch("export_backup")
                    val json = out.data?.optString("backup_json", "") ?: ""
                    if (json.isEmpty()) {
                        runOnUiThread {
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            Toast.makeText(this, "バックアップ生成に失敗しました", Toast.LENGTH_SHORT).show()
                        }
                        return@execute
                    }
                    val stream = contentResolver.openOutputStream(uri)
                    if (stream == null) {
                        runOnUiThread {
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            Toast.makeText(this, "出力先を開けませんでした", Toast.LENGTH_SHORT).show()
                        }
                        return@execute
                    }
                    stream.use { it.write(json.toByteArray(Charsets.UTF_8)) }
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        Toast.makeText(this, "バックアップを書き出しました", Toast.LENGTH_SHORT).show()
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        Toast.makeText(this, "書き出しエラー: ${e.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
        } else if (requestCode == REQ_IMPORT_BACKUP) {
            val replaceMode = pendingImportReplace
            RustBridge.ioExecutor.execute {
                try {
                    val maxBytes = 10 * 1024 * 1024
                    var tooLarge = false
                    val json = contentResolver.openInputStream(uri)?.use { input ->
                        val out = java.io.ByteArrayOutputStream()
                        val buf = ByteArray(8192)
                        var total = 0
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            total += n
                            if (total > maxBytes) {
                                tooLarge = true
                                return@use null
                            }
                            out.write(buf, 0, n)
                        }
                        out.toString(Charsets.UTF_8.name())
                    }
                    if (tooLarge) {
                        runOnUiThread {
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            Toast.makeText(this, "ファイルが大きすぎます (上限10MB)", Toast.LENGTH_LONG).show()
                        }
                        return@execute
                    }
                    if (!json.isNullOrBlank()) {
                        val out = RustBridge.dispatch(
                            "import_backup",
                            mapOf("json" to json, "replace" to replaceMode),
                        )
                        runOnUiThread {
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            if (out.ok) {
                                if (replaceMode) {
                                    webViewPool.evictAll()
                                }
                                snapshot = out.snapshot
                                applySnapshot(reloadActiveTab = true)
                                val b = out.data?.optInt("bookmarks_imported", 0) ?: 0
                                val t = out.data?.optInt("tabs_imported", 0) ?: 0
                                Toast.makeText(this, "復元完了: ブックマーク $b 件 / タブ $t 件", Toast.LENGTH_LONG).show()
                            } else if (!out.error.isNullOrBlank()) {
                                Toast.makeText(this, out.error, Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        Toast.makeText(this, "読み込みエラー: ${e.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
        } else if (requestCode == REQ_IMPORT_BOOKMARKS_HTML) {
            RustBridge.ioExecutor.execute {
                try {
                    val maxBytes = 10 * 1024 * 1024
                    var tooLarge = false
                    val rawBytes = contentResolver.openInputStream(uri)?.use { input ->
                        val out = java.io.ByteArrayOutputStream()
                        val buf = ByteArray(8192)
                        var total = 0
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            total += n
                            if (total > maxBytes) {
                                tooLarge = true
                                return@use null
                            }
                            out.write(buf, 0, n)
                        }
                        out.toByteArray()
                    }
                    val html = rawBytes?.let { bytes ->
                        // Try strict UTF-8 first, then fall back to Shift_JIS (Windows-31J) for PC Sleipnir exports
                        try {
                            Charsets.UTF_8.newDecoder()
                                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                                .decode(java.nio.ByteBuffer.wrap(bytes))
                                .toString()
                        } catch (_: Exception) {
                            try {
                                java.nio.charset.Charset.forName("Shift_JIS")
                                    .decode(java.nio.ByteBuffer.wrap(bytes))
                                    .toString()
                            } catch (_: Exception) {
                                String(bytes, Charsets.UTF_8)
                            }
                        }
                    }
                    if (tooLarge) {
                        runOnUiThread {
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            Toast.makeText(this, "ファイルが大きすぎます (上限10MB)", Toast.LENGTH_LONG).show()
                        }
                        return@execute
                    }
                    if (!html.isNullOrBlank()) {
                        val out = RustBridge.dispatch("import_bookmarks_html", mapOf("html" to html))
                        runOnUiThread {
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            if (out.ok) {
                                snapshot = out.snapshot
                                applySnapshot(reloadActiveTab = false)
                                val b = out.data?.optInt("bookmarks_imported", 0) ?: 0
                                val f = out.data?.optInt("folders_created", 0) ?: 0
                                val dup = out.data?.optInt("skipped_duplicates", 0) ?: 0
                                Toast.makeText(
                                    this,
                                    "HTML取込完了: ブックマーク $b 件 / フォルダ $f 件（重複 $dup 件スキップ）",
                                    Toast.LENGTH_LONG,
                                ).show()
                            } else if (!out.error.isNullOrBlank()) {
                                Toast.makeText(this, out.error, Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        Toast.makeText(this, "HTML読み込みエラー: ${e.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    // TabBarCallbacks
    override fun onSelectTab(tabId: Long) {
        if (findBar.visibility == View.VISIBLE) closeFindBar()
        if (snapshot.activeTab()?.id == tabId) return
        snapshot.activeTab()?.let { webViewPool.captureThumbnail(it.id) }
        urlInput.clearFocus()
        webViewPool.saveScrollPositions()
        val targetTab = snapshot.tabs.firstOrNull { it.id == tabId }
        if (targetTab != null && RustBridge.selectTabFast(tabId)) {
            snapshot = snapshot.copy(
                activeGroupId = targetTab.groupId,
                groups = snapshot.groups.map { g ->
                    if (g.id == targetTab.groupId) g.copy(activeTabId = tabId) else g
                },
            )
            applySnapshot(reloadActiveTab = true)
        } else {
            dispatchAndRender("select_tab", mapOf("tab_id" to tabId), reloadTab = true)
        }
    }

    override fun onCloseTab(tabId: Long) {
        val out = RustBridge.dispatch("close_tab", mapOf("tab_id" to tabId, "force" to false))
        val closed = out.data?.optBoolean("closed", false) ?: false
        snapshot = out.snapshot
        if (closed) {
            webViewPool.evictTab(tabId)
            applySnapshot(reloadActiveTab = true)
        } else {
            Toast.makeText(this, "保護タブは閉じられません", Toast.LENGTH_SHORT).show()
            applySnapshot(reloadActiveTab = false)
        }
    }

    override fun onTabLongPress(tab: TabItem) {
        BrowserDialogs.showTabLongPressMenu(
            context = this,
            tab = tab,
            groups = snapshot.groups,
            onToggleProtect = { id -> dispatchAndRender("toggle_protect_tab", mapOf("tab_id" to id)) },
            onToggleDesktop = { id ->
                val out = dispatchAndRender("toggle_desktop_mode", mapOf("tab_id" to id))
                out.snapshot.tabs.firstOrNull { it.id == id }?.let { webViewPool.applyDesktopMode(it, true) }
            },
            onDuplicate = { id -> dispatchAndRender("duplicate_tab", mapOf("tab_id" to id), reloadTab = true) },
            onMoveGroup = { tid, gid ->
                dispatchAndRender("move_tab_to_group", mapOf("tab_id" to tid, "target_group_id" to gid), reloadTab = true)
            },
            onCloseOthers = { id ->
                dispatchAndRender("close_other_tabs", mapOf("keep_tab_id" to id), reloadTab = true)
            },
            onCloseForce = { id ->
                webViewPool.evictTab(id)
                dispatchAndRender("close_tab", mapOf("tab_id" to id, "force" to true), reloadTab = true)
            },
        )
    }

    override fun onNewTab() {
        dispatchAndRender(
            "open_tab",
            mapOf("url" to snapshot.settings.homepage_url(), "background" to false, "incognito" to false),
            reloadTab = true,
        )
    }

    override fun onShowGroupDialog() {
        BrowserDialogs.showGroupManagerDialog(
            context = this,
            snapshot = snapshot,
            onSelectGroup = { gid -> dispatchAndRender("select_group", mapOf("group_id" to gid), reloadTab = true) },
            onCreateGroup = { name, color ->
                dispatchAndRender("create_group", mapOf("name" to name, "color_hex" to color), reloadTab = true)
            },
            onRenameGroup = { gid, name -> dispatchAndRender("rename_group", mapOf("group_id" to gid, "name" to name)) },
            onDeleteGroup = { gid -> dispatchAndRender("delete_group", mapOf("group_id" to gid), reloadTab = true) },
        )
    }

    private fun switchRelativeTab(delta: Int, persist: Boolean = true) {
        if (findBar.visibility == View.VISIBLE) closeFindBar()
        snapshot.activeTab()?.let { webViewPool.captureThumbnail(it.id) }
        exitUrlEditMode()
        if (persist) {
            webViewPool.saveScrollPositions()
        }
        val newTabId = RustBridge.switchRelativeTabFast(delta, persist)
        if (newTabId != -1L) {
            val activeGid = snapshot.activeGroupId
            snapshot = snapshot.copy(
                groups = snapshot.groups.map { g ->
                    if (g.id == activeGid) g.copy(activeTabId = newTabId) else g
                },
            )
            applySnapshot(reloadActiveTab = true)
        } else {
            dispatchAndRender("switch_relative_tab", mapOf("delta" to delta, "persist" to persist), reloadTab = true)
        }
    }

    override fun onToggleFullscreen() {
        setBrowserFullscreen(!browserFullscreenMode)
    }

    override fun onEnterGestureMode() {
        gestureOverlay.enterDedicatedGestureMode()
    }

    override fun getTabThumbnail(tabId: Long): Bitmap? = webViewPool.getThumbnail(tabId)

    // WebViewHostCallbacks
    override fun onPageProgress(tabId: Long, progress: Int) {
        if (snapshot.activeTab()?.id != tabId) return
        if (progress in 1..99) {
            isPageLoading = true
            reloadBtn.text = "✕"
            progressBar.visibility = if (browserFullscreenMode) View.GONE else View.VISIBLE
            progressBar.progress = progress
        } else {
            isPageLoading = false
            reloadBtn.text = "↻"
            progressBar.visibility = View.GONE
        }
    }

    override fun onPageStarted(tabId: Long, url: String) {
        RustBridge.updateTabMetaAsync(tabId, url, null, false)
        snapshot = snapshot.copy(
            tabs = snapshot.tabs.map { if (it.id == tabId) it.copy(url = url) else it },
        )
        if (snapshot.activeTab()?.id == tabId) {
            snapshot.activeTab()?.let { updateAddressDisplay(it) }
            if (!urlInput.hasFocus()) {
                urlInput.setText(url)
            }
        }
        tabBar.render(snapshot)
    }

    override fun onPageFinished(tabId: Long, url: String, title: String) {
        val isIncognito = snapshot.tabs.firstOrNull { it.id == tabId }?.isIncognito ?: false
        val shouldRecord = !isIncognito && url != "about:blank"
        RustBridge.updateTabMetaAsync(tabId, url, title, shouldRecord)
        snapshot = snapshot.copy(
            tabs = snapshot.tabs.map {
                if (it.id == tabId) it.copy(url = url, title = title) else it
            },
            adblockBlockedCount = RustBridge.nativeGetAdblockCount(),
        )
        if (snapshot.activeTab()?.id == tabId) {
            webViewPool.captureThumbnail(tabId)
        }
        applySnapshot(reloadActiveTab = false)
    }

    override fun onTitleReceived(tabId: Long, title: String) {
        RustBridge.updateTabMetaAsync(tabId, null, title, false)
        snapshot = snapshot.copy(
            tabs = snapshot.tabs.map { if (it.id == tabId) it.copy(title = title) else it },
        )
        if (snapshot.activeTab()?.id == tabId) {
            snapshot.activeTab()?.let { updateAddressDisplay(it) }
        }
        tabBar.render(snapshot)
    }

    override fun onOpenNewTabRequested(
        url: String,
        background: Boolean,
        incognito: Boolean,
        referer: String?,
    ) {
        if (!UrlSecurity.isSafeWebUrl(url)) return
        val out = RustBridge.dispatch(
            "open_tab",
            mapOf("url" to url, "background" to background, "incognito" to incognito),
        )
        val newTabId = out.data?.optLong("tab_id", -1L) ?: -1L
        if (out.ok && newTabId != -1L && !referer.isNullOrBlank()) {
            webViewPool.setTabReferer(newTabId, referer, targetUrl = url, incognito = incognito)
        }
        snapshot = out.snapshot
        if (!out.ok && !out.error.isNullOrBlank()) {
            Toast.makeText(this, out.error, Toast.LENGTH_SHORT).show()
            return
        }
        applySnapshot(reloadActiveTab = !background)
        if (background && newTabId != -1L) {
            out.snapshot.tabs.firstOrNull { it.id == newTabId }?.let { newTab ->
                webViewPool.preloadBackgroundTab(newTab)
            }
        }
    }

    override fun onShowCustomView(view: View, callback: WebChromeClient.CustomViewCallback) {
        if (customViewCallback != null) {
            callback.onCustomViewHidden()
            return
        }
        if (isEditingUrl) exitUrlEditMode()
        closeQuickMenu()
        uiHandler.removeCallbacks(hideFullscreenControlsRunnable)
        fullscreenControlsBar.visibility = View.GONE
        gestureOverlay.cancelAllGestures()
        fullscreenContainer.removeAllViews()
        fullscreenContainer.addView(view)
        fullscreenContainer.visibility = View.VISIBLE
        customViewCallback = callback
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.apply {
                hide(WindowInsets.Type.ime() or WindowInsets.Type.systemBars())
                systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                )
        }
    }

    override fun onHideCustomView() {
        val cb = customViewCallback
        customViewCallback = null
        fullscreenContainer.visibility = View.GONE
        fullscreenContainer.removeAllViews()
        cb?.onCustomViewHidden()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (!browserFullscreenMode) {
                window.insetsController?.show(WindowInsets.Type.systemBars())
            } else {
                window.insetsController?.apply {
                    hide(WindowInsets.Type.systemBars())
                    systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                }
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = if (!browserFullscreenMode) {
                View.SYSTEM_UI_FLAG_VISIBLE
            } else {
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            }
        }
    }

    override fun onShowFileChooser(
        filePathCallback: ValueCallback<Array<Uri>>,
        fileChooserParams: WebChromeClient.FileChooserParams,
    ): Boolean {
        fileUploadCallback?.onReceiveValue(null)
        fileUploadCallback = filePathCallback
        return try {
            startActivityForResult(fileChooserParams.createIntent(), REQ_FILE_CHOOSER)
            true
        } catch (_: Exception) {
            fileUploadCallback = null
            false
        }
    }

    override fun isHoldAndGoEnabled(): Boolean = snapshot.settings.holdAndGoEnabled

    override fun getCurrentTab(tabId: Long): TabItem? = snapshot.tabs.firstOrNull { it.id == tabId }

    override fun onRequestStoragePermission(onResult: (Boolean) -> Unit) {
        if (Build.VERSION.SDK_INT > Build.VERSION_CODES.P ||
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        ) {
            onResult(true)
            return
        }
        pendingStorageCallback = onResult
        requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), REQ_WRITE_STORAGE)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_WRITE_STORAGE) {
            val cb = pendingStorageCallback
            pendingStorageCallback = null
            val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
            cb?.invoke(granted)
        }
    }

    // ViewerBridgeCallbacks (called from WebMessagePort -> marshal to UI thread)
    override fun onOpenViewer(
        pages: List<ViewerPage>,
        startIndex: Int,
        pageReferer: String?,
        artworkId: String?,
        site: ViewerSite,
    ) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            if (snapshot.activeTab()?.isIncognito == true) return@runOnUiThread
            closeQuickMenu()
            uiHandler.removeCallbacks(hideFullscreenControlsRunnable)
            fullscreenControlsBar.visibility = View.GONE
            val sourceTabId = snapshot.activeTab()?.id ?: -1L
            nativeImageViewer.open(pages, startIndex, pageReferer, artworkId, site, sourceTabId)
        }
    }

    override fun onUpdateViewerPages(
        pages: List<ViewerPage>,
        artworkId: String?,
        selectedIndex: Int?,
    ) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            if (snapshot.activeTab()?.isIncognito == true) return@runOnUiThread
            nativeImageViewer.updatePages(pages, artworkId, selectedIndex)
        }
    }

    override fun onPrefetchUrls(urls: Array<String>) {
        if (snapshot.activeTab()?.isIncognito == true) return
        val gen = RustBridge.advancePrefetchGen()
        RustBridge.prefetchImagesAsync(urls, gen, highPriority = false)
    }

    override fun onEngageResult(message: String) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        }
    }

    private fun handleBackNavigation(): Boolean {
        if (::nativeImageViewer.isInitialized && nativeImageViewer.isOpen) {
            nativeImageViewer.close()
            return true
        }
        if (quickMenuSheet != null) {
            closeQuickMenu()
            return true
        }
        if (fullscreenContainer.visibility == View.VISIBLE) {
            onHideCustomView()
            return true
        }
        if (browserFullscreenMode) {
            setBrowserFullscreen(false)
            return true
        }
        if (gestureOverlay.isDedicatedMode()) {
            gestureOverlay.exitDedicatedGestureMode()
            return true
        }
        if (isEditingUrl) {
            exitUrlEditMode()
            return true
        }
        if (findBar.visibility == View.VISIBLE) {
            closeFindBar()
            return true
        }
        val wv = webViewPool.getCurrentWebView()
        if (wv != null && wv.canGoBack()) {
            wv.goBack()
            return true
        }
        return false
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (!handleBackNavigation()) {
            super.onBackPressed()
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (::webViewPool.isInitialized) {
            webViewPool.trimMemory(level)
        }
        val aggressive = level >= TRIM_MEMORY_RUNNING_LOW
        RustBridge.trimImgCache(aggressive)
        if (::nativeImageViewer.isInitialized) {
            nativeImageViewer.trimMemory(aggressive)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onLowMemory() {
        super.onLowMemory()
        if (::webViewPool.isInitialized) {
            webViewPool.trimMemory(TRIM_MEMORY_RUNNING_LOW)
        }
        RustBridge.trimImgCache(aggressive = true)
        if (::nativeImageViewer.isInitialized) {
            nativeImageViewer.trimMemory(aggressive = true)
        }
    }

    override fun onResume() {
        super.onResume()
        if (::nativeImageViewer.isInitialized) {
            nativeImageViewer.onHostResume()
        }
        webViewPool.onResumeActive()
    }

    override fun onPause() {
        super.onPause()
        gestureOverlay.cancelAllGestures()
        webViewPool.onPauseAll()
        webViewPool.saveScrollPositions()
        RustBridge.flushStateAsync(150L)
    }

    override fun onDestroy() {
        uiHandler.removeCallbacksAndMessages(null)
        activeBookmarksDialog?.let {
            if (it.isShowing) it.dismiss()
        }
        activeBookmarksDialog = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            backInvokedCallback?.let {
                try {
                    onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it)
                } catch (_: Exception) {
                }
            }
            backInvokedCallback = null
        }
        pendingStorageCallback = null
        fileUploadCallback?.onReceiveValue(null)
        fileUploadCallback = null
        customViewCallback?.onCustomViewHidden()
        customViewCallback = null
        if (::nativeImageViewer.isInitialized) {
            nativeImageViewer.destroy()
        }
        webViewPool.evictAll()
        super.onDestroy()
    }
}
