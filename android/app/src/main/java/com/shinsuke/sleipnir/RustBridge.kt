package com.shinsuke.sleipnir

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

data class TabItem(
    val id: Long,
    val title: String,
    val url: String,
    val groupId: Long,
    val isProtected: Boolean,
    val isIncognito: Boolean,
    val desktopMode: Boolean,
    val scrollY: Int,
)

data class TabGroupItem(
    val id: Long,
    val name: String,
    val colorHex: String,
    val activeTabId: Long?,
)

data class ClosedTabItem(
    val title: String,
    val url: String,
    val groupId: Long,
    val closedAt: Long,
)

data class BookmarkEntry(
    val id: Long,
    val title: String,
    val url: String,
    val folderId: Long,
)

data class BookmarkFolderEntry(
    val id: Long,
    val name: String,
    val parentId: Long?,
)

data class HistoryItem(
    val id: Long,
    val title: String,
    val url: String,
    val visitedAt: Long,
    val visitCount: Int,
)

data class SearchEngineItem(
    val id: String,
    val name: String,
    val templateUrl: String,
)

data class AppSettingsState(
    val adblockEnabled: Boolean,
    val holdAndGoEnabled: Boolean,
    val gestureEnabled: Boolean,
    val gesturePadVisible: Boolean,
    val gestureSensitivity: Float,
    val tabBarBottom: Boolean,
    val darkMode: Boolean,
    val maxActiveWebviews: Int,
    val defaultSearchEngineId: String,
    val homepageUrl: String,
    val gestureMap: Map<String, String>,
    val gestureToggles: Map<String, Boolean>,
)

data class BrowserSnapshot(
    val activeGroupId: Long,
    val groups: List<TabGroupItem>,
    val tabs: List<TabItem>,
    val closedTabs: List<ClosedTabItem>,
    val bookmarks: List<BookmarkEntry>,
    val bookmarkFolders: List<BookmarkFolderEntry>,
    val historyCount: Int,
    val searchEngines: List<SearchEngineItem>,
    val settings: AppSettingsState,
    val adblockCustomDomains: List<String>,
    val adblockWhitelist: List<String>,
    val adblockBlockedCount: Long,
) {
    fun activeGroup(): TabGroupItem? = groups.firstOrNull { it.id == activeGroupId }

    fun tabsInActiveGroup(): List<TabItem> = tabs.filter { it.groupId == activeGroupId }

    fun activeTab(): TabItem? {
        val g = activeGroup() ?: return tabs.firstOrNull()
        val tid = g.activeTabId
        return tabs.firstOrNull { it.id == tid } ?: tabsInActiveGroup().firstOrNull()
    }

    fun activeSearchEngine(): SearchEngineItem? =
        searchEngines.firstOrNull { it.id == settings.defaultSearchEngineId } ?: searchEngines.firstOrNull()

    fun isBookmarked(url: String): Boolean = bookmarks.any { it.url == url }

    companion object {
        fun emptyFallback(): BrowserSnapshot = BrowserSnapshot(
            activeGroupId = 1L,
            groups = emptyList(),
            tabs = emptyList(),
            closedTabs = emptyList(),
            bookmarks = emptyList(),
            bookmarkFolders = emptyList(),
            historyCount = 0,
            searchEngines = emptyList(),
            settings = AppSettingsState(
                adblockEnabled = true,
                holdAndGoEnabled = true,
                gestureEnabled = true,
                gesturePadVisible = true,
                gestureSensitivity = 1.0f,
                tabBarBottom = true,
                darkMode = true,
                maxActiveWebviews = 4,
                defaultSearchEngineId = "google",
                homepageUrl = "https://www.google.com/",
                gestureMap = emptyMap(),
                gestureToggles = emptyMap(),
            ),
            adblockCustomDomains = emptyList(),
            adblockWhitelist = emptyList(),
            adblockBlockedCount = 0L,
        )
    }
}

data class DispatchOutcome(
    val ok: Boolean,
    val error: String?,
    val data: JSONObject?,
    val snapshot: BrowserSnapshot,
)

data class GestureRecognitionResult(
    val pattern: String,
    val action: String,
    val label: String,
)

object RustBridge {
    init {
        System.loadLibrary("sleipnir_core")
    }

    @Volatile
    private var lastSnapshot: BrowserSnapshot? = null

    @Volatile
    private var adblockBloom: LongArray? = null

    @Volatile
    private var adblockEnabled: Boolean = true

    val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "sleipnir-io").apply { isDaemon = true }
    }

    private const val BLOOM_BITS_MASK = (2048L * 64L) - 1L
    private const val FNV_OFFSET = -0x340d631b7bdddcdbL // 0xcbf29ce484222325u64
    private const val FNV_PRIME = 0x100000001b3L
    private const val MIX_MUL = 0x517cc1b727220a95L
    private const val MIX_MUL2 = -0x00ae502812aa7333L // 0xff51afd7ed558ccdu64

    private val FAST_PATH_PATTERNS = arrayOf(
        "/pagead/",
        "/ads/js/",
        "/adserver/",
        "/adservice.google.",
        "/adsense/",
        "/doubleclick/",
        "/popunder",
        "/prebid.js",
        "/pixel.gif",
        "/tracking.js",
    )

    @JvmStatic
    external fun nativeInit(storagePath: String): String?

    @JvmStatic
    external fun nativeDispatch(commandJson: String): String?

    @JvmStatic
    external fun nativeDispatchLite(commandJson: String): String?

    @JvmStatic
    external fun nativeSelectTab(tabId: Long): Boolean

    @JvmStatic
    external fun nativeSwitchRelativeTab(delta: Int, persist: Boolean): Long

    @JvmStatic
    external fun nativeUpdateTabScroll(tabId: Long, scrollY: Int)

    @JvmStatic
    external fun nativeUpdateTabMeta(tabId: Long, url: String?, title: String?, recordHistory: Boolean)

    @JvmStatic
    external fun nativeFlushState(timeoutMs: Long): Boolean

    @JvmStatic
    external fun nativeShouldBlockUrl(url: String, pageHost: String): Boolean

    @JvmStatic
    external fun nativeIsAdblockEnabled(): Boolean

    @JvmStatic
    external fun nativeGetAdblockBloom(): LongArray?

    @JvmStatic
    external fun nativeRecognizeGesture(pointsFlat: FloatArray): String?

    @JvmStatic
    external fun nativeRecognizeGestureWithBounds(
        pointsFlat: FloatArray,
        viewWDp: Float,
        viewHDp: Float,
    ): String?

    @JvmStatic
    external fun nativeRecognizeGestureForRecord(
        pointsFlat: FloatArray,
        viewWDp: Float,
        viewHDp: Float,
    ): String?

    @JvmStatic
    external fun nativeNormalizeInput(input: String): String?

    @JvmStatic
    external fun nativeGetAdblockCount(): Long

    @JvmStatic
    external fun nativeInitImgCache(cacheDir: String)

    @JvmStatic
    external fun nativeIsCacheableImageUrl(url: String): Boolean

    @JvmStatic
    external fun nativeRewriteImageUrl(url: String): String?

    @JvmStatic
    external fun nativeGetCachedImagePath(url: String): String?

    @JvmStatic
    external fun nativeFetchImageBytes(url: String): ByteArray?

    @JvmStatic
    external fun nativePrefetchImages(urls: Array<String>, generation: Long, highPriority: Boolean)

    @JvmStatic
    external fun nativeAdvancePrefetchGen(): Long

    @JvmStatic
    external fun nativeTrimImgCache(aggressive: Boolean)

    @JvmStatic
    external fun nativeClearImgCache()

    fun initImgCache(cacheDir: String) {
        try {
            nativeInitImgCache(cacheDir)
        } catch (_: Throwable) {
        }
    }

    fun rewriteImageUrl(url: String): String? = try {
        nativeRewriteImageUrl(url)
    } catch (_: Throwable) {
        null
    }

    fun getCachedImagePath(url: String): String? = try {
        nativeGetCachedImagePath(url)
    } catch (_: Throwable) {
        null
    }

    fun fetchImageBytes(url: String): ByteArray? = try {
        nativeFetchImageBytes(url)
    } catch (_: Throwable) {
        null
    }

    fun prefetchImagesAsync(urls: Array<String>, generation: Long, highPriority: Boolean = false) {
        if (urls.isEmpty()) return
        try {
            nativePrefetchImages(urls, generation, highPriority)
        } catch (_: Throwable) {
        }
    }

    fun advancePrefetchGen(): Long = try {
        nativeAdvancePrefetchGen()
    } catch (_: Throwable) {
        1L
    }

    fun trimImgCache(aggressive: Boolean) {
        try {
            nativeTrimImgCache(aggressive)
        } catch (_: Throwable) {
        }
    }

    fun clearImgCache() {
        try {
            nativeClearImgCache()
        } catch (_: Throwable) {
        }
    }

    /** Zero-JSON primitive tab selection (no JSON parse/serialize round-trip). */
    fun selectTabFast(tabId: Long): Boolean = try {
        nativeSelectTab(tabId)
    } catch (_: Throwable) {
        false
    }

    /** Zero-JSON primitive relative tab switch. Returns new active tab ID, or -1L on failure. */
    fun switchRelativeTabFast(delta: Int, persist: Boolean): Long = try {
        nativeSwitchRelativeTab(delta, persist)
    } catch (_: Throwable) {
        -1L
    }

    /** Zero-JSON async scroll persistence on background IO thread. */
    fun updateTabScrollAsync(tabId: Long, scrollY: Int) {
        ioExecutor.execute {
            try {
                nativeUpdateTabScroll(tabId, scrollY)
            } catch (_: Throwable) {
            }
        }
    }

    /** Zero-JSON async tab metadata & history update on background IO thread. */
    fun updateTabMetaAsync(tabId: Long, url: String?, title: String?, recordHistory: Boolean) {
        ioExecutor.execute {
            try {
                nativeUpdateTabMeta(tabId, url, title, recordHistory)
            } catch (_: Throwable) {
            }
        }
    }

    fun init(storagePath: String): DispatchOutcome {
        val out = parseResponse(nativeInit(storagePath))
        refreshAdblockFilter()
        return out
    }

    fun refreshAdblockFilter() {
        adblockEnabled = try {
            nativeIsAdblockEnabled()
        } catch (_: Throwable) {
            true
        }
        adblockBloom = try {
            nativeGetAdblockBloom()
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Zero-allocation 2-stage adblock pre-filter on Kotlin side.
     * Returns false immediately (skipping JNI entirely) when Bloom filter and path patterns do not hit.
     */
    fun shouldBlockUrlFast(url: String, pageHost: String): Boolean {
        if (!adblockEnabled) return false
        val bloom = adblockBloom
        if (bloom == null || bloom.size != 2048) {
            return nativeShouldBlockUrl(url, pageHost)
        }
        if (bloomMightMatchUrl(url, bloom) || matchesFastPathPattern(url)) {
            return nativeShouldBlockUrl(url, pageHost)
        }
        return false
    }

    private fun bloomMightMatchUrl(url: String, bloom: LongArray): Boolean {
        val schemeIdx = url.indexOf("://")
        if (schemeIdx < 0) return false
        var start = schemeIdx + 3
        val len = url.length
        var end = len
        for (i in start until len) {
            val c = url[i]
            if (c == '/' || c == '?' || c == '#') {
                end = i
                break
            }
        }
        if (start >= end) return false
        // Skip userinfo@
        for (i in end - 1 downTo start) {
            if (url[i] == '@') {
                start = i + 1
                break
            }
        }
        if (start >= end) return false
        // Strip IPv6 brackets or :port
        if (url[start] == '[') {
            start++
            val close = url.indexOf(']', start)
            if (close in start until end) end = close
        } else {
            for (i in start until end) {
                if (url[i] == ':') {
                    end = i
                    break
                }
            }
        }
        if (start >= end) return false
        // Trim trailing dots (FQDN form such as doubleclick.net.)
        while (end > start && url[end - 1] == '.') {
            end--
        }
        if (start >= end) return false

        // Walk host and each parent suffix from left to right without allocating substrings
        var labelStart = start
        while (labelStart < end) {
            var h1 = FNV_OFFSET
            for (i in labelStart until end) {
                var b = url[i].code
                if (b in 65..90) b += 32 // ASCII lowercase
                h1 = (h1 xor b.toLong()) * FNV_PRIME
            }
            val x = (h1 xor (h1 ushr 33)) * MIX_MUL
            val y = (x xor (x ushr 29)) * MIX_MUL2
            val h2 = (y xor (y ushr 32)) or 1L

            var hit = true
            for (k in 0 until 3) {
                val bit = (h1 + k.toLong() * h2) and BLOOM_BITS_MASK
                val wordIdx = (bit ushr 6).toInt()
                if ((bloom[wordIdx] and (1L shl (bit.toInt() and 63))) == 0L) {
                    hit = false
                    break
                }
            }
            if (hit) return true

            var nextDot = -1
            for (i in labelStart until end) {
                if (url[i] == '.') {
                    nextDot = i
                    break
                }
            }
            if (nextDot < 0) break
            labelStart = nextDot + 1
        }
        return false
    }

    private fun matchesFastPathPattern(url: String): Boolean {
        val schemeIdx = url.indexOf("://")
        val afterScheme = if (schemeIdx >= 0) schemeIdx + 3 else 0
        val pathStart = url.indexOf('/', afterScheme)
        if (pathStart < 0) return false
        var pathEnd = url.length
        for (i in pathStart until pathEnd) {
            val c = url[i]
            if (c == '?' || c == '#') {
                pathEnd = i
                break
            }
        }
        val pathLen = pathEnd - pathStart
        if (pathLen < 8) return false
        for (pat in FAST_PATH_PATTERNS) {
            val pLen = pat.length
            if (pathLen < pLen) continue
            val limit = pathEnd - pLen
            val firstLo = pat[0]
            val firstHi = firstLo.uppercaseChar()
            var i = pathStart
            while (i <= limit) {
                val ch = url[i]
                if (ch == firstLo || ch == firstHi) {
                    if (url.regionMatches(i, pat, 0, pLen, ignoreCase = true)) {
                        return true
                    }
                }
                i++
            }
        }
        return false
    }

    fun dispatch(cmd: String, params: Map<String, Any?> = emptyMap()): DispatchOutcome {
        val obj = buildCmdJson(cmd, params)
        val out = parseResponse(nativeDispatch(obj.toString()))
        if (cmd == "update_settings" || cmd == "toggle_whitelist_host" ||
            cmd == "add_adblock_domain" || cmd == "remove_adblock_domain" ||
            cmd == "import_backup"
        ) {
            refreshAdblockFilter()
        }
        return out
    }

    fun dispatchLite(cmd: String, params: Map<String, Any?> = emptyMap()): Boolean {
        val obj = buildCmdJson(cmd, params)
        val raw = nativeDispatchLite(obj.toString()) ?: return false
        return try {
            JSONObject(raw).optBoolean("ok", false)
        } catch (_: Exception) {
            false
        }
    }

    fun dispatchLiteAsync(cmd: String, params: Map<String, Any?> = emptyMap()) {
        val jsonStr = buildCmdJson(cmd, params).toString()
        ioExecutor.execute {
            try {
                nativeDispatchLite(jsonStr)
            } catch (_: Throwable) {
            }
        }
    }

    fun flushStateAsync(timeoutMs: Long = 200L) {
        ioExecutor.execute {
            try {
                nativeFlushState(timeoutMs)
            } catch (_: Throwable) {
            }
        }
    }

    fun fetchHistory(): List<HistoryItem> {
        val out = dispatch("get_history")
        return parseHistory(out.data?.optJSONArray("history"))
    }

    fun recognizeGesture(pointsFlat: FloatArray): GestureRecognitionResult {
        return parseGestureResult(nativeRecognizeGesture(pointsFlat))
    }

    fun recognizeGesture(pointsFlat: FloatArray, viewWDp: Float, viewHDp: Float): GestureRecognitionResult {
        return parseGestureResult(nativeRecognizeGestureWithBounds(pointsFlat, viewWDp, viewHDp))
    }

    fun recognizeGestureForRecord(pointsFlat: FloatArray, viewWDp: Float, viewHDp: Float): GestureRecognitionResult {
        return parseGestureResult(nativeRecognizeGestureForRecord(pointsFlat, viewWDp, viewHDp))
    }

    private fun parseGestureResult(raw: String?): GestureRecognitionResult {
        if (raw.isNullOrBlank()) return GestureRecognitionResult("", "none", "未割り当て")
        return try {
            val obj = JSONObject(raw)
            GestureRecognitionResult(
                pattern = obj.optString("pattern", ""),
                action = obj.optString("action", "none"),
                label = obj.optString("label", "未割り当て"),
            )
        } catch (_: Exception) {
            GestureRecognitionResult("", "none", "未割り当て")
        }
    }

    fun normalizeInputSafe(input: String): String {
        return nativeNormalizeInput(input)?.takeIf { it.isNotBlank() } ?: "about:blank"
    }

    private fun buildCmdJson(cmd: String, params: Map<String, Any?>): JSONObject {
        val obj = JSONObject()
        obj.put("cmd", cmd)
        for ((k, v) in params) {
            when (v) {
                null -> obj.put(k, JSONObject.NULL)
                else -> obj.put(k, v)
            }
        }
        return obj
    }

    private fun parseResponse(raw: String?): DispatchOutcome {
        if (raw.isNullOrBlank()) {
            return DispatchOutcome(
                ok = false,
                error = "Native response was empty",
                data = null,
                snapshot = lastSnapshot ?: BrowserSnapshot.emptyFallback(),
            )
        }
        return try {
            val root = JSONObject(raw)
            val ok = root.optBoolean("ok", false)
            val error = if (root.isNull("error")) null else root.optString("error", "")
            val data = root.optJSONObject("data")
            val blockedCount = root.optLong("adblock_blocked_count", 0L)
            val st = root.optJSONObject("state")

            val snap = if (st != null) {
                BrowserSnapshot(
                    activeGroupId = st.optLong("active_group_id", 1L),
                    groups = parseGroups(st.optJSONArray("groups")),
                    tabs = parseTabs(st.optJSONArray("tabs")),
                    closedTabs = parseClosedTabs(st.optJSONArray("closed_tabs")),
                    bookmarks = parseBookmarks(st.optJSONArray("bookmarks")),
                    bookmarkFolders = parseFolders(st.optJSONArray("bookmark_folders")),
                    historyCount = st.optInt("history_count", 0),
                    searchEngines = parseSearchEngines(st.optJSONArray("search_engines")),
                    settings = parseSettings(st.optJSONObject("settings") ?: JSONObject()),
                    adblockCustomDomains = parseStringList(st.optJSONArray("adblock_custom_domains")),
                    adblockWhitelist = parseStringList(st.optJSONArray("adblock_whitelist")),
                    adblockBlockedCount = blockedCount,
                ).also { lastSnapshot = it }
            } else {
                lastSnapshot ?: BrowserSnapshot.emptyFallback()
            }

            DispatchOutcome(
                ok = ok,
                error = error?.takeIf { it.isNotEmpty() },
                data = data,
                snapshot = snap,
            )
        } catch (e: Exception) {
            DispatchOutcome(
                ok = false,
                error = "JSON parse error: ${e.message}",
                data = null,
                snapshot = lastSnapshot ?: BrowserSnapshot.emptyFallback(),
            )
        }
    }

    private fun parseGroups(arr: JSONArray?): List<TabGroupItem> {
        if (arr == null) return emptyList()
        return List(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            TabGroupItem(
                id = o.optLong("id"),
                name = o.optString("name", "グループ"),
                colorHex = o.optString("color_hex", "#00B0FF"),
                activeTabId = if (o.isNull("active_tab_id")) null else o.optLong("active_tab_id"),
            )
        }
    }

    private fun parseTabs(arr: JSONArray?): List<TabItem> {
        if (arr == null) return emptyList()
        return List(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            TabItem(
                id = o.optLong("id"),
                title = o.optString("title", "新しいタブ"),
                url = o.optString("url", "about:blank"),
                groupId = o.optLong("group_id", 1L),
                isProtected = o.optBoolean("is_protected", false),
                isIncognito = o.optBoolean("is_incognito", false),
                desktopMode = o.optBoolean("desktop_mode", false),
                scrollY = o.optInt("scroll_y", 0),
            )
        }
    }

    private fun parseClosedTabs(arr: JSONArray?): List<ClosedTabItem> {
        if (arr == null) return emptyList()
        return List(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            ClosedTabItem(
                title = o.optString("title", ""),
                url = o.optString("url", ""),
                groupId = o.optLong("group_id", 1L),
                closedAt = o.optLong("closed_at", 0L),
            )
        }
    }

    private fun parseBookmarks(arr: JSONArray?): List<BookmarkEntry> {
        if (arr == null) return emptyList()
        return List(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            BookmarkEntry(
                id = o.optLong("id"),
                title = o.optString("title", ""),
                url = o.optString("url", ""),
                folderId = o.optLong("folder_id", 1L),
            )
        }
    }

    private fun parseFolders(arr: JSONArray?): List<BookmarkFolderEntry> {
        if (arr == null) return emptyList()
        return List(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            BookmarkFolderEntry(
                id = o.optLong("id"),
                name = o.optString("name", "フォルダ"),
                parentId = if (o.isNull("parent_id")) null else o.optLong("parent_id"),
            )
        }
    }

    private fun parseHistory(arr: JSONArray?): List<HistoryItem> {
        if (arr == null) return emptyList()
        return List(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            HistoryItem(
                id = o.optLong("id"),
                title = o.optString("title", ""),
                url = o.optString("url", ""),
                visitedAt = o.optLong("visited_at", 0L),
                visitCount = o.optInt("visit_count", 1),
            )
        }
    }

    private fun parseSearchEngines(arr: JSONArray?): List<SearchEngineItem> {
        if (arr == null) return emptyList()
        return List(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            SearchEngineItem(
                id = o.optString("id"),
                name = o.optString("name"),
                templateUrl = o.optString("template_url"),
            )
        }
    }

    private fun parseSettings(o: JSONObject): AppSettingsState {
        val mapObj = o.optJSONObject("gesture_map") ?: JSONObject()
        val gMap = mutableMapOf<String, String>()
        val keys = mapObj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            gMap[k] = mapObj.optString(k, "none")
        }
        val toggleObj = o.optJSONObject("gesture_toggles") ?: JSONObject()
        val gToggles = mutableMapOf<String, Boolean>()
        val tKeys = toggleObj.keys()
        while (tKeys.hasNext()) {
            val k = tKeys.next()
            gToggles[k] = toggleObj.optBoolean(k, true)
        }
        return AppSettingsState(
            adblockEnabled = o.optBoolean("adblock_enabled", true),
            holdAndGoEnabled = o.optBoolean("hold_and_go_enabled", true),
            gestureEnabled = o.optBoolean("gesture_enabled", true),
            gesturePadVisible = o.optBoolean("gesture_pad_visible", true),
            gestureSensitivity = o.optDouble("gesture_sensitivity", 1.0).toFloat(),
            tabBarBottom = o.optBoolean("tab_bar_bottom", true),
            darkMode = o.optBoolean("dark_mode", true),
            maxActiveWebviews = o.optInt("max_active_webviews", 4),
            defaultSearchEngineId = o.optString("default_search_engine_id", "google"),
            homepageUrl = o.optString("homepage_url", "https://www.google.com/"),
            gestureMap = gMap,
            gestureToggles = gToggles,
        )
    }

    private fun parseStringList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        return List(arr.length()) { i -> arr.optString(i, "") }.filter { it.isNotEmpty() }
    }
}
