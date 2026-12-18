package com.shinsuke.sleipnir

import android.app.AlertDialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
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
            .setTitle("${snapshot.activeGroup()?.name ?: "タブ"} (${groupTabs.size})")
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
                val chosenColor = arrayOf(colors[0])
                AlertDialog.Builder(context)
                    .setTitle("グループ作成")
                    .setView(input)
                    .setSingleChoiceItems(arrayOf("シアン", "オレンジ", "グリーン", "パープル", "レッド"), 0) { _, w ->
                        chosenColor[0] = colors[w]
                    }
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
                onDelete(group.id)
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
                val box = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(32, 16, 32, 16)
                    addView(titleEt)
                    addView(urlEt)
                }
                val folderNames = snapshot.bookmarkFolders.map { it.name }.toTypedArray()
                val selFolder = longArrayOf(snapshot.bookmarkFolders.firstOrNull()?.id ?: 1L)
                AlertDialog.Builder(context)
                    .setTitle("ブックマーク追加")
                    .setView(box)
                    .setSingleChoiceItems(folderNames, 0) { _, w ->
                        selFolder[0] = snapshot.bookmarkFolders[w].id
                    }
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

    fun showGestureConfigDialog(
        context: Context,
        getSnapshot: () -> BrowserSnapshot,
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
            "reload" to "再読み込み",
            "scroll_top" to "ページ先頭へ",
            "scroll_bottom" to "ページ末尾へ",
            "new_tab" to "新しいタブ",
            "show_tab_list" to "タブ一覧",
            "toggle_desktop_mode" to "PC版表示切替",
            "find_in_page" to "ページ内検索",
            "focus_search" to "検索 / URL入力",
            "none" to "未割り当て",
        )

        val d = context.resources.displayMetrics.density
        val snapshot = getSnapshot()

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((16 * d).toInt(), (10 * d).toInt(), (16 * d).toInt(), (8 * d).toInt())
        }

        // Sensitivity slider (L-1: roundToInt)
        val curSens = snapshot.settings.gestureSensitivity
        val sensLabel = TextView(context).apply {
            text = "ジェスチャー感度: ${"%.1f".format(curSens)} (大きいほど短い動きで反応)"
            setPadding(0, (4 * d).toInt(), 0, (4 * d).toInt())
        }
        root.addView(sensLabel)
        val seek = SeekBar(context).apply {
            max = 21 // 0.4 .. 2.5 in 0.1 steps
            progress = ((curSens - 0.4f) * 10f).roundToInt().coerceIn(0, 21)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    val v = 0.4f + p * 0.1f
                    sensLabel.text = "ジェスチャー感度: ${"%.1f".format(v)} (大きいほど短い動きで反応)"
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    val v = 0.4f + progress * 0.1f
                    onSetSensitivity(v)
                }
            })
        }
        root.addView(seek)

        val drawBtn = Button(context).apply {
            text = "＋ ジェスチャーを描いて設定"
        }
        root.addView(drawBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = (8 * d).toInt(); bottomMargin = (8 * d).toInt() })

        val listContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        val scroll = ScrollView(context).apply {
            addView(listContainer)
        }
        root.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            (280 * d).toInt(),
        ))

        fun patternScopeNote(pat: String): String {
            return when {
                pat == "L" || pat == "R" -> " [画面端]"
                pat.all { it == 'U' || it == 'D' } -> " [専用モード]"
                else -> ""
            }
        }

        fun rebuildList() {
            listContainer.removeAllViews()
            val curSnap = getSnapshot()
            val knownPatterns = linkedSetOf(
                "DR", "DRU", "DRDR", "UR", "UL", "DL", "L", "R", "CIRCLE", "S", "UD", "DU",
            )
            knownPatterns.addAll(curSnap.settings.gestureMap.keys)
            val entries = knownPatterns.sorted().map { pat ->
                pat to (curSnap.settings.gestureMap[pat] ?: "none")
            }
            for ((pat, act) in entries) {
                val ja = actions.firstOrNull { it.first == act }?.second ?: act
                val note = patternScopeNote(pat)
                val rowBtn = Button(context).apply {
                    text = "${GestureOverlayView.formatPatternArrows(pat)} ($pat)$note  →  $ja"
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    isAllCaps = false
                    setOnClickListener {
                        val actNames = actions.map { it.second }.toTypedArray()
                        val curIdx = actions.indexOfFirst { it.first == act }.coerceAtLeast(0)
                        AlertDialog.Builder(context)
                            .setTitle("${GestureOverlayView.formatPatternArrows(pat)} ($pat)$note")
                            .setSingleChoiceItems(actNames, curIdx) { d2, aIdx ->
                                if (onSetMapping(pat, actions[aIdx].first)) {
                                    rebuildList()
                                    d2.dismiss()
                                }
                            }
                            .setNegativeButton("キャンセル", null)
                            .show()
                    }
                }
                listContainer.addView(rowBtn)
            }
        }

        rebuildList()

        drawBtn.setOnClickListener {
            showDrawGestureDialog(context, actions, getSnapshot) { pat, act ->
                val ok = onSetMapping(pat, act)
                if (ok) rebuildList()
                ok
            }
        }

        val parentDlg = AlertDialog.Builder(context)
            .setTitle("ジェスチャー設定")
            .setView(root)
            .setNeutralButton("割り当てを初期化", null)
            .setNegativeButton("閉じる", null)
            .create()

        // M-4: Override neutral button so dialog stays open and rebuilds list
        parentDlg.setOnShowListener {
            parentDlg.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                if (onResetDefaults()) {
                    rebuildList()
                    Toast.makeText(context, "ジェスチャー割り当てを初期化しました", Toast.LENGTH_SHORT).show()
                }
            }
        }
        parentDlg.show()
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
                    pat == "L" || pat == "R" -> "（通常時は画面端スワイプ / 専用モードで発動）"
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
                val chosenAction = actions[spinner.selectedItemPosition].first
                if (onSave(recordedPattern, chosenAction)) {
                    Toast.makeText(
                        context,
                        "登録しました: ${GestureOverlayView.formatPatternArrows(recordedPattern)} → ${actions[spinner.selectedItemPosition].second}",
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
                    // H-4: Use record-mode recognition so 'S' is recognized even if currently unassigned
                    val res = RustBridge.recognizeGestureForRecord(pointsDp.toFloatArray())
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
