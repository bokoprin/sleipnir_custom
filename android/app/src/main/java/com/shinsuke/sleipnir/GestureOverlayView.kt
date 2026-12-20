package com.shinsuke.sleipnir

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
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

    var onAnyTouchDown: (() -> Unit)? = null

    var gestureEnabled: Boolean = true
        set(value) {
            field = value
            if (!value) {
                clearFlashHud()
                resetTracking(keepDedicated = false)
            }
        }
    var gestureToggles: Map<String, Boolean> = emptyMap()
        set(value) {
            field = value
            if (!isToggleOn("edge_continuous_tab") && !isToggleOn("swipe_tab")) {
                stopContinuousSwitch()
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

    // Edge continuous tab switching state
    private var continuousDir = 0 // 1 = next_tab (swiped left), -1 = prev_tab (swiped right)
    private var continuousFiredOnce = false
    private var lastContinuousAction = ""
    private var continuousSessionGen = 0
    private val continuousHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val continuousRunnable = object : Runnable {
        override fun run() {
            val expectedGen = continuousSessionGen
            if (!gestureCaptured || continuousDir == 0 || !isToggleOn("edge_continuous_tab")) {
                stopContinuousSwitch()
                return
            }
            val act = if (continuousDir > 0) "next_tab" else "prev_tab"
            val lbl = if (continuousDir > 0) "次のタブ" else "前のタブ"
            continuousFiredOnce = true
            lastContinuousAction = act
            currentAction = act
            currentLabel = lbl
            currentPattern = if (continuousDir > 0) "L" else "R"
            onGestureAction(act, lbl)
            invalidate()
            if (gestureCaptured && continuousDir != 0 && expectedGen == continuousSessionGen && isToggleOn("edge_continuous_tab")) {
                continuousHandler.postDelayed(this, 380L)
            }
        }
    }

    // Post-trigger Sleipnir icon HUD flash & fade state
    private var flashAction = ""
    private var flashAlpha = 0f
    private var flashAnimator: ValueAnimator? = null

    // Reusable drawing objects to avoid per-frame allocations in dispatchDraw
    private val hudRect = RectF()
    private val hudShadowRect = RectF()
    private val tempRect = RectF()
    private val tempCardPath = Path()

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

    private val hudShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(70, 0, 0, 0)
        style = Paint.Style.FILL
    }

    private val hudBoxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(235, 46, 46, 46)
        style = Paint.Style.FILL
    }

    private val iconFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }

    private val iconStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val iconCutoutPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(46, 46, 46)
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val hudLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(220, 220, 225, 232)
        textSize = 12f * scaledDensity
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
            resetTracking(keepDedicated = false)
        }
    }

    private fun clearFlashHud() {
        flashAnimator?.cancel()
        flashAnimator = null
        flashAction = ""
        flashAlpha = 0f
        invalidate()
    }

    private fun isBlockedFallbackClose(res: GestureRecognitionResult, hadSeenS: Boolean): Boolean {
        return hadSeenS &&
            res.pattern != "S" &&
            (res.action == "close_tab" || res.action == "close_all_tabs")
    }

    private fun triggerFlashHud(action: String) {
        flashAnimator?.cancel()
        flashAction = action
        flashAlpha = 1f
        val anim = ValueAnimator.ofFloat(1f, 1f, 0f).apply {
            duration = 460L
            addUpdateListener { va ->
                flashAlpha = va.animatedValue as Float
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (flashAnimator === animation) {
                        flashAction = ""
                        flashAlpha = 0f
                        flashAnimator = null
                        invalidate()
                    }
                }
                override fun onAnimationCancel(animation: Animator) {
                    if (flashAnimator === animation) {
                        flashAction = ""
                        flashAlpha = 0f
                        flashAnimator = null
                    }
                }
            })
        }
        flashAnimator = anim
        anim.start()
    }

    override fun onDetachedFromWindow() {
        stopContinuousSwitch()
        clearFlashHud()
        resetTracking(keepDedicated = false)
        multiTouchAborted = false
        overflowAborted = false
        super.onDetachedFromWindow()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) {
            cancelAllGestures()
        }
    }

    fun cancelAllGestures() {
        val shouldCommit = continuousFiredOnce
        stopContinuousSwitch()
        clearFlashHud()
        resetTracking(keepDedicated = false)
        multiTouchAborted = false
        overflowAborted = false
        if (shouldCommit) {
            onGestureAction("commit_tab_state", "")
        }
    }

    private fun stopContinuousSwitch() {
        continuousSessionGen++
        continuousHandler.removeCallbacks(continuousRunnable)
        continuousDir = 0
        continuousFiredOnce = false
        lastContinuousAction = ""
    }

    private fun recognizeWithBounds(): GestureRecognitionResult {
        val wDp = if (width > 0) width / density else 360f
        val hDp = if (height > 0) height / density else 720f
        return RustBridge.recognizeGesture(pointsDp.toFloatArray(), wDp, hDp)
    }

    private fun isToggleOn(key: String): Boolean = gestureToggles[key] ?: true

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            onAnyTouchDown?.invoke()
        }
        if (!gestureEnabled && !dedicatedMode) {
            return super.dispatchTouchEvent(ev)
        }

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                stopContinuousSwitch()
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
                    flashAnimator?.cancel()
                    gestureCaptured = true
                    invalidate()
                    return true
                }
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                val wasCaptured = gestureCaptured
                multiTouchAborted = true
                resetTracking(keepDedicated = false)
                return if (wasCaptured) true else super.dispatchTouchEvent(ev)
            }

            MotionEvent.ACTION_MOVE -> {
                if (multiTouchAborted || overflowAborted || !trackingPointer) {
                    return if (gestureCaptured) true else super.dispatchTouchEvent(ev)
                }
                val idx = ev.findPointerIndex(activePointerId)
                if (idx < 0) {
                    val wasCaptured = gestureCaptured
                    resetTracking(keepDedicated = false)
                    return if (wasCaptured) true else super.dispatchTouchEvent(ev)
                }
                val x = ev.getX(idx)
                val y = ev.getY(idx)
                val added = addPoint(x, y)
                if (overflowAborted) {
                    val wasCaptured = gestureCaptured
                    resetTracking(keepDedicated = false)
                    return if (wasCaptured) true else super.dispatchTouchEvent(ev)
                }

                if (gestureCaptured) {
                    if (added && !continuousFiredOnce) updateRecognition()
                    // H-2: If waiting for continuous tab switch before first fire, cancel timer if gesture changed shape or reversed
                    if (continuousDir != 0 && !continuousFiredOnce) {
                        val dxNow = x - startX
                        val dyNow = y - startY
                        val stillHorizontal = abs(dxNow) > abs(dyNow) * 1.8f &&
                            ((continuousDir > 0 && dxNow < -20f * density) || (continuousDir < 0 && dxNow > 20f * density))
                        val turnedCompound = currentPattern.length >= 2 && currentPattern != "L" && currentPattern != "R"
                        if (!stillHorizontal || turnedCompound) {
                            stopContinuousSwitch()
                        }
                    }
                    invalidate()
                    return true
                }

                val dx = x - startX
                val dy = y - startY
                val distSq = dx * dx + dy * dy
                if (distSq > touchSlop * touchSlop) {
                    if (added) updateRecognition()

                    val isVerticalOnly = currentPattern.isNotEmpty() && currentPattern.all { it == 'U' || it == 'D' }
                    val isAssignedCompound = (currentPattern == "S" ||
                        currentPattern == "UD_BOTTOM" ||
                        currentPattern == "DIAG_TR" ||
                        currentPattern == "DIAG_BL" ||
                        (currentPattern.length >= 2 && !isVerticalOnly)) &&
                        currentAction != "none"

                    // H-4: Allow regular horizontal swipe anywhere when swipe_tab is ON, and continuous switch from edge
                    val canRegularSwipe = isToggleOn("swipe_tab") &&
                        abs(dx) >= 56f * density &&
                        abs(dx) > abs(dy) * 2.4f &&
                        !canScrollHorizontally(if (dx > 0) -1 else 1)
                    val canEdgeContinuous = startedAtEdge &&
                        isToggleOn("edge_continuous_tab") &&
                        abs(dx) >= swipeTriggerPx &&
                        abs(dx) > abs(dy) * 2.2f &&
                        !canScrollHorizontally(if (dx > 0) -1 else 1)

                    if (isAssignedCompound || canRegularSwipe || canEdgeContinuous) {
                        flashAnimator?.cancel()
                        captureGestureAndCancelChild(ev)
                        if (canEdgeContinuous && !isAssignedCompound) {
                            continuousDir = if (dx < 0) 1 else -1
                            continuousFiredOnce = false
                            continuousSessionGen++
                            continuousHandler.postDelayed(continuousRunnable, 420L)
                        }
                        invalidate()
                        return true
                    }
                }
            }

            MotionEvent.ACTION_UP -> {
                val allReleased = ev.pointerCount <= 1
                if (multiTouchAborted || overflowAborted) {
                    val wasCaptured = gestureCaptured
                    if (allReleased) {
                        multiTouchAborted = false
                        overflowAborted = false
                    }
                    resetTracking(keepDedicated = false)
                    return if (wasCaptured) true else super.dispatchTouchEvent(ev)
                }
                val idx = ev.findPointerIndex(activePointerId)
                if (idx >= 0) {
                    addPoint(ev.getX(idx), ev.getY(idx))
                }
                if (overflowAborted) {
                    val wasCaptured = gestureCaptured
                    overflowAborted = false
                    resetTracking(keepDedicated = false)
                    return if (wasCaptured) true else super.dispatchTouchEvent(ev)
                }
                if (gestureCaptured) {
                    val wasContinuousFired = continuousFiredOnce
                    val savedContinuousAct = lastContinuousAction
                    val res = recognizeWithBounds()
                    val wasDedicated = dedicatedMode
                    val hadSeenS = seenS
                    resetTracking(keepDedicated = false)
                    if (wasContinuousFired) {
                        triggerFlashHud(savedContinuousAct.takeIf { it.isNotEmpty() } ?: res.action)
                        onGestureAction("commit_tab_state", "")
                    } else if (!isBlockedFallbackClose(res, hadSeenS) && res.action != "none" && res.pattern.isNotEmpty()) {
                        triggerFlashHud(res.action)
                        onGestureAction(res.action, res.label)
                        if (res.action == "next_tab" || res.action == "prev_tab") {
                            onGestureAction("commit_tab_state", "")
                        }
                    } else if (wasDedicated) {
                        invalidate()
                    }
                    return true
                } else if (trackingPointer && pointsDp.size >= 4) {
                    // H-5: Support fast strokes (>= 2 points / 4 floats) completed right on ACTION_UP
                    val res = recognizeWithBounds()
                    val isVerticalOnly = res.pattern.isNotEmpty() && res.pattern.all { it == 'U' || it == 'D' }
                    val canTrigger = (res.pattern == "S" ||
                        res.pattern == "UD_BOTTOM" ||
                        res.pattern == "DIAG_TR" ||
                        res.pattern == "DIAG_BL" ||
                        (res.pattern.length >= 2 && !isVerticalOnly)) &&
                        res.action != "none"
                    if (canTrigger && !isBlockedFallbackClose(res, seenS)) {
                        captureGestureAndCancelChild(ev)
                        resetTracking(keepDedicated = false)
                        triggerFlashHud(res.action)
                        onGestureAction(res.action, res.label)
                        if (res.action == "next_tab" || res.action == "prev_tab") {
                            onGestureAction("commit_tab_state", "")
                        }
                        return true
                    }
                }
                resetTracking(keepDedicated = false)
            }

            MotionEvent.ACTION_CANCEL -> {
                val shouldCommit = continuousFiredOnce
                multiTouchAborted = false
                overflowAborted = false
                val wasCaptured = gestureCaptured
                resetTracking(keepDedicated = false)
                if (shouldCommit) {
                    onGestureAction("commit_tab_state", "")
                }
                if (wasCaptured) {
                    return true
                }
            }
        }

        return super.dispatchTouchEvent(ev)
    }

    private fun captureGestureAndCancelChild(currentEv: MotionEvent) {
        gestureCaptured = true
        parent?.requestDisallowInterceptTouchEvent(true)
        val now = SystemClock.uptimeMillis()
        val cancelEv = MotionEvent.obtain(
            currentEv.downTime,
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
        val res = recognizeWithBounds()
        currentPattern = res.pattern
        currentAction = res.action
        currentLabel = res.label
        if (currentPattern == "S") {
            seenS = true
        }
    }

    private fun resetTracking(keepDedicated: Boolean) {
        stopContinuousSwitch()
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
                    "↓→ 閉じる / ↑← 戻る / ↑→ 進む / S 検索",
                    width / 2f,
                    height * 0.40f + 22f * density,
                    dedicatedTextPaint,
                )
            }
        }

        if (gestureCaptured) {
            if (currentPattern.isNotEmpty() && currentAction != "none") {
                drawSleipnirIconHud(canvas, currentAction, currentLabel, 1f)
            }
        } else if (flashAlpha > 0f && flashAction.isNotEmpty()) {
            drawSleipnirIconHud(canvas, flashAction, "", flashAlpha)
        }
    }

    private fun drawSleipnirIconHud(
        canvas: Canvas,
        action: String,
        subLabel: String,
        alphaFactor: Float,
    ) {
        val boxSize = 166f * density
        val cx = width / 2f
        val cy = height * 0.46f
        val left = cx - boxSize / 2f
        val top = cy - boxSize / 2f
        hudRect.set(left, top, left + boxSize, top + boxSize)

        val a235 = (235 * alphaFactor).toInt().coerceIn(0, 255)
        val a255 = (255 * alphaFactor).toInt().coerceIn(0, 255)
        val a70 = (70 * alphaFactor).toInt().coerceIn(0, 255)

        hudShadowPaint.alpha = a70
        hudShadowRect.set(left + 2f * density, top + 4f * density, left + boxSize + 2f * density, top + boxSize + 4f * density)
        canvas.drawRoundRect(hudShadowRect, 4f * density, 4f * density, hudShadowPaint)

        hudBoxPaint.alpha = a235
        canvas.drawRoundRect(hudRect, 3f * density, 3f * density, hudBoxPaint)

        iconFillPaint.alpha = a255
        iconStrokePaint.alpha = a255
        iconCutoutPaint.alpha = a255

        val iconCy = if (subLabel.isNotEmpty()) cy - 8f * density else cy
        drawActionVectorIcon(canvas, action, cx, iconCy, 86f * density)

        if (subLabel.isNotEmpty()) {
            hudLabelPaint.alpha = (220 * alphaFactor).toInt().coerceIn(0, 255)
            canvas.drawText(subLabel, cx, top + boxSize - 12f * density, hudLabelPaint)
        }
    }

    private fun drawActionVectorIcon(
        canvas: Canvas,
        action: String,
        cx: Float,
        cy: Float,
        size: Float,
    ) {
        val half = size / 2f
        when (action) {
            "close_tab", "close_all_tabs" -> {
                // Sleipnir torn tab card on left jagged edge + dark 'X' inside
                val cardL = cx - half * 0.92f
                val cardR = cx + half * 0.92f
                val cardT = cy - half * 0.68f
                val cardB = cy + half * 0.68f
                val cardH = cardB - cardT
                val jag = half * 0.22f

                if (action == "close_all_tabs") {
                    // Back card hint
                    val off = 6f * density
                    tempRect.set(cardL + off, cardT - off, cardR + off, cardB - off)
                    iconStrokePaint.strokeWidth = 3.5f * density
                    canvas.drawRoundRect(tempRect, 3f * density, 3f * density, iconStrokePaint)
                }

                tempCardPath.reset()
                tempCardPath.apply {
                    moveTo(cardL, cardT)
                    lineTo(cardR - 3f * density, cardT)
                    quadTo(cardR, cardT, cardR, cardT + 3f * density)
                    lineTo(cardR, cardB - 3f * density)
                    quadTo(cardR, cardB, cardR - 3f * density, cardB)
                    lineTo(cardL, cardB)
                    // Jagged torn left edge (6 zigzags)
                    val steps = 6
                    for (i in steps downTo 1) {
                        val yMid = cardT + cardH * (i - 0.5f) / steps
                        val yTop = cardT + cardH * (i - 1f) / steps
                        lineTo(cardL + jag, yMid)
                        lineTo(cardL, yTop)
                    }
                    close()
                }
                canvas.save()
                canvas.rotate(4f, cx, cy)
                canvas.drawPath(tempCardPath, iconFillPaint)

                // Dark X inside the white card
                val xCx = cx + half * 0.14f
                val xS = half * 0.26f
                iconCutoutPaint.strokeWidth = 7f * density
                canvas.drawLine(xCx - xS, cy - xS, xCx + xS, cy + xS, iconCutoutPaint)
                canvas.drawLine(xCx + xS, cy - xS, xCx - xS, cy + xS, iconCutoutPaint)
                canvas.restore()
            }

            "focus_search", "find_in_page" -> {
                // Sleipnir large white magnifying glass
                val r = half * 0.56f
                val glassCx = cx - half * 0.14f
                val glassCy = cy - half * 0.14f
                iconStrokePaint.strokeWidth = 9.5f * density
                canvas.drawCircle(glassCx, glassCy, r, iconStrokePaint)
                val startOffset = r * 0.72f
                val endOffset = half * 0.95f
                canvas.drawLine(
                    glassCx + startOffset,
                    glassCy + startOffset,
                    cx + endOffset * 0.85f,
                    cy + endOffset * 0.85f,
                    iconStrokePaint,
                )
            }

            "go_back", "go_forward" -> {
                val dir = if (action == "go_back") -1f else 1f
                iconStrokePaint.strokeWidth = 9.5f * density
                canvas.drawLine(cx - half * 0.75f, cy, cx + half * 0.75f, cy, iconStrokePaint)
                val tipX = cx + dir * half * 0.75f
                val wingX = tipX - dir * half * 0.48f
                canvas.drawLine(wingX, cy - half * 0.48f, tipX, cy, iconStrokePaint)
                canvas.drawLine(wingX, cy + half * 0.48f, tipX, cy, iconStrokePaint)
            }

            "next_tab", "prev_tab" -> {
                val dir = if (action == "next_tab") 1f else -1f
                iconStrokePaint.strokeWidth = 8.5f * density
                for (k in 0..1) {
                    val offset = if (k == 0) -half * 0.25f else half * 0.25f
                    val tipX = cx + offset + dir * half * 0.28f
                    val baseX = cx + offset - dir * half * 0.22f
                    canvas.drawLine(baseX, cy - half * 0.48f, tipX, cy, iconStrokePaint)
                    canvas.drawLine(baseX, cy + half * 0.48f, tipX, cy, iconStrokePaint)
                }
            }

            "reload", "reload_group", "restore_closed_tab" -> {
                val r = half * 0.65f
                tempRect.set(cx - r, cy - r, cx + r, cy + r)
                iconStrokePaint.strokeWidth = 9f * density
                if (action == "reload" || action == "reload_group") {
                    canvas.drawArc(tempRect, -50f, 290f, false, iconStrokePaint)
                    val ax = cx + r * 0.68f
                    val ay = cy - r * 0.72f
                    canvas.drawLine(ax - 12f * density, ay + 2f * density, ax, ay, iconStrokePaint)
                    canvas.drawLine(ax - 2f * density, ay - 12f * density, ax, ay, iconStrokePaint)
                    if (action == "reload_group") {
                        val r2 = half * 0.36f
                        tempRect.set(cx - r2, cy - r2, cx + r2, cy + r2)
                        iconStrokePaint.strokeWidth = 6.5f * density
                        canvas.drawArc(tempRect, -40f, 280f, false, iconStrokePaint)
                    }
                } else {
                    canvas.drawArc(tempRect, 230f, -290f, false, iconStrokePaint)
                    val ax = cx - r * 0.68f
                    val ay = cy - r * 0.72f
                    canvas.drawLine(ax + 12f * density, ay + 2f * density, ax, ay, iconStrokePaint)
                    canvas.drawLine(ax + 2f * density, ay - 12f * density, ax, ay, iconStrokePaint)
                }
            }

            "open_bookmarks" -> {
                // Big 5-pointed star
                tempCardPath.reset()
                val outerR = half * 0.85f
                val innerR = half * 0.38f
                for (i in 0 until 10) {
                    val rad = Math.toRadians((-90 + i * 36).toDouble())
                    val r = if (i % 2 == 0) outerR else innerR
                    val px = cx + (r * Math.cos(rad)).toFloat()
                    val py = cy + (r * Math.sin(rad)).toFloat()
                    if (i == 0) tempCardPath.moveTo(px, py) else tempCardPath.lineTo(px, py)
                }
                tempCardPath.close()
                canvas.drawPath(tempCardPath, iconFillPaint)
            }

            "enter_fullscreen" -> {
                iconStrokePaint.strokeWidth = 7.5f * density
                val b = half * 0.75f
                val arm = half * 0.36f
                // 4 corners pointing outward
                canvas.drawLine(cx - b, cy - b, cx - b + arm, cy - b, iconStrokePaint)
                canvas.drawLine(cx - b, cy - b, cx - b, cy - b + arm, iconStrokePaint)
                canvas.drawLine(cx + b, cy - b, cx + b - arm, cy - b, iconStrokePaint)
                canvas.drawLine(cx + b, cy - b, cx + b, cy - b + arm, iconStrokePaint)
                canvas.drawLine(cx - b, cy + b, cx - b + arm, cy + b, iconStrokePaint)
                canvas.drawLine(cx - b, cy + b, cx - b, cy + b - arm, iconStrokePaint)
                canvas.drawLine(cx + b, cy + b, cx + b - arm, cy + b, iconStrokePaint)
                canvas.drawLine(cx + b, cy + b, cx + b, cy + b - arm, iconStrokePaint)
            }

            "exit_fullscreen" -> {
                iconStrokePaint.strokeWidth = 7.5f * density
                val b = half * 0.34f
                val arm = half * 0.36f
                canvas.drawLine(cx - b, cy - b, cx - b - arm, cy - b, iconStrokePaint)
                canvas.drawLine(cx - b, cy - b, cx - b, cy - b - arm, iconStrokePaint)
                canvas.drawLine(cx + b, cy - b, cx + b + arm, cy - b, iconStrokePaint)
                canvas.drawLine(cx + b, cy - b, cx + b, cy - b - arm, iconStrokePaint)
                canvas.drawLine(cx - b, cy + b, cx - b - arm, cy + b, iconStrokePaint)
                canvas.drawLine(cx - b, cy + b, cx - b, cy + b + arm, iconStrokePaint)
                canvas.drawLine(cx + b, cy + b, cx + b + arm, cy + b, iconStrokePaint)
                canvas.drawLine(cx + b, cy + b, cx + b, cy + b + arm, iconStrokePaint)
            }

            "new_tab" -> {
                iconStrokePaint.strokeWidth = 7f * density
                tempRect.set(cx - half * 0.75f, cy - half * 0.62f, cx + half * 0.75f, cy + half * 0.62f)
                canvas.drawRoundRect(tempRect, 5f * density, 5f * density, iconStrokePaint)
                val p = half * 0.36f
                canvas.drawLine(cx - p, cy, cx + p, cy, iconStrokePaint)
                canvas.drawLine(cx, cy - p, cx, cy + p, iconStrokePaint)
            }

            "scroll_top", "scroll_bottom" -> {
                val dir = if (action == "scroll_top") -1f else 1f
                iconStrokePaint.strokeWidth = 8.5f * density
                val barY = cy + dir * half * 0.78f
                canvas.drawLine(cx - half * 0.65f, barY, cx + half * 0.65f, barY, iconStrokePaint)
                canvas.drawLine(cx, cy - half * 0.65f, cx, cy + half * 0.65f, iconStrokePaint)
                val tipY = cy + dir * half * 0.65f
                val wingY = tipY - dir * half * 0.42f
                canvas.drawLine(cx - half * 0.42f, wingY, cx, tipY, iconStrokePaint)
                canvas.drawLine(cx + half * 0.42f, wingY, cx, tipY, iconStrokePaint)
            }

            "show_tab_list" -> {
                val cell = half * 0.38f
                val gap = half * 0.14f
                val total = cell * 3 + gap * 2
                val sx = cx - total / 2f
                val sy = cy - total / 2f
                for (r in 0..2) {
                    for (c in 0..2) {
                        val l = sx + c * (cell + gap)
                        val t = sy + r * (cell + gap)
                        canvas.drawRect(l, t, l + cell, t + cell, iconFillPaint)
                    }
                }
            }

            "toggle_desktop_mode" -> {
                iconStrokePaint.strokeWidth = 7f * density
                tempRect.set(cx - half * 0.8f, cy - half * 0.62f, cx + half * 0.8f, cy + half * 0.38f)
                canvas.drawRoundRect(tempRect, 4f * density, 4f * density, iconStrokePaint)
                canvas.drawLine(cx, cy + half * 0.38f, cx, cy + half * 0.72f, iconStrokePaint)
                canvas.drawLine(cx - half * 0.4f, cy + half * 0.72f, cx + half * 0.4f, cy + half * 0.72f, iconStrokePaint)
            }
        }
    }

    companion object {
        fun formatPatternArrows(pattern: String): String {
            return when (pattern) {
                "CIRCLE" -> "↻ (時計回り円)"
                "CIRCLE2" -> "↻↻ (時計回り円2周)"
                "S" -> "S (ジグザグS字)"
                "UD_BOTTOM" -> "↑↓ (上→下画面外)"
                "DIAG_TR" -> "↗ (左下→右上対角線)"
                "DIAG_BL" -> "↙ (右上→左下対角線)"
                else -> pattern.map {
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
}
