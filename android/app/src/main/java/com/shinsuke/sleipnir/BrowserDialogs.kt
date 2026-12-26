package com.shinsuke.sleipnir

import android.app.AlertDialog
import android.content.Context
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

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
                val content = ScrollView(context).apply {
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

        val poolLabel = TextView(context).apply {
            text = "同時保持WebView数 (省メモリ): ${st.maxActiveWebviews}"
            setPadding(0, 18, 0, 4)
        }
        root.addView(poolLabel)
        val seek = SeekBar(context).apply {
            max = 6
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
}
