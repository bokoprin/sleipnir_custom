package com.shinsuke.sleipnir

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs

interface TabBarCallbacks {
    fun onSelectTab(tabId: Long)
    fun onCloseTab(tabId: Long)
    fun onTabLongPress(tab: TabItem)
    fun onNewTab()
    fun onShowGroupDialog()
    fun onToggleFullscreen()
    fun onEnterGestureMode()
    fun getTabThumbnail(tabId: Long): Bitmap?
}

class TabBarView(
    context: Context,
    private val callbacks: TabBarCallbacks,
) : LinearLayout(context) {

    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val flickThresholdPx = 26f * density

    private val gridBtn: GridIconButton
    private val gestureBtn: GestureIconButton
    private val scrollView: HorizontalScrollView
    private val tabsRow: LinearLayout
    private val addBtn: TextView

    private val cardMap = HashMap<Long, TabCardView>()
    private var lastTabKeyList: List<String> = emptyList()
    private var lastRenderedActiveId: Long? = null

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        val h = (50 * density).toInt()
        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, h)
        setPadding((2 * density).toInt(), (3 * density).toInt(), (2 * density).toInt(), (3 * density).toInt())

        val btnW = (40 * density).toInt()
        gridBtn = GridIconButton(context).apply {
            contentDescription = "全画面表示"
            setOnClickListener { callbacks.onToggleFullscreen() }
            setOnLongClickListener {
                callbacks.onShowGroupDialog()
                true
            }
        }
        addView(gridBtn, LayoutParams(btnW, LayoutParams.MATCH_PARENT))

        gestureBtn = GestureIconButton(context).apply {
            contentDescription = "ジェスチャー入力モード"
            setOnClickListener { callbacks.onEnterGestureMode() }
        }
        addView(gestureBtn, LayoutParams(btnW, LayoutParams.MATCH_PARENT))

        tabsRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        scrollView = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(tabsRow, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT))
        }
        addView(scrollView, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))

        addBtn = TextView(context).apply {
            text = "＋"
            textSize = 20f
            gravity = Gravity.CENTER
            contentDescription = "新しいタブ"
            setTextColor(Color.parseColor("#B0B5BC"))
            setOnClickListener { callbacks.onNewTab() }
        }
        addView(addBtn, LayoutParams((44 * density).toInt(), LayoutParams.MATCH_PARENT))
    }

    fun render(snapshot: BrowserSnapshot) {
        val dark = snapshot.settings.darkMode
        setBackgroundColor(if (dark) Color.parseColor("#2B2B2B") else Color.parseColor("#D5D8DD"))

        val iconCol = if (dark) Color.parseColor("#9DA3AC") else Color.parseColor("#4A4F57")
        gridBtn.setIconColor(iconCol)
        gestureBtn.setIconColor(iconCol)
        gestureBtn.visibility = if (snapshot.settings.gesturePadVisible) View.VISIBLE else View.GONE
        addBtn.setTextColor(iconCol)

        val groupTabs = snapshot.tabsInActiveGroup()
        val activeId = snapshot.activeTab()?.id
        val activeChanged = activeId != lastRenderedActiveId

        val newKeys = groupTabs.map {
            "${it.id}:${it.id == activeId}:${it.isProtected}:${it.isIncognito}:${it.desktopMode}"
        }

        if (newKeys == lastTabKeyList && !activeChanged) {
            // Only update titles & thumbnails in-place so active FlickWipe / touch isn't interrupted
            for (tab in groupTabs) {
                cardMap[tab.id]?.updateMeta(tab)
            }
            return
        }

        lastTabKeyList = newKeys
        lastRenderedActiveId = activeId
        tabsRow.removeAllViews()
        cardMap.clear()

        var activeTabView: View? = null
        val cardW = (114 * density).toInt()
        val gap = (2 * density).toInt()
        for (tab in groupTabs) {
            val isActive = tab.id == activeId
            val card = TabCardView(
                context = context,
                tab = tab,
                isActive = isActive,
                thumbnail = if (!isActive && !tab.isIncognito) callbacks.getTabThumbnail(tab.id) else null,
            )
            cardMap[tab.id] = card
            tabsRow.addView(card, LayoutParams(cardW, LayoutParams.MATCH_PARENT).apply {
                marginStart = gap
                marginEnd = gap
            })
            if (isActive) {
                activeTabView = card
            }
        }

        if (activeChanged) {
            activeTabView?.let { target ->
                scrollView.post {
                    val scrollX = target.left - (scrollView.width - target.width) / 2
                    scrollView.smoothScrollTo(scrollX.coerceAtLeast(0), 0)
                }
            }
        }
    }

    private enum class TouchMode { IDLE, WAIT_SLOP, VERTICAL_DRAG, LONG_PRESSED, ABORTED }

    private inner class TabCardView(
        context: Context,
        private var tab: TabItem,
        private val isActive: Boolean,
        thumbnail: Bitmap?,
    ) : FrameLayout(context) {

        private val wipeOverlay: WipeChevronView
        private val titleTv: TextView
        private val badgeTv: TextView

        private var touchMode = TouchMode.IDLE
        private var activePointerId = MotionEvent.INVALID_POINTER_ID
        private var downRawX = 0f
        private var downRawY = 0f
        private var minRawY = 0f
        private var topAnchorX = 0f
        private var maxRawXAfterTop = 0f
        private val longPressRunnable = Runnable {
            if (touchMode == TouchMode.WAIT_SLOP) {
                touchMode = TouchMode.LONG_PRESSED
                callbacks.onTabLongPress(tab)
            }
        }

        init {
            setBackgroundColor(
                when {
                    isActive && tab.isIncognito -> Color.parseColor("#45325A")
                    isActive -> Color.WHITE
                    tab.isIncognito -> Color.parseColor("#383440")
                    else -> Color.parseColor("#D8DADC")
                },
            )

            if (thumbnail != null && !isActive && !tab.isIncognito) {
                val thumbView = ImageView(context).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    setImageBitmap(thumbnail)
                    alpha = 0.85f
                }
                addView(thumbView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            }

            val row = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding((6 * density).toInt(), (4 * density).toInt(), (6 * density).toInt(), (4 * density).toInt())
                if (thumbnail != null && !isActive && !tab.isIncognito) {
                    setBackgroundColor(Color.argb(185, 225, 227, 230))
                }
            }

            badgeTv = TextView(context).apply {
                textSize = 11f
                setPadding(0, 0, (4 * density).toInt(), 0)
            }
            row.addView(badgeTv)

            titleTv = TextView(context).apply {
                textSize = 11.5f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(
                    if (tab.isIncognito) Color.WHITE else Color.parseColor("#1C1E22"),
                )
            }
            row.addView(titleTv, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

            wipeOverlay = WipeChevronView(context).apply {
                visibility = View.GONE
            }
            addView(wipeOverlay, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

            updateMeta(tab)
        }

        fun updateMeta(updated: TabItem) {
            tab = updated
            badgeTv.text = buildString {
                if (updated.isProtected) append("🔒")
                if (updated.isIncognito) append("🕶")
                if (updated.desktopMode) append("🖥")
                if (isEmpty()) append("🌐")
            }
            titleTv.text = updated.title.ifBlank { updated.url }
            contentDescription = updated.title.ifBlank { updated.url }
        }

        override fun performClick(): Boolean {
            super.performClick()
            callbacks.onSelectTab(tab.id)
            return true
        }

        override fun onTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    activePointerId = ev.getPointerId(0)
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    minRawY = downRawY
                    topAnchorX = downRawX
                    maxRawXAfterTop = downRawX
                    touchMode = TouchMode.WAIT_SLOP
                    postDelayed(longPressRunnable, ViewConfiguration.getLongPressTimeout().toLong())
                    return true
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    removeCallbacks(longPressRunnable)
                    touchMode = TouchMode.ABORTED
                    wipeOverlay.visibility = View.GONE
                    return false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (touchMode == TouchMode.ABORTED || touchMode == TouchMode.LONG_PRESSED) {
                        return false
                    }
                    if (ev.findPointerIndex(activePointerId) < 0) {
                        touchMode = TouchMode.ABORTED
                        return false
                    }
                    val dx = ev.rawX - downRawX
                    val dy = ev.rawY - downRawY
                    if (touchMode == TouchMode.WAIT_SLOP && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        removeCallbacks(longPressRunnable)
                        if (abs(dy) > abs(dx) * 1.4f) {
                            touchMode = TouchMode.VERTICAL_DRAG
                            parent?.requestDisallowInterceptTouchEvent(true)
                        } else {
                            touchMode = TouchMode.ABORTED
                            return false
                        }
                    }
                    if (touchMode == TouchMode.VERTICAL_DRAG) {
                        if (ev.rawY < minRawY) {
                            minRawY = ev.rawY
                            topAnchorX = ev.rawX
                            maxRawXAfterTop = ev.rawX
                        } else if (ev.rawX > maxRawXAfterTop) {
                            maxRawXAfterTop = ev.rawX
                        }
                        if (dy > 0) {
                            wipeOverlay.visibility = View.VISIBLE
                            wipeOverlay.setProgress((dy / flickThresholdPx).coerceIn(0f, 1f))
                        } else {
                            wipeOverlay.visibility = View.GONE
                        }
                        return true
                    }
                }
                MotionEvent.ACTION_UP -> {
                    removeCallbacks(longPressRunnable)
                    val dx = ev.rawX - downRawX
                    val dy = ev.rawY - downRawY
                    val upTravel = downRawY - minRawY
                    val endMaxX = maxOf(maxRawXAfterTop, ev.rawX)
                    val rightAfterUp = endMaxX - topAnchorX
                    wipeOverlay.visibility = View.GONE
                    val mode = touchMode
                    touchMode = TouchMode.IDLE
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                    if (mode == TouchMode.VERTICAL_DRAG) {
                        if (upTravel > flickThresholdPx && rightAfterUp > flickThresholdPx) {
                            // Sleipnir tab card up->right flick -> New Tab
                            callbacks.onNewTab()
                        } else if (dy > flickThresholdPx && abs(dy) > abs(dx) * 1.4f) {
                            callbacks.onCloseTab(tab.id)
                        } else if (dy < -flickThresholdPx && abs(dy) > abs(dx) * 1.4f) {
                            callbacks.onShowGroupDialog()
                        }
                        return true
                    }
                    if (mode == TouchMode.WAIT_SLOP && abs(dx) < touchSlop && abs(dy) < touchSlop) {
                        performClick()
                        return true
                    }
                }
                MotionEvent.ACTION_CANCEL -> {
                    removeCallbacks(longPressRunnable)
                    wipeOverlay.visibility = View.GONE
                    touchMode = TouchMode.IDLE
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                }
            }
            return super.onTouchEvent(ev)
        }
    }

    private inner class WipeChevronView(context: Context) : View(context) {
        private var progress = 0f
        private val bgPaint = Paint().apply {
            color = Color.argb(215, 130, 134, 140)
            style = Paint.Style.FILL
        }
        private val chevronPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 2.5f * density
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val path = Path()

        fun setProgress(p: Float) {
            progress = p
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val h = height * (0.35f + 0.65f * progress)
            val w = width.toFloat()
            path.reset()
            path.moveTo(0f, 0f)
            path.lineTo(w, 0f)
            path.lineTo(w, h * 0.65f)
            path.lineTo(w / 2f, h)
            path.lineTo(0f, h * 0.65f)
            path.close()
            canvas.drawPath(path, bgPaint)

            val cx = w / 2f
            val cy = h * 0.65f
            val s = 6f * density
            canvas.drawLine(cx - s, cy - s * 0.4f, cx, cy + s * 0.5f, chevronPaint)
            canvas.drawLine(cx, cy + s * 0.5f, cx + s, cy - s * 0.4f, chevronPaint)
        }
    }

    private inner class GridIconButton(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#9DA3AC")
            style = Paint.Style.FILL
        }

        fun setIconColor(c: Int) {
            paint.color = c
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val cell = 4.5f * density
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

    private inner class GestureIconButton(context: Context) : View(context) {
        private val rect = RectF()
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#9DA3AC")
            style = Paint.Style.STROKE
            strokeWidth = 2f * density
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#9DA3AC")
            style = Paint.Style.FILL
        }

        fun setIconColor(c: Int) {
            strokePaint.color = c
            fillPaint.color = c
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val size = 16f * density
            val l = (width - size) / 2f
            val t = (height - size) / 2f
            rect.set(l, t, l + size, t + size)
            canvas.drawRoundRect(rect, 2.5f * density, 2.5f * density, strokePaint)
            val m = 4.5f * density
            canvas.drawRect(l + m * 0.7f, t + m * 0.7f, l + size - m * 0.7f, t + size - m * 0.7f, fillPaint)
        }
    }
}
