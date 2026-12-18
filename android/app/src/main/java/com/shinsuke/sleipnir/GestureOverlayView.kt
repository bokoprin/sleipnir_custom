package com.shinsuke.sleipnir

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.SystemClock
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.FrameLayout
import kotlin.math.abs

class GestureOverlayView(
    context: Context,
    private val canScrollHorizontally: (direction: Int) -> Boolean,
    private val onGestureAction: (action: String, label: String) -> Unit,
) : FrameLayout(context) {

    var gestureEnabled: Boolean = true
        set(value) {
            field = value
            if (!value) {
                resetTracking(keepDedicated = false)
            }
        }

    private val density = resources.displayMetrics.density
    private val scaledDensity = resources.displayMetrics.scaledDensity
    private val edgeWidthPx = 40f * density
    private val minSampleDistSqPx = (6f * density) * (6f * density)
    private val swipeTriggerPx = 48f * density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()

    private val path = Path()
    private val pointsDp = ArrayList<Float>(128)

    private var trackingPointer = false
    private var gestureCaptured = false
    private var dedicatedMode = false
    private var multiTouchAborted = false
    private var overflowAborted = false
    private var startedAtEdge = false
    private var seenS = false
    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private var startX = 0f
    private var startY = 0f
    private var lastSampleX = 0f
    private var lastSampleY = 0f
    private var currentPattern = ""
    private var currentAction = "none"
    private var currentLabel = ""

    private val dedicatedBgPaint = Paint().apply {
        color = Color.argb(130, 0, 0, 0)
        style = Paint.Style.FILL
    }

    private val dedicatedTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#80D8FF")
        textSize = 14f * scaledDensity
        textAlign = Paint.Align.CENTER
    }

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#00E5FF")
        style = Paint.Style.STROKE
        strokeWidth = 5f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val hudBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(220, 24, 28, 34)
        style = Paint.Style.FILL
    }

    private val hudBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#00B0FF")
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
    }

    private val hudTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 18f * scaledDensity
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    private val hudSubPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#80D8FF")
        textSize = 13f * scaledDensity
        textAlign = Paint.Align.CENTER
    }

    init {
        setWillNotDraw(false)
    }

    fun isDedicatedMode(): Boolean = dedicatedMode

    fun enterDedicatedGestureMode() {
        if (!gestureEnabled) return
        dedicatedMode = !dedicatedMode
        invalidate()
    }

    fun exitDedicatedGestureMode() {
        if (dedicatedMode) {
            dedicatedMode = false
            invalidate()
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (!gestureEnabled && !dedicatedMode) {
            return super.dispatchTouchEvent(ev)
        }

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                multiTouchAborted = false
                overflowAborted = false
                seenS = false
                activePointerId = ev.getPointerId(0)
                startX = ev.x
                startY = ev.y
                startedAtEdge = width > 0 && (startX <= edgeWidthPx || startX >= width - edgeWidthPx)
                lastSampleX = startX
                lastSampleY = startY
                trackingPointer = true
                gestureCaptured = false
                path.reset()
                path.moveTo(startX, startY)
                pointsDp.clear()
                pointsDp.add(startX / density)
                pointsDp.add(startY / density)
                currentPattern = ""
                currentAction = "none"
                currentLabel = ""

                if (dedicatedMode) {
                    gestureCaptured = true
                    invalidate()
                    return true
                }
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                // Multi-touch (pinch zoom, etc.): abort gesture even if already captured
                multiTouchAborted = true
                resetTracking(keepDedicated = false)
                return super.dispatchTouchEvent(ev)
            }

            MotionEvent.ACTION_MOVE -> {
                if (multiTouchAborted || overflowAborted || !trackingPointer) {
                    return super.dispatchTouchEvent(ev)
                }
                val idx = ev.findPointerIndex(activePointerId)
                if (idx < 0) {
                    return super.dispatchTouchEvent(ev)
                }
                val x = ev.getX(idx)
                val y = ev.getY(idx)
                val added = addPoint(x, y)
                if (overflowAborted) {
                    resetTracking(keepDedicated = false)
                    return super.dispatchTouchEvent(ev)
                }

                if (gestureCaptured) {
                    if (added) updateRecognition()
                    invalidate()
                    return true
                }

                val dx = x - startX
                val dy = y - startY
                val distSq = dx * dx + dy * dy
                if (distSq > touchSlop * touchSlop) {
                    if (added) updateRecognition()

                    // Only capture in normal browsing for:
                    // 1) Assigned non-vertical compound gestures (e.g. DR, UR, UL, DL, DRU, CIRCLE, S)
                    val isVerticalOnly = currentPattern.isNotEmpty() && currentPattern.all { it == 'U' || it == 'D' }
                    val isAssignedCompound = (currentPattern == "S" || (currentPattern.length >= 2 && !isVerticalOnly)) &&
                        currentAction != "none"

                    // 2) Edge horizontal TouchPaging swipe when WebView cannot scroll horizontally
                    val isEdgeHorizontalSwipe = startedAtEdge &&
                        abs(dx) >= swipeTriggerPx &&
                        abs(dx) > abs(dy) * 2.2f &&
                        !canScrollHorizontally(if (dx > 0) -1 else 1)

                    if (isAssignedCompound || isEdgeHorizontalSwipe) {
                        captureGestureAndCancelChild(ev)
                        invalidate()
                        return true
                    }
                }
            }

            MotionEvent.ACTION_UP -> {
                val allReleased = ev.pointerCount <= 1
                if (multiTouchAborted || overflowAborted) {
                    if (allReleased) {
                        multiTouchAborted = false
                        overflowAborted = false
                    }
                    resetTracking(keepDedicated = false)
                    return super.dispatchTouchEvent(ev)
                }
                val idx = ev.findPointerIndex(activePointerId)
                if (idx >= 0) {
                    addPoint(ev.getX(idx), ev.getY(idx))
                }
                if (overflowAborted) {
                    overflowAborted = false
                    resetTracking(keepDedicated = false)
                    return super.dispatchTouchEvent(ev)
                }
                if (gestureCaptured) {
                    val res = RustBridge.recognizeGesture(pointsDp.toFloatArray())
                    val wasDedicated = dedicatedMode
                    val hadSeenS = seenS
                    resetTracking(keepDedicated = false)
                    val blockedFallbackClose = hadSeenS &&
                        (res.action == "close_tab" || res.action == "close_all_tabs")
                    if (!blockedFallbackClose && res.action != "none" && res.pattern.isNotEmpty()) {
                        onGestureAction(res.action, res.label)
                    } else if (wasDedicated) {
                        invalidate()
                    }
                    return true
                } else if (trackingPointer && pointsDp.size >= 8) {
                    // M-1: Recognize gestures completed right on ACTION_UP
                    val res = RustBridge.recognizeGesture(pointsDp.toFloatArray())
                    val isVerticalOnly = res.pattern.isNotEmpty() && res.pattern.all { it == 'U' || it == 'D' }
                    val canTrigger = (res.pattern == "S" || (res.pattern.length >= 2 && !isVerticalOnly)) &&
                        res.action != "none"
                    val blockedFallbackClose = seenS &&
                        (res.action == "close_tab" || res.action == "close_all_tabs")
                    if (canTrigger && !blockedFallbackClose) {
                        captureGestureAndCancelChild(ev)
                        resetTracking(keepDedicated = false)
                        onGestureAction(res.action, res.label)
                        return true
                    }
                }
                resetTracking(keepDedicated = false)
            }

            MotionEvent.ACTION_CANCEL -> {
                multiTouchAborted = false
                overflowAborted = false
                if (gestureCaptured) {
                    resetTracking(keepDedicated = false)
                    return true
                }
                resetTracking(keepDedicated = false)
            }
        }

        return super.dispatchTouchEvent(ev)
    }

    private fun captureGestureAndCancelChild(currentEv: MotionEvent) {
        gestureCaptured = true
        parent?.requestDisallowInterceptTouchEvent(true)
        val now = SystemClock.uptimeMillis()
        val cancelEv = MotionEvent.obtain(
            now,
            now,
            MotionEvent.ACTION_CANCEL,
            currentEv.x,
            currentEv.y,
            0,
        )
        super.dispatchTouchEvent(cancelEv)
        cancelEv.recycle()
    }

    private fun addPoint(x: Float, y: Float): Boolean {
        val dx = x - lastSampleX
        val dy = y - lastSampleY
        if (dx * dx + dy * dy < minSampleDistSqPx) {
            return false
        }
        if (pointsDp.size >= 512) {
            overflowAborted = true
            return false
        }
        path.lineTo(x, y)
        lastSampleX = x
        lastSampleY = y
        pointsDp.add(x / density)
        pointsDp.add(y / density)
        return true
    }

    private fun updateRecognition() {
        if (pointsDp.size < 4) return
        val res = RustBridge.recognizeGesture(pointsDp.toFloatArray())
        currentPattern = res.pattern
        currentAction = res.action
        currentLabel = res.label
        if (currentPattern == "S") {
            seenS = true
        }
    }

    private fun resetTracking(keepDedicated: Boolean) {
        trackingPointer = false
        gestureCaptured = false
        if (!keepDedicated) dedicatedMode = false
        startedAtEdge = false
        seenS = false
        activePointerId = MotionEvent.INVALID_POINTER_ID
        path.reset()
        pointsDp.clear()
        currentPattern = ""
        currentAction = "none"
        currentLabel = ""
        invalidate()
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)

        if (dedicatedMode) {
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), dedicatedBgPaint)
            if (!trackingPointer) {
                canvas.drawText(
                    "画面をなぞってジェスチャーを入力",
                    width / 2f,
                    height * 0.40f,
                    dedicatedTextPaint,
                )
                canvas.drawText(
                    "↓→ 閉じる / ↑→ 戻る / S 検索 / ○ 更新",
                    width / 2f,
                    height * 0.40f + 22f * density,
                    dedicatedTextPaint,
                )
            }
        }

        if (gestureCaptured) {
            canvas.drawPath(path, linePaint)
            if (currentPattern.isNotEmpty()) {
                val boxW = 220f * density
                val boxH = 74f * density
                val cx = width / 2f
                val cy = height * 0.35f
                val rect = RectF(cx - boxW / 2f, cy - boxH / 2f, cx + boxW / 2f, cy + boxH / 2f)
                canvas.drawRoundRect(rect, 14f * density, 14f * density, hudBgPaint)
                canvas.drawRoundRect(rect, 14f * density, 14f * density, hudBorderPaint)
                canvas.drawText(currentLabel, cx, cy - 2f * density, hudTextPaint)
                canvas.drawText(formatPatternArrows(currentPattern), cx, cy + 22f * density, hudSubPaint)
            }
        }
    }

    companion object {
        fun formatPatternArrows(pattern: String): String {
            if (pattern == "CIRCLE") return "↻ (時計回り円)"
            if (pattern == "S") return "S (S字)"
            return pattern.map {
                when (it) {
                    'U' -> "↑"
                    'D' -> "↓"
                    'L' -> "←"
                    'R' -> "→"
                    else -> it.toString()
                }
            }.joinToString(" ")
        }
    }
}
