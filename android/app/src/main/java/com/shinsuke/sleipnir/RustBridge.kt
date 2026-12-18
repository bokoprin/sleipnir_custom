package com.shinsuke.sleipnir

import org.json.JSONArray
import org.json.JSONObject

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

    @JvmStatic
    external fun nativeInit(storagePath: String): String?

    @JvmStatic
    external fun nativeDispatch(commandJson: String): String?

    @JvmStatic
    external fun nativeDispatchLite(commandJson: String): String?

    @JvmStatic
    external fun nativeShouldBlockUrl(url: String, pageHost: String): Boolean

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

    fun init(storagePath: String): DispatchOutcome = parseResponse(nativeInit(storagePath))

    fun dispatch(cmd: String, params: Map<String, Any?> = emptyMap()): DispatchOutcome {
        val obj = buildCmdJson(cmd, params)
        return parseResponse(nativeDispatch(obj.toString()))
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
