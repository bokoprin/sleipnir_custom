package com.shinsuke.sleipnir

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast

/**
 * Shared 3x3 grid icon matching official Sleipnir Mobile bottom-left menu button.
 */
class SleipnirGridIconView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#9DA3AC")
        style = Paint.Style.FILL
    }

    fun setIconColor(c: Int) {
        paint.color = c
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val cell = 4.6f * density
        val gap = 2.2f * density
        val total = cell * 3 + gap * 2
        val startX = (width - total) / 2f
        val startY = (height - total) / 2f
        for (r in 0..2) {
            for (c in 0..2) {
                val l = startX + c * (cell + gap)
                val t = startY + r * (cell + gap)
                canvas.drawRect(l, t, l + cell, t + cell, paint)
            }
        }
    }
}

/**
 * Shared fullscreen / maximize icon matching official Sleipnir Mobile (rounded square with corner marks).
 */
class SleipnirFullscreenIconView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val rect = RectF()
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#9DA3AC")
        style = Paint.Style.FILL
    }
    private val cutoutPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2B2B2B")
        style = Paint.Style.STROKE
        strokeWidth = 2.0f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()
    var exitMode: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    fun setIconColor(c: Int, bgColor: Int = Color.parseColor("#2B2B2B")) {
        fillPaint.color = c
        cutoutPaint.color = bgColor
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val size = 20f * density
        val l = (width - size) / 2f
        val t = (height - size) / 2f
        val r = l + size
        val b = t + size
        rect.set(l, t, r, b)
        canvas.drawRoundRect(rect, 2.5f * density, 2.5f * density, fillPaint)

        // Two corner L-brackets (official Sleipnir style: top-left & bottom-right)
        val inset = 4.2f * density
        val arm = 4.8f * density
        if (!exitMode) {
            // Maximize: outward corners
            path.reset()
            path.moveTo(l + inset, t + inset + arm)
            path.lineTo(l + inset, t + inset)
            path.lineTo(l + inset + arm, t + inset)
            path.moveTo(r - inset - arm, b - inset)
            path.lineTo(r - inset, b - inset)
            path.lineTo(r - inset, b - inset - arm)
            canvas.drawPath(path, cutoutPaint)
        } else {
            // Exit fullscreen: inward corners near center
            val cx = (l + r) / 2f
            val cy = (t + b) / 2f
            val d = 2.2f * density
            val e = 4.2f * density
            path.reset()
            path.moveTo(cx - d - e, cy - d)
            path.lineTo(cx - d, cy - d)
            path.lineTo(cx - d, cy - d - e)
            path.moveTo(cx + d + e, cy + d)
            path.lineTo(cx + d, cy + d)
            path.lineTo(cx + d, cy + d + e)
            canvas.drawPath(path, cutoutPaint)
        }
    }
}

data class QuickMenuAction(
    val id: String,
    val label: String,
)

/**
 * Official Sleipnir Mobile bottom-left grid button quick menu sheet (3x4 actions + Edit link).
 */
class QuickMenuSheet(
    context: Context,
    private val isFullscreen: Boolean,
    private val isDesktopMode: Boolean,
    initialLeftInset: Int = 0,
    initialRightInset: Int = 0,
    initialBottomInset: Int = 0,
    private val onAction: (String) -> Unit,
    private val onEdit: () -> Unit,
    private val onDismiss: () -> Unit,
) : FrameLayout(context) {

    private val density = resources.displayMetrics.density

    init {
        setBackgroundColor(Color.argb(95, 0, 0, 0))
        elevation = 10f * density
        isClickable = true
        isFocusable = true
        setOnClickListener { onDismiss() }

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            isClickable = true
            elevation = 12f * density
            setPadding(
                (10 * density).toInt() + initialLeftInset,
                (10 * density).toInt(),
                (10 * density).toInt() + initialRightInset,
                (14 * density).toInt() + initialBottomInset,
            )
        }

        // Top right "編集" link
        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setPadding((8 * density).toInt(), (4 * density).toInt(), (12 * density).toInt(), (8 * density).toInt())
        }
        val editTv = TextView(context).apply {
            text = "編集"
            textSize = 14f
            setTextColor(Color.parseColor("#0288D1"))
            setPadding((8 * density).toInt(), (4 * density).toInt(), (8 * density).toInt(), (4 * density).toInt())
            setOnClickListener {
                onDismiss()
                onEdit()
            }
        }
        topRow.addView(editTv)
        card.addView(topRow)

        val actions = listOf(
            QuickMenuAction("toggle_desktop_mode", if (isDesktopMode) "モバイル表示" else "UA切替"),
            QuickMenuAction("restore_closed_tab", "タブを復元"),
            QuickMenuAction("new_tab", "新規タブ"),
            QuickMenuAction("exit_app", "アプリ終了"),
            QuickMenuAction("encoding", "エンコード"),
            QuickMenuAction("share", "共有"),
            QuickMenuAction("toggle_fullscreen", if (isFullscreen) "全画面終了" else "全画面"),
            QuickMenuAction("find_in_page", "ページ内検索"),
            QuickMenuAction("go_back", "戻る"),
            QuickMenuAction("go_forward", "進む"),
            QuickMenuAction("tab_groups", "タブグループ"),
            QuickMenuAction("focus_search", "ウェブ検索"),
        )

        val cols = 4
        val rows = (actions.size + cols - 1) / cols
        for (r in 0 until rows) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = if (r == 0) 0 else (6 * density).toInt()
                }
            }
            for (c in 0 until cols) {
                val idx = r * cols + c
                val act = actions.getOrNull(idx)
                val cell = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    setPadding((4 * density).toInt(), (8 * density).toInt(), (4 * density).toInt(), (8 * density).toInt())
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    if (act != null) {
                        val iconView = QuickMenuIconView(context, act.id).apply {
                            layoutParams = LinearLayout.LayoutParams((42 * density).toInt(), (42 * density).toInt())
                        }
                        val labelView = TextView(context).apply {
                            text = act.label
                            textSize = 10.5f
                            gravity = Gravity.CENTER
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                            setTextColor(Color.parseColor("#333333"))
                            setPadding(0, (4 * density).toInt(), 0, 0)
                        }
                        addView(iconView)
                        addView(labelView)
                        setOnClickListener {
                            onDismiss()
                            onAction(act.id)
                        }
                    }
                }
                row.addView(cell)
            }
            card.addView(row)
        }

        val lp = LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM,
        )
        addView(card, lp)
        setOnApplyWindowInsetsListener { _, insets ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val sys = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                card.setPadding(
                    (10 * density).toInt() + sys.left,
                    (10 * density).toInt(),
                    (10 * density).toInt() + sys.right,
                    (14 * density).toInt() + sys.bottom,
                )
            }
            insets
        }
    }
}

private class QuickMenuIconView(
    context: Context,
    private val actionId: String,
) : View(context) {
    private val density = resources.displayMetrics.density
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#757575")
        style = Paint.Style.STROKE
        strokeWidth = 2.6f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#757575")
        style = Paint.Style.FILL
    }
    private val dashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#757575")
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * density
        pathEffect = DashPathEffect(floatArrayOf(4f * density, 3f * density), 0f)
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#757575")
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val rect = RectF()
    private val path = Path()

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = minOf(width, height) * 0.34f
        when (actionId) {
            "toggle_desktop_mode" -> {
                textPaint.textSize = 23f * density
                textPaint.textScaleX = 0.78f
                val y = cy - (textPaint.descent() + textPaint.ascent()) / 2f
                canvas.drawText("UA", cx, y, textPaint)
                textPaint.textScaleX = 1f
            }
            "restore_closed_tab" -> {
                rect.set(cx - r * 1.15f, cy - r * 0.9f, cx + r * 1.15f, cy + r * 0.9f)
                canvas.drawRect(rect, dashPaint)
                val ir = r * 0.52f
                rect.set(cx - ir, cy - ir, cx + ir, cy + ir)
                strokePaint.strokeWidth = 2.2f * density
                canvas.drawArc(rect, 210f, 290f, false, strokePaint)
                canvas.drawLine(cx, cy, cx, cy - ir * 0.55f, strokePaint)
                canvas.drawLine(cx, cy, cx + ir * 0.45f, cy + ir * 0.25f, strokePaint)
            }
            "new_tab" -> {
                rect.set(cx - r, cy - r, cx + r, cy + r)
                canvas.drawRoundRect(rect, 2f * density, 2f * density, fillPaint)
                strokePaint.color = Color.WHITE
                strokePaint.strokeWidth = 3f * density
                val p = r * 0.48f
                canvas.drawLine(cx - p, cy, cx + p, cy, strokePaint)
                canvas.drawLine(cx, cy - p, cx, cy + p, strokePaint)
                strokePaint.color = Color.parseColor("#757575")
            }
            "exit_app" -> {
                val ir = r * 0.88f
                rect.set(cx - ir, cy - ir + 2f * density, cx + ir, cy + ir + 2f * density)
                strokePaint.strokeWidth = 2.6f * density
                canvas.drawArc(rect, -55f, 290f, false, strokePaint)
                canvas.drawLine(cx, cy - ir - 1f * density, cx, cy, strokePaint)
            }
            "encoding" -> {
                // Diamond '?' + 'あ'
                path.reset()
                path.moveTo(cx - r * 0.45f, cy - r * 0.72f)
                path.lineTo(cx + r * 0.28f, cy)
                path.lineTo(cx - r * 0.45f, cy + r * 0.72f)
                path.lineTo(cx - r * 1.18f, cy)
                path.close()
                canvas.drawPath(path, fillPaint)
                textPaint.color = Color.WHITE
                textPaint.textSize = 11.5f * density
                val qy = cy - (textPaint.descent() + textPaint.ascent()) / 2f
                canvas.drawText("?", cx - r * 0.45f, qy, textPaint)
                textPaint.color = Color.parseColor("#757575")
                textPaint.textSize = 16.5f * density
                val ay = cy - (textPaint.descent() + textPaint.ascent()) / 2f + 1.5f * density
                canvas.drawText("あ", cx + r * 0.52f, ay, textPaint)
            }
            "share" -> {
                val lx = cx - r * 0.65f
                val rx = cx + r * 0.65f
                val ty = cy - r * 0.68f
                val by = cy + r * 0.68f
                strokePaint.strokeWidth = 2.2f * density
                canvas.drawLine(lx, cy, rx, ty, strokePaint)
                canvas.drawLine(lx, cy, rx, by, strokePaint)
                val dr = 4.0f * density
                canvas.drawCircle(lx, cy, dr, fillPaint)
                canvas.drawCircle(rx, ty, dr, fillPaint)
                canvas.drawCircle(rx, by, dr, fillPaint)
            }
            "toggle_fullscreen" -> {
                rect.set(cx - r, cy - r, cx + r, cy + r)
                canvas.drawRoundRect(rect, 2.5f * density, 2.5f * density, fillPaint)
                strokePaint.color = Color.WHITE
                strokePaint.strokeWidth = 2.2f * density
                val inset = r * 0.36f
                val arm = r * 0.46f
                path.reset()
                path.moveTo(cx - r + inset, cy - r + inset + arm)
                path.lineTo(cx - r + inset, cy - r + inset)
                path.lineTo(cx - r + inset + arm, cy - r + inset)
                path.moveTo(cx + r - inset - arm, cy + r - inset)
                path.lineTo(cx + r - inset, cy + r - inset)
                path.lineTo(cx + r - inset, cy + r - inset - arm)
                canvas.drawPath(path, strokePaint)
                strokePaint.color = Color.parseColor("#757575")
            }
            "find_in_page" -> {
                // Document silhouette with cutout magnifying glass
                path.reset()
                val l = cx - r * 0.78f
                val t = cy - r * 0.95f
                val rt = cx + r * 0.78f
                val b = cy + r * 0.95f
                val fold = r * 0.45f
                path.moveTo(l + fold, t)
                path.lineTo(rt, t)
                path.lineTo(rt, b)
                path.lineTo(l, b)
                path.lineTo(l, t + fold)
                path.close()
                canvas.drawPath(path, fillPaint)
                strokePaint.color = Color.WHITE
                strokePaint.strokeWidth = 2.4f * density
                canvas.drawCircle(cx, cy, r * 0.38f, strokePaint)
                canvas.drawLine(cx + r * 0.25f, cy + r * 0.25f, cx + r * 0.56f, cy + r * 0.58f, strokePaint)
                strokePaint.color = Color.parseColor("#757575")
            }
            "go_back", "go_forward" -> {
                val dir = if (actionId == "go_back") -1f else 1f
                strokePaint.strokeWidth = 2.8f * density
                canvas.drawLine(cx - r * 0.85f, cy, cx + r * 0.85f, cy, strokePaint)
                val tipX = cx + dir * r * 0.85f
                val wingX = tipX - dir * r * 0.62f
                canvas.drawLine(wingX, cy - r * 0.62f, tipX, cy, strokePaint)
                canvas.drawLine(wingX, cy + r * 0.62f, tipX, cy, strokePaint)
            }
            "tab_groups" -> {
                val w = r * 1.45f
                val h = r * 0.30f
                val gap = r * 0.14f
                val startY = cy - (h * 4 + gap * 3) / 2f
                for (i in 0..3) {
                    val y = startY + i * (h + gap)
                    rect.set(cx - w / 2f, y, cx + w / 2f, y + h)
                    canvas.drawRoundRect(rect, 1.5f * density, 1.5f * density, fillPaint)
                }
            }
            "focus_search" -> {
                strokePaint.strokeWidth = 2.8f * density
                val gr = r * 0.58f
                val gcx = cx - r * 0.18f
                val gcy = cy - r * 0.18f
                canvas.drawCircle(gcx, gcy, gr, strokePaint)
                canvas.drawLine(
                    gcx + gr * 0.72f,
                    gcy + gr * 0.72f,
                    cx + r * 0.85f,
                    cy + r * 0.85f,
                    strokePaint,
                )
            }
        }
    }
}

/**
 * Full-screen official Sleipnir-style Bookmarks / History screen:
 * Header: ← ブックマーク / 履歴   🔍   ⋮
 * Tabs: フォルダ | ラベル | 履歴 | 閉じたタブ (cyan underline indicator)
 * Dark list with left favicon badge and single-line title.
 */
object BookmarksScreen {
    private val BADGE_COLORS = intArrayOf(
        Color.parseColor("#1976D2"),
        Color.parseColor("#00796B"),
        Color.parseColor("#512DA8"),
        Color.parseColor("#C2185B"),
        Color.parseColor("#E64A19"),
        Color.parseColor("#455A64"),
    )

    private data class RowItem(
        val badgeText: String,
        val badgeColor: Int,
        val title: String,
        val isFolder: Boolean = false,
        val folderId: Long = -1L,
        val bookmark: BookmarkEntry? = null,
        val history: HistoryItem? = null,
        val closedTab: ClosedTabItem? = null,
        val isUpRow: Boolean = false,
    )

    fun show(
        context: Context,
        getSnapshot: () -> BrowserSnapshot,
        currentTitle: String,
        currentUrl: String,
        onOpenUrl: (String, Boolean) -> Unit,
        onAddBookmark: (String, String, Long) -> Unit,
        onRemoveBookmark: (Long) -> Unit,
        onCreateFolder: (String) -> Unit,
        onRemoveHistory: (Long) -> Unit,
        onClearHistory: () -> Unit,
        onRestoreClosedTab: () -> Unit,
        onImportHtmlBookmarks: () -> Unit,
        onLoadHistoryAsync: ((List<HistoryItem>) -> Unit) -> Unit,
        initialTab: Int = 0,
    ): Dialog? {
        val act = context as? Activity
        if (act != null && (act.isFinishing || act.isDestroyed)) return null
        val d = context.resources.displayMetrics.density

        val dialog = Dialog(context, android.R.style.Theme_Black_NoTitleBar)
        val bgDark = Color.parseColor("#1D2124")
        val headerBg = Color.parseColor("#282D31")
        val dividerCol = Color.parseColor("#2C3236")
        val cyanAccent = Color.parseColor("#4DD0E1")
        val textWhite = Color.parseColor("#F0F2F5")
        val textMuted = Color.parseColor("#AEB6BC")

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bgDark)
        }
        root.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val sys = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(sys.left, sys.top, sys.right, sys.bottom)
            }
            insets
        }

        // State
        var activeTab = initialTab.coerceIn(0, 3) // 0=フォルダ, 1=ラベル, 2=履歴, 3=閉じたタブ
        var currentFolderId: Long? = null // null = root view
        var selectedLabelFolderId: Long? = null // null = all labels
        var searchQuery = ""
        var historyItems: List<HistoryItem> = emptyList()
        var historyLoading = false
        var historyLoaded = false

        val rows = ArrayList<RowItem>()
        val adapter = object : BaseAdapter() {
            override fun getCount(): Int = rows.size
            override fun getItem(position: Int): Any = rows[position]
            override fun getItemId(position: Int): Long = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val row = rows[position]
                val holder: LinearLayout
                val badgeTv: TextView
                val titleTv: TextView
                if (convertView is LinearLayout && convertView.childCount == 2) {
                    holder = convertView
                    badgeTv = holder.getChildAt(0) as TextView
                    titleTv = holder.getChildAt(1) as TextView
                } else {
                    holder = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding((16 * d).toInt(), (11 * d).toInt(), (16 * d).toInt(), (11 * d).toInt())
                        minimumHeight = (54 * d).toInt()
                    }
                    badgeTv = TextView(context).apply {
                        gravity = Gravity.CENTER
                        textSize = 11f
                        setTextColor(Color.WHITE)
                        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                        layoutParams = LinearLayout.LayoutParams((26 * d).toInt(), (26 * d).toInt()).apply {
                            marginEnd = (16 * d).toInt()
                        }
                    }
                    titleTv = TextView(context).apply {
                        textSize = 15f
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        setSingleLine(true)
                        setTextColor(textWhite)
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    }
                    holder.addView(badgeTv)
                    holder.addView(titleTv)
                }
                badgeTv.text = row.badgeText
                val existingBg = badgeTv.background
                if (existingBg is GradientDrawable) {
                    existingBg.setColor(row.badgeColor)
                } else {
                    badgeTv.background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = 4f * d
                        setColor(row.badgeColor)
                    }
                }
                titleTv.text = row.title
                return holder
            }
        }

        val emptyTv = TextView(context).apply {
            text = "項目がありません"
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(textMuted)
            setPadding(0, (48 * d).toInt(), 0, 0)
            visibility = View.GONE
        }

        val listView = ListView(context).apply {
            this.adapter = adapter
            divider = GradientDrawable().apply { setColor(dividerCol) }
            dividerHeight = (1 * d).toInt().coerceAtLeast(1)
            setBackgroundColor(bgDark)
        }

        fun rebuildList() {
            val snap = getSnapshot()
            val q = searchQuery.trim().lowercase()
            rows.clear()
            when (activeTab) {
                0 -> { // フォルダ
                    if (currentFolderId != null) {
                        rows.add(
                            RowItem(
                                badgeText = "↑",
                                badgeColor = Color.parseColor("#37474F"),
                                title = "上の階層へ戻る",
                                isUpRow = true,
                            ),
                        )
                    } else if (q.isEmpty()) {
                        for (f in snap.bookmarkFolders) {
                            val cnt = snap.bookmarks.count { it.folderId == f.id }
                            rows.add(
                                RowItem(
                                    badgeText = "F",
                                    badgeColor = Color.parseColor("#455A64"),
                                    title = "${f.name} ($cnt)",
                                    isFolder = true,
                                    folderId = f.id,
                                ),
                            )
                        }
                    }
                    val targetBookmarks = snap.bookmarks.filter { b ->
                        val matchFolder = q.isNotEmpty() || currentFolderId == null || b.folderId == currentFolderId
                        val matchQuery = q.isEmpty() ||
                            b.title.lowercase().contains(q) ||
                            b.url.lowercase().contains(q)
                        matchFolder && matchQuery
                    }
                    for (b in targetBookmarks) {
                        val badge = badgeForUrl(b.url)
                        rows.add(
                            RowItem(
                                badgeText = badge.first,
                                badgeColor = badge.second,
                                title = b.title.ifBlank { b.url },
                                bookmark = b,
                            ),
                        )
                    }
                }
                1 -> { // ラベル
                    if (selectedLabelFolderId == null && q.isEmpty()) {
                        for (f in snap.bookmarkFolders) {
                            val cnt = snap.bookmarks.count { it.folderId == f.id }
                            rows.add(
                                RowItem(
                                    badgeText = "#",
                                    badgeColor = Color.parseColor("#00838F"),
                                    title = "${f.name} ($cnt)",
                                    isFolder = true,
                                    folderId = f.id,
                                ),
                            )
                        }
                    } else {
                        if (selectedLabelFolderId != null) {
                            rows.add(
                                RowItem(
                                    badgeText = "↑",
                                    badgeColor = Color.parseColor("#37474F"),
                                    title = "ラベル一覧へ戻る",
                                    isUpRow = true,
                                ),
                            )
                        }
                        val filtered = snap.bookmarks.filter { b ->
                            val matchLabel = selectedLabelFolderId == null || b.folderId == selectedLabelFolderId
                            val matchQuery = q.isEmpty() ||
                                b.title.lowercase().contains(q) ||
                                b.url.lowercase().contains(q)
                            matchLabel && matchQuery
                        }
                        for (b in filtered) {
                            val badge = badgeForUrl(b.url)
                            rows.add(
                                RowItem(
                                    badgeText = badge.first,
                                    badgeColor = badge.second,
                                    title = b.title.ifBlank { b.url },
                                    bookmark = b,
                                ),
                            )
                        }
                    }
                }
                2 -> { // 履歴
                    if (!historyLoaded && !historyLoading) {
                        historyLoading = true
                        onLoadHistoryAsync { list ->
                            if (dialog.isShowing) {
                                historyLoading = false
                                historyLoaded = true
                                historyItems = list
                                rebuildList()
                            }
                        }
                    }
                    val filtered = historyItems.filter { h ->
                        q.isEmpty() || h.title.lowercase().contains(q) || h.url.lowercase().contains(q)
                    }
                    for (h in filtered) {
                        val badge = badgeForUrl(h.url)
                        rows.add(
                            RowItem(
                                badgeText = badge.first,
                                badgeColor = badge.second,
                                title = h.title.ifBlank { h.url },
                                history = h,
                            ),
                        )
                    }
                }
                3 -> { // 閉じたタブ
                    val filtered = snap.closedTabs.filter { c ->
                        q.isEmpty() || c.title.lowercase().contains(q) || c.url.lowercase().contains(q)
                    }
                    for (c in filtered) {
                        val badge = badgeForUrl(c.url)
                        rows.add(
                            RowItem(
                                badgeText = badge.first,
                                badgeColor = badge.second,
                                title = c.title.ifBlank { c.url },
                                closedTab = c,
                            ),
                        )
                    }
                }
            }
            adapter.notifyDataSetChanged()
            emptyTv.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
            emptyTv.text = when {
                activeTab == 2 && historyLoading -> "読み込み中..."
                q.isNotEmpty() -> "該当する項目がありません"
                activeTab == 3 -> "閉じたタブはありません"
                else -> "項目がありません"
            }
        }

        // Header Bar
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(headerBg)
            minimumHeight = (54 * d).toInt()
            setPadding((6 * d).toInt(), (4 * d).toInt(), (6 * d).toInt(), (4 * d).toInt())
        }
        val backBtn = TextView(context).apply {
            text = "←"
            textSize = 22f
            setTextColor(textWhite)
            setPadding((12 * d).toInt(), (6 * d).toInt(), (14 * d).toInt(), (6 * d).toInt())
            setOnClickListener { dialog.dismiss() }
        }
        val titleTv = TextView(context).apply {
            text = "ブックマーク / 履歴"
            textSize = 18.5f
            setTextColor(textWhite)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val searchBox = EditText(context).apply {
            hint = "検索..."
            textSize = 15f
            isSingleLine = true
            setTextColor(textWhite)
            setHintTextColor(textMuted)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    searchQuery = s?.toString().orEmpty()
                    rebuildList()
                }
                override fun afterTextChanged(s: Editable?) {}
            })
        }
        val searchBtn = TextView(context).apply {
            text = "🔍"
            textSize = 18f
            setTextColor(textWhite)
            setPadding((10 * d).toInt(), (6 * d).toInt(), (10 * d).toInt(), (6 * d).toInt())
            setOnClickListener {
                if (searchBox.visibility == View.GONE) {
                    titleTv.visibility = View.GONE
                    searchBox.visibility = View.VISIBLE
                    searchBox.requestFocus()
                } else {
                    searchBox.setText("")
                    searchBox.visibility = View.GONE
                    titleTv.visibility = View.VISIBLE
                }
            }
        }
        val moreBtn = TextView(context).apply {
            text = "⋮"
            textSize = 22f
            setTextColor(textWhite)
            setPadding((12 * d).toInt(), (6 * d).toInt(), (12 * d).toInt(), (6 * d).toInt())
            setOnClickListener { v ->
                val pm = PopupMenu(context, v)
                pm.menu.add(0, 1, 0, "現在ページをブックマーク追加")
                pm.menu.add(0, 2, 1, "新規フォルダ作成")
                pm.menu.add(0, 3, 2, "閉じたタブを復元")
                pm.menu.add(0, 4, 3, "HTMLブックマーク取込（本家Sleipnir等）")
                pm.menu.add(0, 5, 4, "履歴をすべて消去")
                pm.setOnMenuItemClickListener { item ->
                    when (item.itemId) {
                        1 -> {
                            showAddBookmarkDialog(context, getSnapshot(), currentTitle, currentUrl) { t, u, fid ->
                                onAddBookmark(t, u, fid)
                                rebuildList()
                            }
                            true
                        }
                        2 -> {
                            val et = EditText(context).apply { hint = "フォルダ名" }
                            AlertDialog.Builder(context)
                                .setTitle("新規フォルダ")
                                .setView(et)
                                .setPositiveButton("作成") { _, _ ->
                                    onCreateFolder(et.text.toString())
                                    rebuildList()
                                }
                                .setNegativeButton("キャンセル", null)
                                .show()
                            true
                        }
                        3 -> {
                            onRestoreClosedTab()
                            dialog.dismiss()
                            true
                        }
                        4 -> {
                            onImportHtmlBookmarks()
                            dialog.dismiss()
                            true
                        }
                        5 -> {
                            AlertDialog.Builder(context)
                                .setTitle("履歴を消去")
                                .setMessage("閲覧履歴をすべて削除しますか？")
                                .setPositiveButton("削除") { _, _ ->
                                    onClearHistory()
                                    historyItems = emptyList()
                                    rebuildList()
                                }
                                .setNegativeButton("キャンセル", null)
                                .show()
                            true
                        }
                        else -> false
                    }
                }
                pm.show()
            }
        }
        header.addView(backBtn)
        header.addView(titleTv)
        header.addView(searchBox)
        header.addView(searchBtn)
        header.addView(moreBtn)
        root.addView(header)

        // 4 Tabs Row: フォルダ | ラベル | 履歴 | 閉じたタブ
        val tabNames = arrayOf("フォルダ", "ラベル", "履歴", "閉じたタブ")
        val tabLabels = ArrayList<TextView>(4)
        val tabIndicators = ArrayList<View>(4)
        val tabBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(headerBg)
        }

        fun updateTabStyles() {
            for (i in tabNames.indices) {
                tabLabels[i].setTextColor(if (i == activeTab) cyanAccent else textMuted)
                tabIndicators[i].setBackgroundColor(if (i == activeTab) cyanAccent else Color.TRANSPARENT)
            }
        }

        for (i in tabNames.indices) {
            val col = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener {
                    activeTab = i
                    currentFolderId = null
                    selectedLabelFolderId = null
                    updateTabStyles()
                    rebuildList()
                }
            }
            val tv = TextView(context).apply {
                text = tabNames[i]
                textSize = 13.5f
                gravity = Gravity.CENTER
                maxLines = 1
                setPadding(0, (12 * d).toInt(), 0, (10 * d).toInt())
                setTextColor(if (i == activeTab) cyanAccent else textMuted)
            }
            val ind = View(context).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (2.5f * d).toInt())
                setBackgroundColor(if (i == activeTab) cyanAccent else Color.TRANSPARENT)
            }
            tabLabels.add(tv)
            tabIndicators.add(ind)
            col.addView(tv)
            col.addView(ind)
            tabBar.addView(col)
        }
        root.addView(tabBar)

        val contentFrame = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        contentFrame.addView(
            listView,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        contentFrame.addView(
            emptyTv,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        root.addView(contentFrame)

        listView.setOnItemClickListener { _, _, pos, _ ->
            val row = rows.getOrNull(pos) ?: return@setOnItemClickListener
            when {
                row.isUpRow -> {
                    if (activeTab == 0) currentFolderId = null
                    if (activeTab == 1) selectedLabelFolderId = null
                    rebuildList()
                }
                row.isFolder -> {
                    if (activeTab == 0) currentFolderId = row.folderId
                    if (activeTab == 1) selectedLabelFolderId = row.folderId
                    rebuildList()
                }
                row.bookmark != null -> {
                    onOpenUrl(row.bookmark.url, false)
                    dialog.dismiss()
                }
                row.history != null -> {
                    onOpenUrl(row.history.url, false)
                    dialog.dismiss()
                }
                row.closedTab != null -> {
                    onOpenUrl(row.closedTab.url, true)
                    Toast.makeText(context, "タブで開きました", Toast.LENGTH_SHORT).show()
                    dialog.dismiss()
                }
            }
        }

        listView.setOnItemLongClickListener { _, _, pos, _ ->
            val row = rows.getOrNull(pos) ?: return@setOnItemLongClickListener false
            when {
                row.bookmark != null -> {
                    AlertDialog.Builder(context)
                        .setTitle(row.bookmark.title)
                        .setItems(arrayOf("現在のタブで開く", "バックグラウンドで開く", "削除")) { _, w ->
                            when (w) {
                                0 -> { onOpenUrl(row.bookmark.url, false); dialog.dismiss() }
                                1 -> { onOpenUrl(row.bookmark.url, true); dialog.dismiss() }
                                2 -> { onRemoveBookmark(row.bookmark.id); rebuildList() }
                            }
                        }
                        .show()
                    true
                }
                row.history != null -> {
                    AlertDialog.Builder(context)
                        .setTitle(row.history.title)
                        .setItems(arrayOf("現在のタブで開く", "バックグラウンドで開く", "履歴から削除")) { _, w ->
                            when (w) {
                                0 -> { onOpenUrl(row.history.url, false); dialog.dismiss() }
                                1 -> { onOpenUrl(row.history.url, true); dialog.dismiss() }
                                2 -> {
                                    onRemoveHistory(row.history.id)
                                    historyItems = historyItems.filter { it.id != row.history.id }
                                    rebuildList()
                                }
                            }
                        }
                        .show()
                    true
                }
                else -> false
            }
        }

        rebuildList()
        dialog.setContentView(root)
        dialog.window?.apply {
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                setDecorFitsSystemWindows(false)
            }
            @Suppress("DEPRECATION")
            statusBarColor = headerBg
            @Suppress("DEPRECATION")
            navigationBarColor = bgDark
        }
        dialog.show()
        return dialog
    }

    private fun badgeForUrl(url: String): Pair<String, Int> {
        val host = try {
            Uri.parse(url).host?.removePrefix("www.")?.removePrefix("m.") ?: ""
        } catch (_: Exception) {
            ""
        }
        if (host.isEmpty()) return "🌐" to Color.parseColor("#455A64")
        val label = host.take(2).uppercase()
        val color = BADGE_COLORS[(host.hashCode() and 0x7FFFFFFF) % BADGE_COLORS.size]
        return label to color
    }

    private fun showAddBookmarkDialog(
        context: Context,
        snapshot: BrowserSnapshot,
        currentTitle: String,
        currentUrl: String,
        onSave: (String, String, Long) -> Unit,
    ) {
        val titleEt = EditText(context).apply { setText(currentTitle); hint = "タイトル" }
        val urlEt = EditText(context).apply { setText(currentUrl); hint = "URL" }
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
                onSave(titleEt.text.toString(), urlEt.text.toString(), selFolder[0])
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }
}
