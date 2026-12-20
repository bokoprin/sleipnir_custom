package com.shinsuke.sleipnir

import android.app.AlertDialog
import android.app.Dialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.Build
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
import kotlin.math.roundToInt

object BrowserDialogs {

    fun showTabManagerDialog(
        context: Context,
        snapshot: BrowserSnapshot,
        onSelectTab: (Long) -> Unit,
        onCloseTab: (Long) -> Unit,
        onRestoreClosed: () -> Unit,
        onNewIncognito: () -> Unit,
        onCloseAllInGroup: (Long) -> Unit,
        onManageGroups: () -> Unit,
    ) {
        val groupTabs = snapshot.tabsInActiveGroup()
        val items = groupTabs.map { t ->
            val flags = buildString {
                if (t.id == snapshot.activeTab()?.id) append("▶ ")
                if (t.isProtected) append("🔒 ")
                if (t.isIncognito) append("🕶 ")
            }
            "$flags${t.title.ifBlank { t.url }}"
        }.toTypedArray()

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 16, 24, 8)
            addView(TextView(context).apply {
                text = "${snapshot.activeGroup()?.name ?: "タブ"} (${groupTabs.size})"
                textSize = 18f
                setPadding(12, 8, 12, 12)
            })
        }
        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        btnRow.addView(Button(context).apply {
            text = "グループ"
            setOnClickListener { onManageGroups() }
        })
        btnRow.addView(Button(context).apply {
            text = "シークレット"
            setOnClickListener { onNewIncognito() }
        })
        btnRow.addView(Button(context).apply {
            text = "復元(${snapshot.closedTabs.size})"
            setOnClickListener { onRestoreClosed() }
        })
        root.addView(btnRow)

        val dlg = AlertDialog.Builder(context)
            .setCustomTitle(root)
            .setItems(items) { _, idx ->
                val target = groupTabs[idx]
                if (target.id == snapshot.activeTab()?.id) {
                    AlertDialog.Builder(context)
                        .setTitle(target.title.take(40))
                        .setItems(arrayOf("このタブを閉じる")) { _, _ ->
                            onCloseTab(target.id)
                        }
                        .setNegativeButton("キャンセル", null)
                        .show()
                } else {
                    onSelectTab(target.id)
                }
            }
            .setNeutralButton("保護以外すべて閉じる") { _, _ ->
                onCloseAllInGroup(snapshot.activeGroupId)
            }
            .setNegativeButton("閉じる", null)
            .create()
        dlg.show()
    }

    fun showTabLongPressMenu(
        context: Context,
        tab: TabItem,
        groups: List<TabGroupItem>,
        onToggleProtect: (Long) -> Unit,
        onToggleDesktop: (Long) -> Unit,
        onDuplicate: (Long) -> Unit,
        onMoveGroup: (Long, Long) -> Unit,
        onCloseOthers: (Long) -> Unit,
        onCloseForce: (Long) -> Unit,
    ) {
        val options = arrayOf(
            if (tab.isProtected) "タブ保護を解除" else "タブを保護 🔒",
            if (tab.desktopMode) "モバイル版表示に戻す" else "PC版表示に切替 🖥",
            "タブを複製",
            "別のグループへ移動",
            "他のタブをすべて閉じる",
            "このタブを強制的に閉じる",
        )
        AlertDialog.Builder(context)
            .setTitle(tab.title.take(40))
            .setItems(options) { _, which ->
                when (which) {
                    0 -> onToggleProtect(tab.id)
                    1 -> onToggleDesktop(tab.id)
                    2 -> onDuplicate(tab.id)
                    3 -> {
                        val gNames = groups.map { it.name }.toTypedArray()
                        AlertDialog.Builder(context)
                            .setTitle("移動先グループ")
                            .setItems(gNames) { _, gIdx ->
                                onMoveGroup(tab.id, groups[gIdx].id)
                            }
                            .show()
                    }
                    4 -> onCloseOthers(tab.id)
                    5 -> onCloseForce(tab.id)
                }
            }
            .show()
    }

    fun showGroupManagerDialog(
        context: Context,
        snapshot: BrowserSnapshot,
        onSelectGroup: (Long) -> Unit,
        onCreateGroup: (String, String) -> Unit,
        onRenameGroup: (Long, String) -> Unit,
        onDeleteGroup: (Long) -> Unit,
    ) {
        val names = snapshot.groups.map { g ->
            val cnt = snapshot.tabs.count { it.groupId == g.id }
            val mark = if (g.id == snapshot.activeGroupId) "✓ " else ""
            "$mark${g.name} ($cnt)"
        }.toTypedArray()

        AlertDialog.Builder(context)
            .setTitle("タブグループ")
            .setItems(names) { _, idx ->
                val g = snapshot.groups[idx]
                if (g.id == snapshot.activeGroupId) {
                    showGroupEditDialog(context, g, onRenameGroup, onDeleteGroup)
                } else {
                    onSelectGroup(g.id)
                }
            }
            .setPositiveButton("新規グループ") { _, _ ->
                val input = EditText(context).apply { hint = "グループ名" }
                val colors = arrayOf("#00B0FF", "#FF6D00", "#00E676", "#E040FB", "#FF5252")
                val colorNames = arrayOf("シアン", "オレンジ", "グリーン", "パープル", "レッド")
                val chosenColor = arrayOf(colors[0])
                val radioGroup = android.widget.RadioGroup(context).apply {
                    orientation = android.widget.RadioGroup.VERTICAL
                    colorNames.forEachIndexed { i, label ->
                        addView(android.widget.RadioButton(context).apply {
                            id = View.generateViewId()
                            text = label
                            isChecked = i == 0
                            setOnClickListener { chosenColor[0] = colors[i] }
                        })
                    }
                }
                val content = android.widget.ScrollView(context).apply {
                    addView(LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(32, 16, 32, 8)
                        addView(input)
                        addView(radioGroup)
                    })
                }
                AlertDialog.Builder(context)
                    .setTitle("グループ作成")
                    .setView(content)
                    .setPositiveButton("作成") { _, _ ->
                        onCreateGroup(input.text.toString(), chosenColor[0])
                    }
                    .setNegativeButton("キャンセル", null)
                    .show()
            }
            .setNegativeButton("閉じる", null)
            .show()
    }

    private fun showGroupEditDialog(
        context: Context,
        group: TabGroupItem,
        onRename: (Long, String) -> Unit,
        onDelete: (Long) -> Unit,
    ) {
        val input = EditText(context).apply { setText(group.name) }
        AlertDialog.Builder(context)
            .setTitle("グループ編集: ${group.name}")
            .setView(input)
            .setPositiveButton("名前変更") { _, _ ->
                onRename(group.id, input.text.toString())
            }
            .setNeutralButton("グループ削除") { _, _ ->
                AlertDialog.Builder(context)
                    .setTitle("グループを削除")
                    .setMessage("グループ「${group.name}」を削除しますか？\n（保護タブ以外は閉じたタブから復元できます）")
                    .setPositiveButton("削除") { _, _ -> onDelete(group.id) }
                    .setNegativeButton("キャンセル", null)
                    .show()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    fun showBookmarksDialog(
        context: Context,
        snapshot: BrowserSnapshot,
        currentTitle: String,
        currentUrl: String,
        onOpenUrl: (String, Boolean) -> Unit,
        onAddBookmark: (String, String, Long) -> Unit,
        onRemoveBookmark: (Long) -> Unit,
        onCreateFolder: (String) -> Unit,
    ) {
        val items = snapshot.bookmarks
        val labels = items.map { b ->
            val folderName = snapshot.bookmarkFolders.firstOrNull { it.id == b.folderId }?.name ?: ""
            "[$folderName] ${b.title}\n${b.url}"
        }.toTypedArray()

        AlertDialog.Builder(context)
            .setTitle("ブックマーク (${items.size})")
            .setItems(labels) { _, idx ->
                val b = items[idx]
                AlertDialog.Builder(context)
                    .setTitle(b.title)
                    .setItems(arrayOf("現在のタブで開く", "バックグラウンドで開く", "削除")) { _, act ->
                        when (act) {
                            0 -> onOpenUrl(b.url, false)
                            1 -> onOpenUrl(b.url, true)
                            2 -> onRemoveBookmark(b.id)
                        }
                    }
                    .show()
            }
            .setPositiveButton("現在ページを追加") { _, _ ->
                val titleEt = EditText(context).apply { setText(currentTitle) }
                val urlEt = EditText(context).apply { setText(currentUrl) }
                val selFolder = longArrayOf(snapshot.bookmarkFolders.firstOrNull()?.id ?: 1L)
                val radioGroup = android.widget.RadioGroup(context).apply {
                    orientation = android.widget.RadioGroup.VERTICAL
                    snapshot.bookmarkFolders.forEachIndexed { i, folder ->
                        addView(android.widget.RadioButton(context).apply {
                            id = View.generateViewId()
                            text = folder.name
                            isChecked = i == 0
                            setOnClickListener { selFolder[0] = folder.id }
                        })
                    }
                }
                val content = android.widget.ScrollView(context).apply {
                    addView(LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(32, 16, 32, 16)
                        addView(titleEt)
                        addView(urlEt)
                        addView(TextView(context).apply {
                            text = "保存先フォルダ"
                            setPadding(0, 16, 0, 4)
                        })
                        addView(radioGroup)
                    })
                }
                AlertDialog.Builder(context)
                    .setTitle("ブックマーク追加")
                    .setView(content)
                    .setPositiveButton("保存") { _, _ ->
                        onAddBookmark(titleEt.text.toString(), urlEt.text.toString(), selFolder[0])
                    }
                    .setNegativeButton("キャンセル", null)
                    .show()
            }
            .setNeutralButton("フォルダ作成") { _, _ ->
                val et = EditText(context).apply { hint = "フォルダ名" }
                AlertDialog.Builder(context)
                    .setTitle("新規フォルダ")
                    .setView(et)
                    .setPositiveButton("作成") { _, _ -> onCreateFolder(et.text.toString()) }
                    .setNegativeButton("キャンセル", null)
                    .show()
            }
            .setNegativeButton("閉じる", null)
            .show()
    }

    fun showHistoryDialog(
        context: Context,
        history: List<HistoryItem>,
        onOpenUrl: (String) -> Unit,
        onClearHistory: () -> Unit,
    ) {
        val list = history.take(300)
        val labels = list.map { "${it.title}\n${it.url}" }.toTypedArray()
        AlertDialog.Builder(context)
            .setTitle("履歴 (${history.size})")
            .setItems(labels) { _, idx ->
                onOpenUrl(list[idx].url)
            }
            .setNeutralButton("すべて削除") { _, _ ->
                onClearHistory()
            }
            .setNegativeButton("閉じる", null)
            .show()
    }

    fun showSettingsDialog(
        context: Context,
        snapshot: BrowserSnapshot,
        currentHost: String,
        onDispatch: (String, Map<String, Any?>) -> Unit,
        onClearBrowserCache: () -> Unit,
        onExportBackup: () -> Unit,
        onImportBackup: (replace: Boolean) -> Unit,
        onImportBookmarksHtml: () -> Unit,
        onEditGestures: () -> Unit,
        onSelectSearchEngine: () -> Unit,
    ) {
        val st = snapshot.settings
        val scroll = ScrollView(context)
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 24, 36, 24)
        }
        scroll.addView(root)

        fun addSwitch(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
            val sw = Switch(context).apply {
                text = label
                isChecked = checked
                setPadding(0, 14, 0, 14)
                setOnCheckedChangeListener { _, isChecked -> onChange(isChecked) }
            }
            root.addView(sw)
        }

        addSwitch("広告ブロック (ブロック数: ${snapshot.adblockBlockedCount})", st.adblockEnabled) {
            onDispatch("update_settings", mapOf("adblock_enabled" to it))
        }
        if (currentHost.isNotBlank()) {
            val isWl = snapshot.adblockWhitelist.any { w ->
                currentHost == w || currentHost.endsWith(".$w")
            }
            addSwitch("このサイトで広告を許可 ($currentHost)", isWl) {
                onDispatch("toggle_whitelist_host", mapOf("host" to currentHost))
            }
        }
        addSwitch("Hold And Go (リンク長押しでBGタブ)", st.holdAndGoEnabled) {
            onDispatch("update_settings", mapOf("hold_and_go_enabled" to it))
        }
        addSwitch("タッチジェスチャー有効", st.gestureEnabled) {
            onDispatch("update_settings", mapOf("gesture_enabled" to it))
        }
        addSwitch("右下ジェスチャーパッド表示", st.gesturePadVisible) {
            onDispatch("update_settings", mapOf("gesture_pad_visible" to it))
        }
        addSwitch("タブバーを画面下部に配置", st.tabBarBottom) {
            onDispatch("update_settings", mapOf("tab_bar_bottom" to it))
        }
        addSwitch("ダークモード", st.darkMode) {
            onDispatch("update_settings", mapOf("dark_mode" to it))
        }

        // Pool size slider
        val poolLabel = TextView(context).apply {
            text = "同時保持WebView数 (省メモリ): ${st.maxActiveWebviews}"
            setPadding(0, 18, 0, 4)
        }
        root.addView(poolLabel)
        val seek = SeekBar(context).apply {
            max = 6 // 2..8
            progress = (st.maxActiveWebviews - 2).coerceIn(0, 6)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    poolLabel.text = "同時保持WebView数 (省メモリ): ${p + 2}"
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    onDispatch("update_settings", mapOf("max_active_webviews" to (progress + 2)))
                }
            })
        }
        root.addView(seek)

        fun addButton(title: String, onClick: () -> Unit) {
            root.addView(Button(context).apply {
                text = title
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setOnClickListener { onClick() }
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = 8 })
        }

        addButton("検索エンジン設定 (現在: ${snapshot.activeSearchEngine()?.name ?: "Google"})") {
            onSelectSearchEngine()
        }
        addButton("ジェスチャー割り当て設定") {
            onEditGestures()
        }
        addButton("カスタム広告ブロックドメイン追加") {
            val et = EditText(context).apply { hint = "例: ad.example.com" }
            AlertDialog.Builder(context)
                .setTitle("ブロックドメイン追加")
                .setView(et)
                .setPositiveButton("追加") { _, _ ->
                    onDispatch("add_adblock_domain", mapOf("domain" to et.text.toString()))
                }
                .setNegativeButton("キャンセル", null)
                .show()
        }
        addButton("本家Sleipnir等: HTMLブックマーク取込") {
            onImportBookmarksHtml()
        }
        addButton("スマホ移行: バックアップ書き出し (JSON)") {
            onExportBackup()
        }
        addButton("スマホ移行: バックアップ読み込み (JSON)") {
            val replaceCheck = CheckBox(context).apply {
                text = "現在のデータを置換する (OFF=マージ)"
            }
            AlertDialog.Builder(context)
                .setTitle("バックアップ読み込み方法")
                .setView(replaceCheck)
                .setPositiveButton("ファイルを選択") { _, _ ->
                    onImportBackup(replaceCheck.isChecked)
                }
                .setNegativeButton("キャンセル", null)
                .show()
        }
        addButton("WebView キャッシュ・Cookie クリア") {
            onClearBrowserCache()
            Toast.makeText(context, "キャッシュとCookieを削除しました", Toast.LENGTH_SHORT).show()
        }

        AlertDialog.Builder(context)
            .setTitle("Sleipnir Lite 設定")
            .setView(scroll)
            .setPositiveButton("閉じる", null)
            .show()
    }

    fun showSearchEngineDialog(
        context: Context,
        snapshot: BrowserSnapshot,
        onSelect: (String) -> Unit,
        onAddCustom: (String, String, String) -> Unit,
    ) {
        val engines = snapshot.searchEngines
        val names = engines.map { it.name }.toTypedArray()
        val curIdx = engines.indexOfFirst { it.id == snapshot.settings.defaultSearchEngineId }.coerceAtLeast(0)
        AlertDialog.Builder(context)
            .setTitle("検索エンジン")
            .setSingleChoiceItems(names, curIdx) { d, w ->
                onSelect(engines[w].id)
                d.dismiss()
            }
            .setPositiveButton("カスタム追加") { _, _ ->
                val nameEt = EditText(context).apply { hint = "名前 (例: Startpage)" }
                val tmplEt = EditText(context).apply {
                    hint = "URL (%s が検索語)"
                    inputType = InputType.TYPE_TEXT_VARIATION_URI
                }
                val box = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(32, 16, 32, 16)
                    addView(nameEt)
                    addView(tmplEt)
                }
                AlertDialog.Builder(context)
                    .setTitle("検索エンジン追加")
                    .setView(box)
                    .setPositiveButton("追加") { _, _ ->
                        val n = nameEt.text.toString().trim()
                        val u = tmplEt.text.toString().trim()
                        if (n.isNotEmpty() && u.isNotEmpty()) {
                            onAddCustom("custom_${System.currentTimeMillis()}", n, u)
                        }
                    }
                    .setNegativeButton("キャンセル", null)
                    .show()
            }
            .setNegativeButton("閉じる", null)
            .show()
    }

    private data class SleipnirGestureItem(
        val key: String,
        val title: String,
        val subtitle: String,
        val patterns: List<String>,
    )

    private val OFFICIAL_12_GESTURES = listOf(
        SleipnirGestureItem("swipe_tab", "左右スワイプ", "TouchPaging (タブの切り替え)", listOf("L", "R")),
        SleipnirGestureItem("edge_continuous_tab", "画面外から左右スワイプ", "タブを連続して切り替え", emptyList()),
        SleipnirGestureItem("back_forward", "上→左／上→右", "戻る／進む", listOf("UL", "UR")),
        SleipnirGestureItem("close_tab", "L字 (下→右)", "タブを閉じる", listOf("DR")),
        SleipnirGestureItem("close_all_tabs", "L字を2回", "すべてのタブを閉じる", listOf("DRDR")),
        SleipnirGestureItem("restore_tab", "U字", "閉じたタブを復元", listOf("DRU")),
        SleipnirGestureItem("new_tab", "逆L字 (下→左)", "新規タブ", listOf("DL")),
        SleipnirGestureItem("reload", "時計回りの円", "ページを更新", listOf("CIRCLE")),
        SleipnirGestureItem("reload_group", "時計回りの円を2周", "タブグループごと更新", listOf("CIRCLE2")),
        SleipnirGestureItem("open_bookmarks", "上→下で画面外まで", "ブックマーク画面を開く", listOf("UD_BOTTOM")),
        SleipnirGestureItem("focus_search", "ジグザグのS字", "検索", listOf("S")),
        SleipnirGestureItem("toggle_fullscreen", "左下／右上の角から対角線", "全画面／全画面を解除", listOf("DIAG_TR", "DIAG_BL")),
    )

    private val OFFICIAL_PATTERN_SET = OFFICIAL_12_GESTURES.flatMap { it.patterns }.toSet()

    fun showGestureConfigDialog(
        context: Context,
        getSnapshot: () -> BrowserSnapshot,
        onSetToggle: (String, Boolean) -> Boolean,
        onSetMapping: (String, String) -> Boolean,
        onSetSensitivity: (Float) -> Boolean,
        onResetDefaults: () -> Boolean,
    ) {
        val actions = listOf(
            "close_tab" to "タブを閉じる",
            "close_all_tabs" to "すべてのタブを閉じる",
            "restore_closed_tab" to "閉じたタブを復元",
            "next_tab" to "次のタブ",
            "prev_tab" to "前のタブ",
            "go_back" to "戻る",
            "go_forward" to "進む",
            "reload" to "ページを更新",
            "reload_group" to "タブグループごと更新",
            "open_bookmarks" to "ブックマーク画面を開く",
            "enter_fullscreen" to "全画面表示",
            "exit_fullscreen" to "全画面を解除",
            "scroll_top" to "ページ先頭へ",
            "scroll_bottom" to "ページ末尾へ",
            "new_tab" to "新規タブ",
            "show_tab_list" to "タブ一覧",
            "toggle_desktop_mode" to "PC版表示切替",
            "find_in_page" to "ページ内検索",
            "focus_search" to "検索",
            "none" to "未割り当て",
        )

        val d = context.resources.displayMetrics.density
        val dlg = Dialog(context, android.R.style.Theme_DeviceDefault_NoActionBar)
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#14171A"))
        }

        root.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val sys = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(sys.left, sys.top, sys.right, sys.bottom)
            } else {
                @Suppress("DEPRECATION")
                v.setPadding(
                    insets.systemWindowInsetLeft,
                    insets.systemWindowInsetTop,
                    insets.systemWindowInsetRight,
                    insets.systemWindowInsetBottom,
                )
            }
            insets
        }

        // Sleipnir-style top toolbar (← | ジェスチャ設定 | 初期化)
        val toolbar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#1C2024"))
            setPadding((6 * d).toInt(), (10 * d).toInt(), (10 * d).toInt(), (10 * d).toInt())
        }
        val backBtn = TextView(context).apply {
            text = "←"
            textSize = 22f
            setTextColor(Color.WHITE)
            setPadding((12 * d).toInt(), (4 * d).toInt(), (14 * d).toInt(), (4 * d).toInt())
            setOnClickListener { dlg.dismiss() }
        }
        val titleTv = TextView(context).apply {
            text = "ジェスチャ設定"
            textSize = 19f
            setTextColor(Color.WHITE)
        }
        val resetTv = TextView(context).apply {
            text = "初期化"
            textSize = 14f
            setTextColor(Color.parseColor("#29B6F6"))
            setPadding((12 * d).toInt(), (6 * d).toInt(), (8 * d).toInt(), (6 * d).toInt())
        }
        toolbar.addView(backBtn)
        toolbar.addView(titleTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        toolbar.addView(resetTv)
        root.addView(toolbar)

        val scroll = ScrollView(context)
        val listContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(listContainer)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        fun actionLabel(actionKey: String): String =
            actions.firstOrNull { it.first == actionKey }?.second ?: actionKey

        fun formatDynamicSubtitle(item: SleipnirGestureItem, snap: BrowserSnapshot): String {
            if (item.patterns.isEmpty()) return item.subtitle
            val mapped = item.patterns.map { pat ->
                actionLabel(snap.settings.gestureMap[pat] ?: "none")
            }
            return mapped.joinToString("／") + "  (タップで変更)"
        }

        fun showActionPicker(pat: String, title: String, onDone: () -> Unit) {
            val curAct = getSnapshot().settings.gestureMap[pat] ?: "none"
            val actNames = actions.map { it.second }.toTypedArray()
            val curIdx = actions.indexOfFirst { it.first == curAct }.coerceAtLeast(0)
            AlertDialog.Builder(context)
                .setTitle(title)
                .setSingleChoiceItems(actNames, curIdx) { d2, aIdx ->
                    if (onSetMapping(pat, actions[aIdx].first)) {
                        onDone()
                        d2.dismiss()
                    }
                }
                .setNegativeButton("キャンセル", null)
                .show()
        }

        fun patternShortName(pat: String): String = when (pat) {
            "L" -> "左スワイプ (L)"
            "R" -> "右スワイプ (R)"
            "UL" -> "上→左 (UL)"
            "UR" -> "上→右 (UR)"
            "DIAG_TR" -> "左下角→右上 (対角線)"
            "DIAG_BL" -> "右上角→左下 (対角線)"
            else -> "${GestureOverlayView.formatPatternArrows(pat)} ($pat)"
        }

        fun rebuildScreen() {
            listContainer.removeAllViews()
            val curSnap = getSnapshot()

            for (item in OFFICIAL_12_GESTURES) {
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding((16 * d).toInt(), (12 * d).toInt(), (16 * d).toInt(), (12 * d).toInt())
                }
                val clickArea = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        when (item.patterns.size) {
                            0 -> Toast.makeText(context, "連続タブ切替専用です（右のスイッチでON/OFF）", Toast.LENGTH_SHORT).show()
                            1 -> {
                                val pat = item.patterns[0]
                                showActionPicker(pat, item.title) { rebuildScreen() }
                            }
                            else -> {
                                val labels = item.patterns.map { pat ->
                                    "${patternShortName(pat)}: ${actionLabel(getSnapshot().settings.gestureMap[pat] ?: "none")}"
                                }.toTypedArray()
                                AlertDialog.Builder(context)
                                    .setTitle("${item.title} - 変更する動作を選択")
                                    .setItems(labels) { _, idx ->
                                        val pat = item.patterns[idx]
                                        showActionPicker(pat, patternShortName(pat)) { rebuildScreen() }
                                    }
                                    .setNegativeButton("キャンセル", null)
                                    .show()
                            }
                        }
                    }
                }
                val iconView = GestureGuideIconView(context, item.key)
                clickArea.addView(iconView, LinearLayout.LayoutParams((54 * d).toInt(), (54 * d).toInt()).apply {
                    marginEnd = (16 * d).toInt()
                })

                val textCol = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                }
                val tView = TextView(context).apply {
                    text = item.title
                    textSize = 16f
                    setTextColor(Color.parseColor("#E6EAEE"))
                }
                val subView = TextView(context).apply {
                    text = formatDynamicSubtitle(item, curSnap)
                    textSize = 13f
                    setTextColor(Color.parseColor("#8D969E"))
                }
                textCol.addView(tView)
                textCol.addView(subView)
                clickArea.addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                row.addView(clickArea, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

                val isChecked = curSnap.settings.gestureToggles[item.key] ?: true
                var suppressToggle = false
                val sw = Switch(context).apply {
                    this.isChecked = isChecked
                    setOnCheckedChangeListener { buttonView, checked ->
                        if (suppressToggle) return@setOnCheckedChangeListener
                        if (!onSetToggle(item.key, checked)) {
                            suppressToggle = true
                            buttonView.isChecked = !checked
                            suppressToggle = false
                        }
                    }
                }
                row.addView(sw)
                listContainer.addView(row)

                val divider = View(context).apply {
                    setBackgroundColor(Color.parseColor("#24292E"))
                }
                listContainer.addView(divider, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (1 * d).toInt().coerceAtLeast(1)))
            }

            // Custom patterns registered by the user (outside the official 12 gestures)
            val customEntries = curSnap.settings.gestureMap.entries
                .filter { !OFFICIAL_PATTERN_SET.contains(it.key) }
                .sortedBy { it.key }
            if (customEntries.isNotEmpty()) {
                val header = TextView(context).apply {
                    text = "カスタムジェスチャ（タップで変更／未割り当てで削除）"
                    textSize = 12.5f
                    setTextColor(Color.parseColor("#29B6F6"))
                    setPadding((16 * d).toInt(), (14 * d).toInt(), (16 * d).toInt(), (6 * d).toInt())
                }
                listContainer.addView(header)
                for ((pat, act) in customEntries) {
                    val cRow = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding((16 * d).toInt(), (10 * d).toInt(), (16 * d).toInt(), (10 * d).toInt())
                        isClickable = true
                        setOnClickListener {
                            showActionPicker(pat, "${GestureOverlayView.formatPatternArrows(pat)} ($pat)") {
                                rebuildScreen()
                            }
                        }
                    }
                    val pTv = TextView(context).apply {
                        text = "${GestureOverlayView.formatPatternArrows(pat)} ($pat)"
                        textSize = 15f
                        setTextColor(Color.parseColor("#E6EAEE"))
                    }
                    val aTv = TextView(context).apply {
                        text = actionLabel(act)
                        textSize = 13.5f
                        setTextColor(Color.parseColor("#8D969E"))
                        setPadding(0, 0, (12 * d).toInt(), 0)
                    }
                    val delBtn = TextView(context).apply {
                        text = "削除"
                        textSize = 13f
                        setTextColor(Color.parseColor("#FF7070"))
                        setPadding((8 * d).toInt(), (4 * d).toInt(), (4 * d).toInt(), (4 * d).toInt())
                        setOnClickListener {
                            if (onSetMapping(pat, "none")) {
                                rebuildScreen()
                            }
                        }
                    }
                    cRow.addView(pTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    cRow.addView(aTv)
                    cRow.addView(delBtn)
                    listContainer.addView(cRow)

                    val div = View(context).apply { setBackgroundColor(Color.parseColor("#24292E")) }
                    listContainer.addView(div, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (1 * d).toInt().coerceAtLeast(1)))
                }
            }

            // Sensitivity + custom draw section at bottom
            val footer = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding((16 * d).toInt(), (14 * d).toInt(), (16 * d).toInt(), (20 * d).toInt())
            }
            var lastSavedSens = curSnap.settings.gestureSensitivity
            val sensLabel = TextView(context).apply {
                text = String.format(Locale.US, "ジェスチャー感度: %.1f", lastSavedSens)
                setTextColor(Color.parseColor("#B0B8C0"))
                textSize = 13.5f
            }
            footer.addView(sensLabel)
            val seek = SeekBar(context).apply {
                max = 21
                progress = ((lastSavedSens - 0.4f) * 10f).roundToInt().coerceIn(0, 21)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                        sensLabel.text = String.format(Locale.US, "ジェスチャー感度: %.1f", 0.4f + p * 0.1f)
                    }
                    override fun onStartTrackingTouch(sb: SeekBar?) {}
                    override fun onStopTrackingTouch(sb: SeekBar?) {
                        val nextSens = 0.4f + progress * 0.1f
                        if (onSetSensitivity(nextSens)) {
                            lastSavedSens = nextSens
                        } else {
                            progress = ((lastSavedSens - 0.4f) * 10f).roundToInt().coerceIn(0, 21)
                            sensLabel.text = String.format(Locale.US, "ジェスチャー感度: %.1f", lastSavedSens)
                        }
                    }
                })
            }
            footer.addView(seek)

            val drawBtn = Button(context).apply {
                text = "＋ 手描きでカスタム割り当てを追加"
                setOnClickListener {
                    showDrawGestureDialog(context, actions, getSnapshot) { pat, act ->
                        val ok = onSetMapping(pat, act)
                        if (ok) rebuildScreen()
                        ok
                    }
                }
            }
            footer.addView(drawBtn, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = (10 * d).toInt() })

            listContainer.addView(footer)
        }

        resetTv.setOnClickListener {
            AlertDialog.Builder(context)
                .setTitle("ジェスチャ設定を初期化")
                .setMessage("すべてのジェスチャー割り当て・ON/OFF・感度を初期設定に戻しますか？")
                .setPositiveButton("初期化する") { _, _ ->
                    if (onResetDefaults()) {
                        rebuildScreen()
                        Toast.makeText(context, "ジェスチャ設定を初期化しました", Toast.LENGTH_SHORT).show()
                    }
                }
                .setNegativeButton("キャンセル", null)
                .show()
        }

        rebuildScreen()
        dlg.setContentView(root)
        dlg.show()
    }

    private class GestureGuideIconView(
        context: Context,
        private val key: String,
    ) : View(context) {
        private val d = resources.displayMetrics.density
        private val cyan = Color.parseColor("#29B6F6")
        private val grayBar = Color.parseColor("#54606A")

        private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = cyan
            style = Paint.Style.STROKE
            strokeWidth = 3.2f * d
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = cyan
            style = Paint.Style.FILL
        }
        private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = grayBar
            style = Paint.Style.STROKE
            strokeWidth = 2.4f * d
        }
        private val path = Path()
        private val oval = RectF()

        private fun arrowHead(canvas: Canvas, tx: Float, ty: Float, fromX: Float, fromY: Float) {
            val ang = Math.atan2((ty - fromY).toDouble(), (tx - fromX).toDouble())
            val len = 6.5f * d
            for (delta in listOf(2.45, -2.45)) {
                val ax = tx + (len * Math.cos(ang + delta)).toFloat()
                val ay = ty + (len * Math.sin(ang + delta)).toFloat()
                canvas.drawLine(tx, ty, ax, ay, linePaint)
            }
        }

        private fun startDot(canvas: Canvas, x: Float, y: Float) {
            canvas.drawCircle(x, y, 3.6f * d, dotPaint)
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val m = 9f * d
            when (key) {
                "swipe_tab" -> {
                    startDot(canvas, m, h * 0.36f)
                    canvas.drawLine(m, h * 0.36f, w - m, h * 0.28f, linePaint)
                    arrowHead(canvas, w - m, h * 0.28f, m, h * 0.36f)

                    startDot(canvas, w - m, h * 0.64f)
                    canvas.drawLine(w - m, h * 0.64f, m, h * 0.72f, linePaint)
                    arrowHead(canvas, m, h * 0.72f, w - m, h * 0.64f)
                }
                "edge_continuous_tab" -> {
                    canvas.drawLine(m + 7f * d, m * 0.7f, m + 7f * d, h - m * 0.7f, barPaint)
                    canvas.drawLine(w - m - 7f * d, m * 0.7f, w - m - 7f * d, h - m * 0.7f, barPaint)
                    startDot(canvas, m * 0.5f, h * 0.34f)
                    canvas.drawLine(m * 0.5f, h * 0.34f, w - m, h * 0.28f, linePaint)
                    arrowHead(canvas, w - m, h * 0.28f, m * 0.5f, h * 0.34f)

                    startDot(canvas, w - m * 0.5f, h * 0.68f)
                    canvas.drawLine(w - m * 0.5f, h * 0.68f, m, h * 0.74f, linePaint)
                    arrowHead(canvas, m, h * 0.74f, w - m * 0.5f, h * 0.68f)
                }
                "back_forward" -> {
                    val cx = w * 0.5f
                    startDot(canvas, cx, h - m)
                    canvas.drawLine(cx, h - m, cx, h * 0.32f, linePaint)
                    canvas.drawLine(cx, h * 0.32f, m, h * 0.32f, linePaint)
                    arrowHead(canvas, m, h * 0.32f, cx, h * 0.32f)
                    canvas.drawLine(cx, h * 0.32f, w - m, h * 0.32f, linePaint)
                    arrowHead(canvas, w - m, h * 0.32f, cx, h * 0.32f)
                }
                "close_tab" -> {
                    startDot(canvas, m * 1.4f, m)
                    path.reset()
                    path.moveTo(m * 1.4f, m)
                    path.lineTo(m * 1.4f, h - m * 1.3f)
                    path.lineTo(w - m, h - m * 1.3f)
                    canvas.drawPath(path, linePaint)
                    arrowHead(canvas, w - m, h - m * 1.3f, m * 1.4f, h - m * 1.3f)
                }
                "close_all_tabs" -> {
                    startDot(canvas, m, m * 0.9f)
                    val mx = w * 0.5f
                    val my = h * 0.48f
                    path.reset()
                    path.moveTo(m, m * 0.9f)
                    path.lineTo(m, my)
                    path.lineTo(mx, my)
                    path.lineTo(mx, h - m)
                    path.lineTo(w - m, h - m)
                    canvas.drawPath(path, linePaint)
                    arrowHead(canvas, w - m, h - m, mx, h - m)
                }
                "restore_tab" -> {
                    startDot(canvas, m * 1.4f, m * 1.2f)
                    path.reset()
                    path.moveTo(m * 1.4f, m * 1.2f)
                    path.lineTo(m * 1.4f, h - m * 1.2f)
                    path.lineTo(w - m * 1.4f, h - m * 1.2f)
                    path.lineTo(w - m * 1.4f, m * 1.2f)
                    canvas.drawPath(path, linePaint)
                    arrowHead(canvas, w - m * 1.4f, m * 1.2f, w - m * 1.4f, h - m * 1.2f)
                }
                "new_tab" -> {
                    startDot(canvas, w - m * 1.4f, m)
                    path.reset()
                    path.moveTo(w - m * 1.4f, m)
                    path.lineTo(w - m * 1.4f, h - m * 1.3f)
                    path.lineTo(m, h - m * 1.3f)
                    canvas.drawPath(path, linePaint)
                    arrowHead(canvas, m, h - m * 1.3f, w - m * 1.4f, h - m * 1.3f)
                }
                "reload" -> {
                    val r = (w - m * 2.2f) * 0.5f
                    val cx = w * 0.5f
                    val cy = h * 0.52f
                    oval.set(cx - r, cy - r, cx + r, cy + r)
                    canvas.drawArc(oval, -65f, 300f, false, linePaint)
                    startDot(canvas, cx + r * 0.42f, cy - r * 0.90f)
                    arrowHead(canvas, cx - r * 0.5f, cy - r * 0.85f, cx - r * 0.9f, cy - r * 0.3f)
                }
                "reload_group" -> {
                    val cx = w * 0.5f
                    val cy = h * 0.54f
                    val rOuter = (w - m * 2f) * 0.5f
                    val rInner = rOuter * 0.54f
                    oval.set(cx - rOuter, cy - rOuter, cx + rOuter, cy + rOuter)
                    canvas.drawArc(oval, -85f, 310f, false, linePaint)
                    oval.set(cx - rInner, cy - rInner, cx + rInner, cy + rInner)
                    canvas.drawArc(oval, -80f, 300f, false, linePaint)
                    startDot(canvas, cx, cy)
                    arrowHead(canvas, cx - rOuter * 0.3f, cy - rOuter * 0.94f, cx - rOuter * 0.8f, cy - rOuter * 0.5f)
                }
                "open_bookmarks" -> {
                    canvas.drawLine(m * 0.7f, h - m * 1.2f, w - m * 0.7f, h - m * 1.2f, barPaint)
                    startDot(canvas, m * 1.6f, h * 0.56f)
                    path.reset()
                    path.moveTo(m * 1.6f, h * 0.56f)
                    path.lineTo(w * 0.46f, m * 1.1f)
                    path.lineTo(w * 0.66f, h - m * 0.7f)
                    canvas.drawPath(path, linePaint)
                    arrowHead(canvas, w * 0.66f, h - m * 0.7f, w * 0.46f, m * 1.1f)
                }
                "focus_search" -> {
                    startDot(canvas, w * 0.68f, m * 1.0f)
                    path.reset()
                    path.moveTo(w * 0.68f, m * 1.0f)
                    path.lineTo(m * 1.3f, h * 0.44f)
                    path.lineTo(w - m * 1.3f, h * 0.56f)
                    path.lineTo(w * 0.34f, h - m * 1.0f)
                    canvas.drawPath(path, linePaint)
                    arrowHead(canvas, w * 0.34f, h - m * 1.0f, w - m * 1.3f, h * 0.56f)
                }
                "toggle_fullscreen" -> {
                    startDot(canvas, m * 1.1f, h - m * 1.1f)
                    canvas.drawLine(m * 1.1f, h - m * 1.1f, w - m * 1.1f, m * 1.1f, linePaint)
                    arrowHead(canvas, w - m * 1.1f, m * 1.1f, m * 1.1f, h - m * 1.1f)
                    arrowHead(canvas, m * 1.1f, h - m * 1.1f, w - m * 1.1f, m * 1.1f)
                }
            }
        }
    }

    private fun showDrawGestureDialog(
        context: Context,
        actions: List<Pair<String, String>>,
        getSnapshot: () -> BrowserSnapshot,
        onSave: (pattern: String, action: String) -> Boolean,
    ) {
        val d = context.resources.displayMetrics.density
        var recordedPattern = ""

        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding((16 * d).toInt(), (12 * d).toInt(), (16 * d).toInt(), (8 * d).toInt())
        }

        val statusTv = TextView(context).apply {
            text = "下の枠内に好きなジェスチャーを指で描いてください"
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, (8 * d).toInt())
        }
        box.addView(statusTv)

        val actionLabel = TextView(context).apply {
            text = "割り当てる動作:"
            setPadding(0, (10 * d).toInt(), 0, (4 * d).toInt())
        }
        val spinner = Spinner(context).apply {
            adapter = ArrayAdapter(
                context,
                android.R.layout.simple_spinner_dropdown_item,
                actions.map { it.second },
            )
            // M-8: Default to "none" until a pattern is recognized
            setSelection(actions.indexOfFirst { it.first == "none" }.coerceAtLeast(0))
        }

        lateinit var dlg: AlertDialog

        val pad = GestureRecorderView(context) { pat, label, overflow ->
            recordedPattern = pat
            val registerBtn = dlg.getButton(AlertDialog.BUTTON_POSITIVE)
            registerBtn?.isEnabled = pat.isNotEmpty()

            if (overflow) {
                statusTv.text = "軌跡が長すぎます。もう一度短く描いてください"
            } else if (pat.isNotEmpty()) {
                val scopeHint = when {
                    pat == "L" || pat == "R" -> "（画面どこでも水平スワイプ / 端保持で連続切替）"
                    pat.all { it == 'U' || it == 'D' } -> "（専用ジェスチャーモード限定で発動）"
                    else -> "（画面どこでも発動可能）"
                }
                statusTv.text = "認識: ${GestureOverlayView.formatPatternArrows(pat)} ($pat) $scopeHint\n現在の割り当て: $label"
                // M-8: Pre-select current action for this pattern (or "none")
                val curAct = getSnapshot().settings.gestureMap[pat] ?: "none"
                val selIdx = actions.indexOfFirst { it.first == curAct }.coerceAtLeast(0)
                spinner.setSelection(selIdx)
            } else {
                statusTv.text = "認識できませんでした。もう少し大きくはっきり描いてください"
            }
        }
        val padSize = (220 * d).toInt()
        box.addView(pad, LinearLayout.LayoutParams(padSize, padSize))
        box.addView(actionLabel, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ))
        box.addView(spinner, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ))

        dlg = AlertDialog.Builder(context)
            .setTitle("ジェスチャーを描いて登録")
            .setView(box)
            .setPositiveButton("登録", null)
            .setNegativeButton("キャンセル", null)
            .create()

        dlg.setOnShowListener {
            val posBtn = dlg.getButton(AlertDialog.BUTTON_POSITIVE)
            posBtn.isEnabled = false
            posBtn.setOnClickListener {
                if (recordedPattern.isEmpty()) {
                    Toast.makeText(context, "先に枠内へジェスチャーを描いてください", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val chosen = actions.getOrNull(spinner.selectedItemPosition) ?: return@setOnClickListener
                if (onSave(recordedPattern, chosen.first)) {
                    Toast.makeText(
                        context,
                        "登録しました: ${GestureOverlayView.formatPatternArrows(recordedPattern)} → ${chosen.second}",
                        Toast.LENGTH_SHORT,
                    ).show()
                    dlg.dismiss()
                }
            }
        }
        dlg.show()
    }

    private class GestureRecorderView(
        context: Context,
        private val onRecognized: (pattern: String, currentLabel: String, overflow: Boolean) -> Unit,
    ) : View(context) {

        private val d = resources.displayMetrics.density
        private val minSampleSq = (6f * d) * (6f * d)
        private val path = Path()
        private val pointsDp = ArrayList<Float>(128)
        private var activePointerId = MotionEvent.INVALID_POINTER_ID
        private var aborted = false
        private var overflowed = false
        private var lastX = 0f
        private var lastY = 0f

        private val bgPaint = Paint().apply {
            color = Color.parseColor("#22262C")
            style = Paint.Style.FILL
        }
        private val borderPaint = Paint().apply {
            color = Color.parseColor("#00B0FF")
            style = Paint.Style.STROKE
            strokeWidth = 2f * d
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#00E5FF")
            style = Paint.Style.STROKE
            strokeWidth = 5f * d
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

        override fun onDraw(canvas: Canvas) {
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)
            canvas.drawRect(1f * d, 1f * d, width - 1f * d, height - 1f * d, borderPaint)
            canvas.drawPath(path, strokePaint)
        }

        private fun clearRecorder(notifyReset: Boolean) {
            path.reset()
            pointsDp.clear()
            invalidate()
            if (notifyReset) {
                onRecognized("", "未割り当て", false)
            }
        }

        private fun addSample(x: Float, y: Float) {
            val dx = x - lastX
            val dy = y - lastY
            if (dx * dx + dy * dy < minSampleSq) return
            if (pointsDp.size >= 512) {
                overflowed = true
                return
            }
            path.lineTo(x, y)
            lastX = x
            lastY = y
            pointsDp.add(x / d)
            pointsDp.add(y / d)
        }

        override fun onTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    activePointerId = ev.getPointerId(0)
                    aborted = false
                    overflowed = false
                    clearRecorder(notifyReset = true)
                    lastX = ev.x
                    lastY = ev.y
                    path.moveTo(lastX, lastY)
                    pointsDp.add(lastX / d)
                    pointsDp.add(lastY / d)
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    aborted = true
                    clearRecorder(notifyReset = true)
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (aborted || overflowed) return true
                    val idx = ev.findPointerIndex(activePointerId)
                    if (idx < 0) return true
                    addSample(ev.getX(idx), ev.getY(idx))
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    val allReleased = ev.pointerCount <= 1
                    if (aborted) {
                        if (allReleased) aborted = false
                        activePointerId = MotionEvent.INVALID_POINTER_ID
                        clearRecorder(notifyReset = true)
                        return true
                    }
                    val idx = ev.findPointerIndex(activePointerId)
                    if (idx >= 0 && !overflowed) {
                        addSample(ev.getX(idx), ev.getY(idx))
                    }
                    if (overflowed) {
                        overflowed = false
                        activePointerId = MotionEvent.INVALID_POINTER_ID
                        clearRecorder(notifyReset = false)
                        onRecognized("", "未割り当て", true)
                        return true
                    }
                    // H-7: Pass actual recorder pad size in dp so diagonal and UD_BOTTOM work in recorder
                    val wDp = if (width > 0) width / d else 220f
                    val hDp = if (height > 0) height / d else 220f
                    val res = RustBridge.recognizeGestureForRecord(pointsDp.toFloatArray(), wDp, hDp)
                    onRecognized(res.pattern, res.label, false)
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    aborted = false
                    overflowed = false
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                    clearRecorder(notifyReset = true)
                    return true
                }
            }
            return super.onTouchEvent(ev)
        }
    }
}
