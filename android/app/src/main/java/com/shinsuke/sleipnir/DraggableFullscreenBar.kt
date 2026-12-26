package com.shinsuke.sleipnir

import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.LinearLayout
import kotlin.math.hypot

/**
 * Draggable fullscreen floating controls bar (3x3 quick menu + exit fullscreen button)
 * matching official Sleipnir Mobile behavior with persistent SharedPreferences position.
 */
class DraggableFullscreenBar(
    context: Context,
    private val isFullscreenActive: () -> Boolean,
    private val onInteractionStart: () -> Unit,
    private val onInteractionEnd: () -> Unit,
    private val onQuickMenuClick: () -> Unit,
    private val onExitFullscreenClick: () -> Unit,
) : LinearLayout(context) {

    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()

    private var downRawX = 0f
    private var downRawY = 0f
    private var startTx = 0f
    private var startTy = 0f
    private var dragging = false

    companion object {
        private const val PREFS_UI = "sleipnir_ui_prefs"
        private const val KEY_FS_BAR_TX_DP = "fs_bar_tx_dp"
        private const val KEY_FS_BAR_TY_DP = "fs_bar_ty_dp"
    }

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        visibility = GONE
        setBackgroundColor(Color.parseColor("#E62B2B2B"))
        elevation = 8f * density

        val btnW = (48 * density).toInt()
        val btnH = (48 * density).toInt()
        val gridBtn = SleipnirGridIconView(context).apply {
            contentDescription = "クイックメニュー"
            setIconColor(Color.parseColor("#B0B5BC"))
            setOnClickListener {
                onInteractionStart()
                onQuickMenuClick()
            }
        }
        val exitBtn = SleipnirFullscreenIconView(context).apply {
            contentDescription = "全画面表示を終了"
            exitMode = true
            setIconColor(Color.parseColor("#B0B5BC"), Color.parseColor("#2B2B2B"))
            setOnClickListener { onExitFullscreenClick() }
        }
        addView(gridBtn, LayoutParams(btnW, btnH))
        addView(exitBtn, LayoutParams(btnW, btnH))
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = ev.rawX
                downRawY = ev.rawY
                startTx = translationX
                startTy = translationY
                dragging = false
                onInteractionStart()
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = ev.rawX - downRawX
                val dy = ev.rawY - downRawY
                if (hypot(dx.toDouble(), dy.toDouble()) > touchSlop) {
                    dragging = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!dragging && isFullscreenActive()) {
                    onInteractionEnd()
                }
            }
        }
        return false
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                if (dragging) {
                    translationX = startTx + (ev.rawX - downRawX)
                    translationY = startTy + (ev.rawY - downRawY)
                    clampToBounds(0, 0, 0)
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragging) {
                    clampToBounds(0, 0, 0)
                    context.getSharedPreferences(PREFS_UI, Context.MODE_PRIVATE).edit()
                        .putFloat(KEY_FS_BAR_TX_DP, translationX / density)
                        .putFloat(KEY_FS_BAR_TY_DP, translationY / density)
                        .apply()
                    dragging = false
                }
                if (isFullscreenActive()) {
                    onInteractionEnd()
                }
                return true
            }
        }
        return super.onTouchEvent(ev)
    }

    private var lastTopInset = 0
    private var lastNavRightInset = 0
    private var lastNavLeftInset = 0
    private var lastNavBottomInset = 0

    fun updateInsets(navLeft: Int, top: Int, navRight: Int, navBottom: Int) {
        lastNavLeftInset = navLeft
        lastTopInset = top
        lastNavRightInset = navRight
        lastNavBottomInset = navBottom
        val fLp = layoutParams as? FrameLayout.LayoutParams
        if (fLp != null && (fLp.leftMargin != navLeft || fLp.bottomMargin != navBottom)) {
            fLp.leftMargin = navLeft
            fLp.bottomMargin = navBottom
            layoutParams = fLp
        }
    }

    fun restorePosition() {
        val prefs = context.getSharedPreferences(PREFS_UI, Context.MODE_PRIVATE)
        translationX = prefs.getFloat(KEY_FS_BAR_TX_DP, 0f) * density
        translationY = prefs.getFloat(KEY_FS_BAR_TY_DP, 0f) * density
        post { clampPosition() }
    }

    fun clampPosition() {
        clampToBounds(lastTopInset, lastNavRightInset, lastNavBottomInset)
    }

    private fun clampToBounds(topInsetOverride: Int, rightInsetOverride: Int, bottomInsetOverride: Int) {
        val p = parent as? FrameLayout ?: return
        val parentW = p.width
        val parentH = p.height
        val barW = width
        val barH = height
        if (parentW <= 0 || parentH <= 0 || barW <= 0 || barH <= 0) return
        val lp = layoutParams as? FrameLayout.LayoutParams
        val leftM = lp?.leftMargin ?: lastNavLeftInset
        val bottomM = lp?.bottomMargin ?: (if (bottomInsetOverride > 0) bottomInsetOverride else lastNavBottomInset)
        val rightI = if (rightInsetOverride > 0) rightInsetOverride else lastNavRightInset
        val topI = if (topInsetOverride > 0) topInsetOverride else lastTopInset
        val maxTx = (parentW - leftM - rightI - barW).coerceAtLeast(0).toFloat()
        val minTy = -(parentH - topI - bottomM - barH).coerceAtLeast(0).toFloat()
        translationX = translationX.coerceIn(0f, maxTx)
        translationY = translationY.coerceIn(minTy, 0f)
    }
}
