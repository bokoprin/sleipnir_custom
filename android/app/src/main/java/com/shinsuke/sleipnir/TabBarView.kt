package com.shinsuke.sleipnir

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.text.TextPaint
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.widget.LinearLayout
import android.widget.OverScroller
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

interface TabBarCallbacks {
    fun onSelectTab(tabId: Long)
    fun onCloseTab(tabId: Long)
    fun onTabLongPress(tab: TabItem)
    fun onNewTab()
    fun onShowGroupDialog()
    fun onOpenQuickMenu()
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

    private val gridBtn: SleipnirGridIconView
    private val fullscreenBtn: SleipnirFullscreenIconView
    private val stripView: TabStripCanvasView
    private val addBtn: TextView

    private var lastDarkMode: Boolean? = null

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        val h = (50 * density).toInt()
        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, h)
        setPadding((2 * density).toInt(), (3 * density).toInt(), (2 * density).toInt(), (3 * density).toInt())

        val btnW = (40 * density).toInt()
        // Official Sleipnir bottom-left #1: 3x3 grid -> Quick Menu sheet (long-press -> Tab groups)
        gridBtn = SleipnirGridIconView(context).apply {
            contentDescription = "クイックメニュー"
            setOnClickListener { callbacks.onOpenQuickMenu() }
            setOnLongClickListener {
                callbacks.onShowGroupDialog()
                true
            }
        }
        addView(gridBtn, LayoutParams(btnW, LayoutParams.MATCH_PARENT))

        // Official Sleipnir bottom-left #2: Maximize / Fullscreen button (long-press -> Gesture pad)
        fullscreenBtn = SleipnirFullscreenIconView(context).apply {
            contentDescription = "全画面表示"
            exitMode = false
            setOnClickListener { callbacks.onToggleFullscreen() }
            setOnLongClickListener {
                callbacks.onEnterGestureMode()
                true
            }
        }
        addView(fullscreenBtn, LayoutParams(btnW, LayoutParams.MATCH_PARENT))

        // Single-View Canvas Tab Strip (O(visible) draw, zero View inflation on tab switch)
        stripView = TabStripCanvasView(context)
        addView(stripView, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))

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
        if (lastDarkMode != dark) {
            lastDarkMode = dark
            val barBg = if (dark) Color.parseColor("#2B2B2B") else Color.parseColor("#D5D8DD")
            val iconCol = if (dark) Color.parseColor("#9DA3AC") else Color.parseColor("#4A4F57")
            setBackgroundColor(barBg)
            gridBtn.setIconColor(iconCol)
            fullscreenBtn.setIconColor(iconCol, barBg)
            fullscreenBtn.visibility = View.VISIBLE
            addBtn.setTextColor(iconCol)
        }
        stripView.updateTabs(snapshot.tabsInActiveGroup(), snapshot.activeTab()?.id)
    }

    private enum class TouchMode { IDLE, WAIT_SLOP, HORIZONTAL_SCROLL, VERTICAL_DRAG, LONG_PRESSED, ABORTED }

    private data class CachedTabLabel(
        val rawTitle: String,
        val badgeKey: Int,
        val badge: String,
        val badgeWidth: Float,
        val ellipsizedTitle: String,
    )

    /**
     * Single-View hardware-accelerated Canvas tab strip replacing HorizontalScrollView + 6-View-per-tab
     * LinearLayout hierarchy. Renders only visible cards with zero per-frame allocations.
     */
    private inner class TabStripCanvasView(context: Context) : View(context) {
        private val cardWidthPx = (114f * density)
        private val gapPx = (2f * density)
        private val slotStridePx = cardWidthPx + gapPx * 2f
        private val padHPx = 6f * density
        private val badgeGapPx = 4f * density

        private val scroller = OverScroller(context)
        private val minFlingVelocity = ViewConfiguration.get(context).scaledMinimumFlingVelocity
        private val maxFlingVelocity = ViewConfiguration.get(context).scaledMaximumFlingVelocity
        private var velocityTracker: VelocityTracker? = null

        private var tabs: List<TabItem> = emptyList()
        private var activeTabId: Long? = null
        private var scrollOffsetPx = 0f

        private val labelCache = HashMap<Long, CachedTabLabel>()

        // Pre-allocated drawing objects (zero allocation in onDraw)
        private val cardBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val thumbPaint = Paint(Paint.FILTER_BITMAP_FLAG).apply { alpha = 217 } // ~0.85f
        private val thumbScrimPaint = Paint().apply {
            color = Color.argb(185, 225, 227, 230)
            style = Paint.Style.FILL
        }
        private val badgePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 11f * resources.displayMetrics.scaledDensity
        }
        private val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 11.5f * resources.displayMetrics.scaledDensity
        }
        private val wipeBgPaint = Paint().apply {
            color = Color.argb(215, 130, 134, 140)
            style = Paint.Style.FILL
        }
        private val wipeChevronPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 2.5f * density
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val cardRect = RectF()
        private val srcRect = Rect()
        private val dstRect = RectF()
        private val wipePath = Path()

        private val colorActiveIncog = Color.parseColor("#45325A")
        private val colorActiveNormal = Color.WHITE
        private val colorInactiveIncog = Color.parseColor("#383440")
        private val colorInactiveNormal = Color.parseColor("#D8DADC")
        private val colorTextNormal = Color.parseColor("#1C1E22")

        // Touch & gesture tracking
        private var touchMode = TouchMode.IDLE
        private var activePointerId = MotionEvent.INVALID_POINTER_ID
        private var touchedIndex = -1
        private var downX = 0f
        private var downY = 0f
        private var lastX = 0f
        private var downRawX = 0f
        private var downRawY = 0f
        private var minRawY = 0f
        private var topAnchorX = 0f
        private var maxRawXAfterTop = 0f
        private var wipeTabId: Long = -1L
        private var wipeProgress = 0f

        private val longPressRunnable = Runnable {
            if (touchMode == TouchMode.WAIT_SLOP && touchedIndex in tabs.indices) {
                touchMode = TouchMode.LONG_PRESSED
                callbacks.onTabLongPress(tabs[touchedIndex])
            }
        }

        fun updateTabs(newTabs: List<TabItem>, newActiveId: Long?) {
            val activeChanged = newActiveId != activeTabId
            tabs = newTabs
            activeTabId = newActiveId

            // Prune stale label cache entries if tab count shrank
            if (labelCache.size > tabs.size + 16) {
                val activeIds = HashSet<Long>(tabs.size * 2)
                for (t in tabs) activeIds.add(t.id)
                labelCache.keys.retainAll(activeIds)
            }

            clampScrollOffset()

            if (activeChanged && newActiveId != null) {
                val idx = tabs.indexOfFirst { it.id == newActiveId }
                if (idx >= 0) {
                    if (width > 0) {
                        smoothScrollToCenter(idx)
                    } else {
                        post {
                            val currentIdx = tabs.indexOfFirst { it.id == activeTabId }
                            if (currentIdx >= 0) smoothScrollToCenter(currentIdx)
                        }
                    }
                }
            }
            invalidate()
        }

        private fun maxScrollPx(): Float {
            val totalW = tabs.size * slotStridePx
            return max(0f, totalW - width.toFloat())
        }

        private fun clampScrollOffset() {
            scrollOffsetPx = scrollOffsetPx.coerceIn(0f, maxScrollPx())
        }

        private fun smoothScrollToCenter(index: Int) {
            val cardCenter = index * slotStridePx + slotStridePx * 0.5f
            val target = (cardCenter - width * 0.5f).coerceIn(0f, maxScrollPx())
            val startX = scrollOffsetPx.toInt()
            val dx = target.toInt() - startX
            if (dx != 0) {
                scroller.forceFinished(true)
                scroller.startScroll(startX, 0, dx, 0, 220)
                postInvalidateOnAnimation()
            }
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            clampScrollOffset()
        }

        override fun computeScroll() {
            if (scroller.computeScrollOffset()) {
                scrollOffsetPx = scroller.currX.toFloat().coerceIn(0f, maxScrollPx())
                postInvalidateOnAnimation()
            }
        }

        private fun getOrBuildLabel(tab: TabItem): CachedTabLabel {
            val rawTitle = tab.title.ifBlank { tab.url }
            val badgeKey = (if (tab.isProtected) 1 else 0) or
                (if (tab.isIncognito) 2 else 0) or
                (if (tab.desktopMode) 4 else 0)
            val cached = labelCache[tab.id]
            if (cached != null && cached.rawTitle == rawTitle && cached.badgeKey == badgeKey) {
                return cached
            }
            val badge = buildString {
                if (tab.isProtected) append("🔒")
                if (tab.isIncognito) append("🕶")
                if (tab.desktopMode) append("🖥")
                if (isEmpty()) append("🌐")
            }
            val badgeW = badgePaint.measureText(badge)
            val availTitleW = max(8f, cardWidthPx - padHPx * 2f - badgeW - badgeGapPx)
            val ellipsized = TextUtils.ellipsize(
                rawTitle,
                titlePaint,
                availTitleW,
                TextUtils.TruncateAt.END,
            ).toString()
            val entry = CachedTabLabel(rawTitle, badgeKey, badge, badgeW, ellipsized)
            labelCache[tab.id] = entry
            return entry
        }

        override fun onDraw(canvas: Canvas) {
            val count = tabs.size
            if (count == 0 || width <= 0 || height <= 0) return

            val viewW = width.toFloat()
            val viewH = height.toFloat()
            val firstIdx = max(0, (scrollOffsetPx / slotStridePx).toInt())
            val lastIdx = min(count - 1, ((scrollOffsetPx + viewW) / slotStridePx).toInt())

            val titleFm = titlePaint.fontMetrics
            val titleBaseline = (viewH - titleFm.ascent - titleFm.descent) * 0.5f
            val badgeFm = badgePaint.fontMetrics
            val badgeBaseline = (viewH - badgeFm.ascent - badgeFm.descent) * 0.5f

            for (i in firstIdx..lastIdx) {
                val tab = tabs[i]
                val isActive = tab.id == activeTabId
                val left = i * slotStridePx + gapPx - scrollOffsetPx
                val right = left + cardWidthPx
                cardRect.set(left, 0f, right, viewH)

                cardBgPaint.color = when {
                    isActive && tab.isIncognito -> colorActiveIncog
                    isActive -> colorActiveNormal
                    tab.isIncognito -> colorInactiveIncog
                    else -> colorInactiveNormal
                }
                canvas.drawRect(cardRect, cardBgPaint)

                // Thumbnail for inactive non-incognito tabs (CENTER_CROP)
                val thumb = if (!isActive && !tab.isIncognito) callbacks.getTabThumbnail(tab.id) else null
                if (thumb != null && !thumb.isRecycled && thumb.width > 0 && thumb.height > 0) {
                    val bw = thumb.width.toFloat()
                    val bh = thumb.height.toFloat()
                    val scale = max(cardWidthPx / bw, viewH / bh)
                    val cropW = (cardWidthPx / scale).toInt().coerceIn(1, thumb.width)
                    val cropH = (viewH / scale).toInt().coerceIn(1, thumb.height)
                    val sx = ((thumb.width - cropW) / 2).coerceAtLeast(0)
                    val sy = ((thumb.height - cropH) / 2).coerceAtLeast(0)
                    srcRect.set(sx, sy, sx + cropW, sy + cropH)
                    dstRect.set(left, 0f, right, viewH)
                    canvas.drawBitmap(thumb, srcRect, dstRect, thumbPaint)
                    canvas.drawRect(cardRect, thumbScrimPaint)
                }

                // Badge + Ellipsized title
                val label = getOrBuildLabel(tab)
                val textColor = if (tab.isIncognito) Color.WHITE else colorTextNormal
                badgePaint.color = textColor
                titlePaint.color = textColor

                val badgeX = left + padHPx
                canvas.drawText(label.badge, badgeX, badgeBaseline, badgePaint)
                val titleX = badgeX + label.badgeWidth + badgeGapPx
                canvas.drawText(label.ellipsizedTitle, titleX, titleBaseline, titlePaint)

                // Live FlickWipe chevron overlay when dragging down to close
                if (wipeTabId == tab.id && wipeProgress > 0f) {
                    drawWipeChevron(canvas, left, cardWidthPx, viewH, wipeProgress)
                }
            }
        }

        private fun drawWipeChevron(canvas: Canvas, left: Float, w: Float, totalH: Float, progress: Float) {
            val h = totalH * (0.35f + 0.65f * progress)
            wipePath.reset()
            wipePath.moveTo(left, 0f)
            wipePath.lineTo(left + w, 0f)
            wipePath.lineTo(left + w, h * 0.65f)
            wipePath.lineTo(left + w * 0.5f, h)
            wipePath.lineTo(left, h * 0.65f)
            wipePath.close()
            canvas.drawPath(wipePath, wipeBgPaint)

            val cx = left + w * 0.5f
            val cy = h * 0.65f
            val s = 6f * density
            canvas.drawLine(cx - s, cy - s * 0.4f, cx, cy + s * 0.5f, wipeChevronPaint)
            canvas.drawLine(cx, cy + s * 0.5f, cx + s, cy - s * 0.4f, wipeChevronPaint)
        }

        private fun hitTestIndex(x: Float): Int {
            if (tabs.isEmpty()) return -1
            val contentX = x + scrollOffsetPx
            if (contentX < 0f) return -1
            val idx = (contentX / slotStridePx).toInt()
            return if (idx in tabs.indices) idx else -1
        }

        private fun recycleTracker() {
            velocityTracker?.recycle()
            velocityTracker = null
        }

        override fun onDetachedFromWindow() {
            removeCallbacks(longPressRunnable)
            recycleTracker()
            super.onDetachedFromWindow()
        }

        override fun performClick(): Boolean {
            super.performClick()
            if (touchedIndex in tabs.indices) {
                callbacks.onSelectTab(tabs[touchedIndex].id)
            }
            return true
        }

        override fun onTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    scroller.forceFinished(true)
                    recycleTracker()
                    velocityTracker = VelocityTracker.obtain().apply { addMovement(ev) }
                    activePointerId = ev.getPointerId(0)
                    downX = ev.x
                    downY = ev.y
                    lastX = ev.x
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    minRawY = downRawY
                    topAnchorX = downRawX
                    maxRawXAfterTop = downRawX
                    wipeTabId = -1L
                    wipeProgress = 0f
                    touchedIndex = hitTestIndex(ev.x)
                    touchMode = TouchMode.WAIT_SLOP
                    if (touchedIndex >= 0) {
                        postDelayed(longPressRunnable, ViewConfiguration.getLongPressTimeout().toLong())
                    }
                    return true
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    removeCallbacks(longPressRunnable)
                    recycleTracker()
                    touchMode = TouchMode.ABORTED
                    wipeTabId = -1L
                    wipeProgress = 0f
                    invalidate()
                    return false
                }
                MotionEvent.ACTION_MOVE -> {
                    velocityTracker?.addMovement(ev)
                    if (touchMode == TouchMode.ABORTED || touchMode == TouchMode.LONG_PRESSED) {
                        return false
                    }
                    val pIdx = ev.findPointerIndex(activePointerId)
                    if (pIdx < 0) {
                        touchMode = TouchMode.ABORTED
                        return false
                    }
                    val curX = ev.getX(pIdx)
                    val dxRaw = ev.rawX - downRawX
                    val dyRaw = ev.rawY - downRawY

                    if (touchMode == TouchMode.WAIT_SLOP && (abs(dxRaw) > touchSlop || abs(dyRaw) > touchSlop)) {
                        removeCallbacks(longPressRunnable)
                        if (touchedIndex >= 0 && abs(dyRaw) > abs(dxRaw) * 1.4f) {
                            touchMode = TouchMode.VERTICAL_DRAG
                            parent?.requestDisallowInterceptTouchEvent(true)
                        } else {
                            touchMode = TouchMode.HORIZONTAL_SCROLL
                            lastX = curX
                            parent?.requestDisallowInterceptTouchEvent(true)
                        }
                    }

                    if (touchMode == TouchMode.HORIZONTAL_SCROLL) {
                        val deltaX = lastX - curX
                        lastX = curX
                        val next = (scrollOffsetPx + deltaX).coerceIn(0f, maxScrollPx())
                        if (next != scrollOffsetPx) {
                            scrollOffsetPx = next
                            invalidate()
                        }
                        return true
                    }

                    if (touchMode == TouchMode.VERTICAL_DRAG) {
                        if (ev.rawY < minRawY) {
                            minRawY = ev.rawY
                            topAnchorX = ev.rawX
                            maxRawXAfterTop = ev.rawX
                        } else if (ev.rawX > maxRawXAfterTop) {
                            maxRawXAfterTop = ev.rawX
                        }
                        if (dyRaw > 0 && touchedIndex in tabs.indices) {
                            wipeTabId = tabs[touchedIndex].id
                            wipeProgress = (dyRaw / flickThresholdPx).coerceIn(0f, 1f)
                        } else {
                            wipeTabId = -1L
                            wipeProgress = 0f
                        }
                        invalidate()
                        return true
                    }
                }
                MotionEvent.ACTION_UP -> {
                    removeCallbacks(longPressRunnable)
                    val dxRaw = ev.rawX - downRawX
                    val dyRaw = ev.rawY - downRawY
                    val upTravel = downRawY - minRawY
                    val endMaxX = max(maxRawXAfterTop, ev.rawX)
                    val rightAfterUp = endMaxX - topAnchorX
                    val mode = touchMode
                    val idx = touchedIndex

                    wipeTabId = -1L
                    wipeProgress = 0f
                    touchMode = TouchMode.IDLE
                    activePointerId = MotionEvent.INVALID_POINTER_ID

                    if (mode == TouchMode.HORIZONTAL_SCROLL) {
                        velocityTracker?.let { vt ->
                            vt.addMovement(ev)
                            vt.computeCurrentVelocity(1000, maxFlingVelocity.toFloat())
                            val vx = vt.xVelocity.toInt()
                            if (abs(vx) > minFlingVelocity) {
                                scroller.fling(
                                    scrollOffsetPx.toInt(),
                                    0,
                                    -vx,
                                    0,
                                    0,
                                    maxScrollPx().toInt(),
                                    0,
                                    0,
                                )
                                postInvalidateOnAnimation()
                            }
                        }
                        recycleTracker()
                        invalidate()
                        return true
                    }

                    recycleTracker()
                    invalidate()

                    if (mode == TouchMode.VERTICAL_DRAG && idx in tabs.indices) {
                        if (upTravel > flickThresholdPx && rightAfterUp > flickThresholdPx) {
                            // Sleipnir tab card up->right flick -> New Tab
                            callbacks.onNewTab()
                        } else if (dyRaw > flickThresholdPx && abs(dyRaw) > abs(dxRaw) * 1.4f) {
                            callbacks.onCloseTab(tabs[idx].id)
                        } else if (dyRaw < -flickThresholdPx && abs(dyRaw) > abs(dxRaw) * 1.4f) {
                            callbacks.onShowGroupDialog()
                        }
                        return true
                    }

                    if (mode == TouchMode.WAIT_SLOP && abs(dxRaw) < touchSlop && abs(dyRaw) < touchSlop && idx in tabs.indices) {
                        performClick()
                        touchedIndex = -1
                        return true
                    }
                    touchedIndex = -1
                }
                MotionEvent.ACTION_CANCEL -> {
                    removeCallbacks(longPressRunnable)
                    recycleTracker()
                    wipeTabId = -1L
                    wipeProgress = 0f
                    touchMode = TouchMode.IDLE
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                    invalidate()
                }
            }
            return true
        }
    }
}
