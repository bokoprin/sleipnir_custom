package com.shinsuke.sleipnir

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.OverScroller
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs

/**
 * Zero-dependency, 120fps native image viewer overlay placed directly inside MainActivity's root FrameLayout.
 * Features:
 * - Instant 2-stage display (preview -> highRes/original swap preserving zoom/pan).
 * - Strict 3-slot ring buffer via TileBitmapDecoder (Hardware ImageDecoder + BitmapRegionDecoder > 2.0x).
 * - Pinch zoom, double-tap zoom, edge-aware horizontal paging, vertical drag-to-dismiss.
 * - postOnAnimation()-synchronized OverScroller; zero invalidate() while idle.
 */
class NativeImageViewerOverlay(
    context: Context,
    private val onSaveImage: (url: String, referer: String?) -> Unit,
    private val onSaveAndEngage: (url: String, referer: String?, site: ViewerSite, itemId: String?, sourceTabId: Long) -> Unit,
    private val onClosed: () -> Unit,
) : FrameLayout(context) {

    private val density = resources.displayMetrics.density
    private val screenW = resources.displayMetrics.widthPixels.coerceAtLeast(720)
    private val screenH = resources.displayMetrics.heightPixels.coerceAtLeast(1280)

    private var pages: List<ViewerPage> = emptyList()
    private var currentIndex: Int = 0
    private var currentArtworkId: String? = null
    private var currentSite: ViewerSite = ViewerSite.NONE
    private var sourceTabId: Long = -1L
    private var lastEngageClickMs: Long = 0L
    private var pageReferer: String? = null
    private var preferOriginal: Boolean = false
    private var uiVisible: Boolean = true
    private var bgAlpha: Int = 255
    private var pendingReveal: Boolean = false
    private val revealTimeoutRunnable = Runnable {
        if (pendingReveal) {
            revealNow()
        }
    }

    private val decoder: TileBitmapDecoder
    private val canvasView: ZoomableImageCanvas
    private val topBar: LinearLayout
    private val pageCounterTv: TextView
    private val bottomBar: LinearLayout
    private val qualityBtn: TextView
    private val saveEngageBtn: TextView

    val isOpen: Boolean
        get() = visibility == View.VISIBLE || pendingReveal

    init {
        visibility = View.GONE
        elevation = 16f * density
        isClickable = true
        isFocusable = true
        setBackgroundColor(Color.BLACK)

        decoder = TileBitmapDecoder(
            screenW = screenW,
            screenH = screenH,
            onSlotUpdated = ::handleSlotUpdated,
            onTileUpdated = ::handleTileUpdated,
        )

        canvasView = ZoomableImageCanvas(context)
        addView(canvasView, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // Top translucent bar: page counter + close button
        topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.argb(150, 0, 0, 0))
            setPadding((16 * density).toInt(), (10 * density).toInt(), (8 * density).toInt(), (10 * density).toInt())
        }
        pageCounterTv = TextView(context).apply {
            textSize = 15f
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val closeBtn = TextView(context).apply {
            text = "✕"
            textSize = 20f
            setTextColor(Color.WHITE)
            setPadding((16 * density).toInt(), (6 * density).toInt(), (16 * density).toInt(), (6 * density).toInt())
            setOnClickListener { close() }
        }
        topBar.addView(pageCounterTv)
        topBar.addView(closeBtn)
        addView(
            topBar,
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP),
        )

        // Bottom translucent bar: quality toggle + save image
        bottomBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.argb(150, 0, 0, 0))
            setPadding((16 * density).toInt(), (10 * density).toInt(), (16 * density).toInt(), (10 * density).toInt())
        }
        qualityBtn = TextView(context).apply {
            text = "標準"
            textSize = 14f
            setTextColor(Color.parseColor("#80D8FF"))
            setPadding((18 * density).toInt(), (8 * density).toInt(), (18 * density).toInt(), (8 * density).toInt())
            setOnClickListener {
                preferOriginal = !preferOriginal
                text = if (preferOriginal) "原寸" else "標準"
                decoder.setPreferOriginal(preferOriginal, currentIndex)
                Toast.makeText(
                    context,
                    if (preferOriginal) "原寸モード ON" else "標準高画質モード",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
        val saveBtn = TextView(context).apply {
            text = "保存"
            textSize = 14f
            setTextColor(Color.WHITE)
            setPadding((22 * density).toInt(), (8 * density).toInt(), (22 * density).toInt(), (8 * density).toInt())
            setOnClickListener {
                val p = pages.getOrNull(currentIndex) ?: return@setOnClickListener
                onSaveImage(p.origUrl, pageReferer)
            }
        }
        saveEngageBtn = TextView(context).apply {
            text = "保存+♥"
            textSize = 14f
            setTextColor(Color.parseColor("#FF80AB"))
            visibility = View.GONE
            setPadding((18 * density).toInt(), (8 * density).toInt(), (18 * density).toInt(), (8 * density).toInt())
            setOnClickListener {
                val now = android.os.SystemClock.uptimeMillis()
                if (now - lastEngageClickMs < 1000L) return@setOnClickListener
                val p = pages.getOrNull(currentIndex) ?: return@setOnClickListener
                lastEngageClickMs = now
                onSaveAndEngage(p.origUrl, pageReferer, currentSite, currentArtworkId, sourceTabId)
            }
        }
        bottomBar.addView(qualityBtn)
        bottomBar.addView(saveBtn)
        bottomBar.addView(saveEngageBtn)
        addView(
            bottomBar,
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM),
        )

        setOnApplyWindowInsetsListener { _, insets ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val sys = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                topBar.setPadding(
                    (16 * density).toInt() + sys.left,
                    (10 * density).toInt() + sys.top,
                    (8 * density).toInt() + sys.right,
                    (10 * density).toInt(),
                )
                bottomBar.setPadding(
                    (16 * density).toInt() + sys.left,
                    (10 * density).toInt(),
                    (16 * density).toInt() + sys.right,
                    (10 * density).toInt() + sys.bottom,
                )
            }
            insets
        }
    }

    fun open(
        newPages: List<ViewerPage>,
        startIndex: Int,
        referer: String?,
        artworkId: String? = null,
        site: ViewerSite = ViewerSite.NONE,
        sourceTabId: Long = -1L,
    ) {
        if (newPages.isEmpty()) return
        removeCallbacks(revealTimeoutRunnable)
        pages = newPages
        currentIndex = startIndex.coerceIn(0, newPages.lastIndex)
        currentArtworkId = artworkId
        currentSite = site
        this.sourceTabId = sourceTabId
        lastEngageClickMs = 0L
        pageReferer = referer
        when (site) {
            ViewerSite.X -> {
                saveEngageBtn.text = "保存+♥🔁"
                saveEngageBtn.visibility = View.VISIBLE
            }
            ViewerSite.PIXIV -> {
                saveEngageBtn.text = "保存+♥"
                saveEngageBtn.visibility = View.VISIBLE
            }
            ViewerSite.NONE -> {
                saveEngageBtn.visibility = View.GONE
            }
        }
        bgAlpha = 255
        setBackgroundColor(Color.BLACK)
        uiVisible = true
        topBar.visibility = View.VISIBLE
        bottomBar.visibility = View.VISIBLE
        updateCounter()
        canvasView.resetTransform()
        pendingReveal = true
        decoder.setPages(newPages, currentIndex, preferOriginal)
        if (decoder.getSlot(currentIndex)?.bestBitmap() != null) {
            revealNow()
        } else {
            postDelayed(revealTimeoutRunnable, 350L)
        }
    }

    private fun revealNow() {
        removeCallbacks(revealTimeoutRunnable)
        pendingReveal = false
        visibility = View.VISIBLE
        requestApplyInsets()
        canvasView.invalidate()
    }

    /**
     * Seamlessly upgrades the page list (e.g. after Pixiv /ajax/illust/<id>/pages completes).
     * Rejects stale responses whose `artworkId` does not match the active viewer session.
     */
    fun updatePages(newPages: List<ViewerPage>, artworkId: String? = null, selectedIndex: Int? = null) {
        if (!isOpen || newPages.isEmpty()) return
        if (currentArtworkId != null && artworkId != null && currentArtworkId != artworkId) return
        pages = newPages
        currentIndex = (selectedIndex ?: currentIndex).coerceIn(0, newPages.lastIndex)
        updateCounter()
        decoder.setPages(newPages, currentIndex, preferOriginal)
        canvasView.invalidate()
    }

    fun close() {
        if (!isOpen) return
        removeCallbacks(revealTimeoutRunnable)
        pendingReveal = false
        visibility = View.GONE
        pages = emptyList()
        pageReferer = null
        currentArtworkId = null
        currentSite = ViewerSite.NONE
        sourceTabId = -1L
        lastEngageClickMs = 0L
        canvasView.resetTransform()
        decoder.clearAll()
        onClosed()
    }

    fun trimMemory(aggressive: Boolean) {
        if (!isOpen || aggressive) {
            decoder.clearAll()
        }
    }

    fun onHostResume() {
        if (isOpen && pages.isNotEmpty() && decoder.getSlot(currentIndex) == null) {
            decoder.setPages(pages, currentIndex, preferOriginal)
            canvasView.invalidate()
        }
    }

    private fun handleSlotUpdated(idx: Int) {
        if (pendingReveal && idx == currentIndex && decoder.getSlot(currentIndex)?.bestBitmap() != null) {
            revealNow()
            return
        }
        if (isOpen && idx in (currentIndex - 1)..(currentIndex + 1)) {
            canvasView.invalidate()
        }
    }

    private fun handleTileUpdated(idx: Int) {
        if (isOpen && idx == currentIndex) {
            canvasView.invalidate()
        }
    }

    fun destroy() {
        decoder.destroy()
    }

    private fun updateCounter() {
        pageCounterTv.text = "${currentIndex + 1} / ${pages.size}"
    }

    private fun toggleUiVisibility() {
        uiVisible = !uiVisible
        val targetVis = if (uiVisible) View.VISIBLE else View.GONE
        topBar.visibility = targetVis
        bottomBar.visibility = targetVis
    }

    private fun updateBackdropAlpha(alpha: Int) {
        bgAlpha = alpha.coerceIn(0, 255)
        setBackgroundColor(Color.argb(bgAlpha, 0, 0, 0))
    }

    private inner class ZoomableImageCanvas(context: Context) : View(context) {
        private var scale = 1f
        private var panX = 0f
        private var panY = 0f
        private var pageOffsetX = 0f
        private var dismissOffsetY = 0f
        private var isScaling = false
        private var draggingDismiss = false
        private var draggingPage = false
        private var tileScheduled = false

        private val minScale = 1f
        private val maxScale = 6f
        private val dismissThresholdPx = 120f * density
        private val pageThresholdRatio = 0.22f

        private val scroller = OverScroller(context)
        private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
        private val drawRect = RectF()
        private val tileDstRect = RectF()

        private var zoomAnimStart = 0L
        private var zoomAnimActive = false
        private var zoomFromScale = 1f
        private var zoomToScale = 1f
        private var zoomFromPanX = 0f
        private var zoomFromPanY = 0f
        private var zoomToPanX = 0f
        private var zoomToPanY = 0f

        private val tileRequestRunnable = Runnable {
            tileScheduled = false
            if (scale > 2.0f && isOpen) {
                requestTileForCurrentViewport()
            }
        }

        private val animTick = object : Runnable {
            override fun run() {
                var running = false
                if (zoomAnimActive) {
                    val elapsed = (android.os.SystemClock.uptimeMillis() - zoomAnimStart).coerceAtLeast(0L)
                    val t = (elapsed / 200f).coerceIn(0f, 1f)
                    val eased = 1f - (1f - t) * (1f - t) * (1f - t)
                    scale = zoomFromScale + (zoomToScale - zoomFromScale) * eased
                    panX = zoomFromPanX + (zoomToPanX - zoomFromPanX) * eased
                    panY = zoomFromPanY + (zoomToPanY - zoomFromPanY) * eased
                    clampPan()
                    if (t >= 1f) {
                        zoomAnimActive = false
                        if (scale <= 1.01f) {
                            scale = 1f
                            panX = 0f
                            panY = 0f
                            decoder.clearTiles(currentIndex)
                        } else if (scale > 2.0f) {
                            scheduleTileRequest()
                        }
                    } else {
                        running = true
                    }
                }
                if (scroller.computeScrollOffset()) {
                    if (draggingPage) {
                        pageOffsetX = scroller.currX.toFloat()
                    } else if (scale > 1f) {
                        panX = scroller.currX.toFloat()
                        panY = scroller.currY.toFloat()
                        clampPan()
                    }
                    running = true
                } else if (draggingPage) {
                    draggingPage = false
                    pageOffsetX = 0f
                }
                invalidate()
                if (running) {
                    postOnAnimation(this)
                } else if (scale > 2.0f) {
                    scheduleTileRequest()
                }
            }
        }

        private val scaleDetector = ScaleGestureDetector(
            context,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                    isScaling = true
                    draggingDismiss = false
                    draggingPage = false
                    zoomAnimActive = false
                    scroller.forceFinished(true)
                    return true
                }

                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    val prev = scale
                    val next = (scale * detector.scaleFactor).coerceIn(minScale, maxScale)
                    val ratio = next / prev
                    val fx = detector.focusX - width / 2f
                    val fy = detector.focusY - height / 2f
                    panX = fx - (fx - panX) * ratio
                    panY = fy - (fy - panY) * ratio
                    scale = next
                    if (scale <= 1.01f) {
                        panX = 0f
                        panY = 0f
                        decoder.clearTiles(currentIndex)
                    } else {
                        clampPan()
                    }
                    invalidate()
                    return true
                }

                override fun onScaleEnd(detector: ScaleGestureDetector) {
                    isScaling = false
                    if (scale > 2.0f) {
                        scheduleTileRequest()
                    } else {
                        decoder.clearTiles(currentIndex)
                    }
                }
            },
        )

        private val gestureDetector = GestureDetector(
            context,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    toggleUiVisibility()
                    return true
                }

                override fun onDoubleTap(e: MotionEvent): Boolean {
                    scroller.forceFinished(true)
                    val target = if (scale > 1.25f) 1f else 2.5f
                    val fx = e.x - width / 2f
                    val fy = e.y - height / 2f
                    zoomFromScale = scale
                    zoomToScale = target
                    zoomFromPanX = panX
                    zoomFromPanY = panY
                    if (target == 1f) {
                        zoomToPanX = 0f
                        zoomToPanY = 0f
                    } else {
                        val ratio = target / scale
                        zoomToPanX = fx - (fx - panX) * ratio
                        zoomToPanY = fy - (fy - panY) * ratio
                    }
                    zoomAnimStart = android.os.SystemClock.uptimeMillis()
                    zoomAnimActive = true
                    postOnAnimation(animTick)
                    return true
                }

                override fun onScroll(
                    e1: MotionEvent?,
                    e2: MotionEvent,
                    distanceX: Float,
                    distanceY: Float,
                ): Boolean {
                    if (isScaling) return false
                    zoomAnimActive = false
                    if (scale <= 1.01f) {
                        if (!draggingPage && !draggingDismiss) {
                            if (abs(distanceY) > abs(distanceX) * 1.2f && (e2.y - (e1?.y ?: e2.y)) > 0f) {
                                draggingDismiss = true
                            } else {
                                draggingPage = true
                            }
                        }
                        if (draggingDismiss) {
                            dismissOffsetY = (dismissOffsetY - distanceY).coerceAtLeast(0f)
                            val frac = (dismissOffsetY / (height * 0.45f)).coerceIn(0f, 1f)
                            updateBackdropAlpha(((1f - frac * 0.75f) * 255).toInt())
                            invalidate()
                            return true
                        }
                        if (draggingPage) {
                            pageOffsetX -= distanceX
                            invalidate()
                            return true
                        }
                    } else {
                        val prevPanX = panX
                        panX -= distanceX
                        panY -= distanceY
                        clampPan()
                        // Edge handoff to neighbor page if horizontally pinned at edge
                        if (abs(panX - prevPanX) < 0.5f && abs(distanceX) > abs(distanceY) * 1.8f) {
                            pageOffsetX -= distanceX
                            draggingPage = true
                        }
                        invalidate()
                        return true
                    }
                    return false
                }

                override fun onFling(
                    e1: MotionEvent?,
                    e2: MotionEvent,
                    velocityX: Float,
                    velocityY: Float,
                ): Boolean {
                    if (isScaling) return false
                    if (draggingDismiss && velocityY > 1800f) {
                        close()
                        return true
                    }
                    if (scale > 1.01f && !draggingPage) {
                        val bounds = panBounds()
                        scroller.fling(
                            panX.toInt(),
                            panY.toInt(),
                            velocityX.toInt(),
                            velocityY.toInt(),
                            (-bounds.first).toInt(),
                            bounds.first.toInt(),
                            (-bounds.second).toInt(),
                            bounds.second.toInt(),
                        )
                        postOnAnimation(animTick)
                        return true
                    }
                    return false
                }
            },
        )

        fun resetTransform() {
            scroller.forceFinished(true)
            removeCallbacks(tileRequestRunnable)
            tileScheduled = false
            zoomAnimActive = false
            scale = 1f
            panX = 0f
            panY = 0f
            pageOffsetX = 0f
            dismissOffsetY = 0f
            draggingDismiss = false
            draggingPage = false
            updateBackdropAlpha(255)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            scaleDetector.onTouchEvent(event)
            gestureDetector.onTouchEvent(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    scroller.forceFinished(true)
                    removeCallbacks(tileRequestRunnable)
                    tileScheduled = false
                }
                MotionEvent.ACTION_CANCEL -> {
                    if (draggingDismiss) {
                        dismissOffsetY = 0f
                        updateBackdropAlpha(255)
                        draggingDismiss = false
                    }
                    if (draggingPage) {
                        draggingPage = false
                        pageOffsetX = 0f
                    }
                    invalidate()
                }
                MotionEvent.ACTION_UP -> {
                    if (draggingDismiss) {
                        if (dismissOffsetY > dismissThresholdPx) {
                            close()
                            return true
                        }
                        dismissOffsetY = 0f
                        updateBackdropAlpha(255)
                        draggingDismiss = false
                        invalidate()
                    }
                    if (draggingPage) {
                        val thresh = width * pageThresholdRatio
                        when {
                            pageOffsetX < -thresh && currentIndex < pages.lastIndex -> {
                                currentIndex++
                                onPageChanged()
                            }
                            pageOffsetX > thresh && currentIndex > 0 -> {
                                currentIndex--
                                onPageChanged()
                            }
                            else -> {
                                scroller.startScroll(pageOffsetX.toInt(), 0, (-pageOffsetX).toInt(), 0, 180)
                                postOnAnimation(animTick)
                            }
                        }
                    } else if (scale > 2.0f) {
                        scheduleTileRequest()
                    }
                }
            }
            return true
        }

        private fun onPageChanged() {
            resetTransform()
            updateCounter()
            decoder.focusIndex(currentIndex)
            invalidate()
        }

        private fun scheduleTileRequest() {
            if (tileScheduled) return
            tileScheduled = true
            postDelayed(tileRequestRunnable, 90L)
        }

        private fun computeFitRect(bmpW: Int, bmpH: Int, dst: RectF) {
            if (bmpW <= 0 || bmpH <= 0 || width <= 0 || height <= 0) {
                dst.setEmpty()
                return
            }
            val fitScale = minOf(width.toFloat() / bmpW, height.toFloat() / bmpH)
            val fw = bmpW * fitScale
            val fh = bmpH * fitScale
            val left = (width - fw) / 2f
            val top = (height - fh) / 2f
            dst.set(left, top, left + fw, top + fh)
        }

        private fun panBounds(): Pair<Float, Float> {
            val slot = decoder.getSlot(currentIndex) ?: return 0f to 0f
            val bmp = slot.bestBitmap() ?: return 0f to 0f
            computeFitRect(bmp.width, bmp.height, drawRect)
            val scaledW = drawRect.width() * scale
            val scaledH = drawRect.height() * scale
            val maxX = ((scaledW - width) / 2f).coerceAtLeast(0f)
            val maxY = ((scaledH - height) / 2f).coerceAtLeast(0f)
            return maxX to maxY
        }

        private fun clampPan() {
            val (maxX, maxY) = panBounds()
            panX = panX.coerceIn(-maxX, maxX)
            panY = panY.coerceIn(-maxY, maxY)
        }

        private fun requestTileForCurrentViewport() {
            val slot = decoder.getSlot(currentIndex) ?: return
            val bmp = slot.bestBitmap() ?: return
            computeFitRect(bmp.width, bmp.height, drawRect)
            if (drawRect.isEmpty) return

            val cx = width / 2f
            val cy = height / 2f
            val imgLeft = cx + (drawRect.left - cx) * scale + panX
            val imgTop = cy + (drawRect.top - cy) * scale + panY
            val imgW = drawRect.width() * scale
            val imgH = drawRect.height() * scale
            if (imgW <= 0f || imgH <= 0f) return

            val visL = ((0f - imgLeft) / imgW).coerceIn(0f, 1f)
            val visT = ((0f - imgTop) / imgH).coerceIn(0f, 1f)
            val visR = ((width - imgLeft) / imgW).coerceIn(0f, 1f)
            val visB = ((height - imgTop) / imgH).coerceIn(0f, 1f)
            if (visR > visL && visB > visT) {
                decoder.requestViewportTile(currentIndex, visL, visT, visR, visB)
            }
        }

        override fun onDraw(canvas: Canvas) {
            if (!isOpen) return

            // Draw neighbor page when dragging horizontally
            if (pageOffsetX < 0f && currentIndex < pages.lastIndex) {
                drawPageSlot(canvas, currentIndex + 1, pageOffsetX + width, 0f, 1f)
            } else if (pageOffsetX > 0f && currentIndex > 0) {
                drawPageSlot(canvas, currentIndex - 1, pageOffsetX - width, 0f, 1f)
            }

            // Draw current page
            drawPageSlot(canvas, currentIndex, pageOffsetX + panX, dismissOffsetY + panY, scale)
        }

        private fun drawPageSlot(canvas: Canvas, index: Int, tx: Float, ty: Float, s: Float) {
            val slot = decoder.getSlot(index) ?: return
            val bmp = slot.bestBitmap() ?: return
            if (bmp.isRecycled) return

            computeFitRect(bmp.width, bmp.height, drawRect)
            if (drawRect.isEmpty) return

            canvas.save()
            val cx = width / 2f
            val cy = height / 2f
            canvas.translate(tx, ty)
            canvas.scale(s, s, cx, cy)
            canvas.drawBitmap(bmp, null, drawRect, bitmapPaint)

            // Overlay high-resolution region tile when zoomed > 2.0x (single atomic snapshot read)
            if (index == currentIndex && s > 2.0f) {
                val frame = slot.tileFrame
                if (frame != null && !frame.bitmap.isRecycled && frame.originalWidth > 0 && frame.originalHeight > 0) {
                    val dw = drawRect.width()
                    val dh = drawRect.height()
                    val src = frame.srcRect
                    val ow = frame.originalWidth
                    val oh = frame.originalHeight
                    tileDstRect.set(
                        drawRect.left + (src.left.toFloat() / ow) * dw,
                        drawRect.top + (src.top.toFloat() / oh) * dh,
                        drawRect.left + (src.right.toFloat() / ow) * dw,
                        drawRect.top + (src.bottom.toFloat() / oh) * dh,
                    )
                    canvas.drawBitmap(frame.bitmap, null, tileDstRect, bitmapPaint)
                }
            }
            canvas.restore()
        }
    }
}
