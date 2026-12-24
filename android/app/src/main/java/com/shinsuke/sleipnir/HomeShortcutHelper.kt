package com.shinsuke.sleipnir

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Icon
import android.net.Uri
import android.view.Gravity
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs

/**
 * Zero-dependency helper for pinning any web page directly to the Android home screen
 * using `ShortcutManager.requestPinShortcut` (Chrome "Add to Home screen" equivalent).
 */
object HomeShortcutHelper {
    const val EXTRA_FROM_HOME_SHORTCUT = "com.shinsuke.sleipnir.FROM_HOME_SHORTCUT"

    private val FALLBACK_COLORS = intArrayOf(
        Color.parseColor("#1E88E5"),
        Color.parseColor("#00897B"),
        Color.parseColor("#5E35B1"),
        Color.parseColor("#3949AB"),
        Color.parseColor("#D81B60"),
        Color.parseColor("#F4511E"),
        Color.parseColor("#43A047"),
        Color.parseColor("#039BE5"),
    )

    fun showAddToHomeDialog(
        activity: Activity,
        url: String,
        defaultTitle: String,
        favicon: Bitmap?,
    ) {
        if (!UrlSecurity.isHttpOrHttps(url)) {
            Toast.makeText(activity, "このページはホーム画面に追加できません", Toast.LENGTH_SHORT).show()
            return
        }
        val sm = activity.getSystemService(ShortcutManager::class.java)
        if (sm == null || !sm.isRequestPinShortcutSupported) {
            Toast.makeText(
                activity,
                "お使いのランチャーはホーム画面への追加に対応していません",
                Toast.LENGTH_SHORT,
            ).show()
            return
        }

        val d = activity.resources.displayMetrics.density
        val initialTitle = defaultTitle.trim().ifBlank { extractHostLabel(url) }.take(40)
        val previewBmp = buildAdaptiveBitmap(url, favicon)

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((20 * d).toInt(), (16 * d).toInt(), (20 * d).toInt(), (4 * d).toInt())
        }

        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val iconSize = (48 * d).toInt()
        val iconView = ImageView(activity).apply {
            setImageBitmap(previewBmp)
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        row.addView(
            iconView,
            LinearLayout.LayoutParams(iconSize, iconSize).apply {
                marginEnd = (14 * d).toInt()
            },
        )

        val titleInput = EditText(activity).apply {
            setText(initialTitle)
            setSelection(text.length)
            hint = "アイコンの名前"
            isSingleLine = true
        }
        row.addView(
            titleInput,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        root.addView(row)

        val urlTv = TextView(activity).apply {
            text = url
            textSize = 12f
            setTextColor(Color.parseColor("#888888"))
            maxLines = 2
            setPadding(0, (10 * d).toInt(), 0, 0)
        }
        root.addView(urlTv)

        AlertDialog.Builder(activity)
            .setTitle("ホーム画面に追加")
            .setView(root)
            .setNegativeButton("キャンセル", null)
            .setPositiveButton("追加") { _, _ ->
                val chosenTitle = titleInput.text?.toString().orEmpty()
                requestPin(activity, sm, url, chosenTitle, favicon)
            }
            .show()
    }

    private fun requestPin(
        activity: Activity,
        sm: ShortcutManager,
        url: String,
        rawTitle: String,
        favicon: Bitmap?,
    ) {
        val baseTitle = rawTitle.trim().ifBlank { extractHostLabel(url) }
        val shortLabel = baseTitle.take(30)
        val longLabel = baseTitle.take(64)

        val launchIntent = Intent(Intent.ACTION_VIEW, Uri.parse(url), activity, MainActivity::class.java).apply {
            putExtra(EXTRA_FROM_HOME_SHORTCUT, true)
        }
        val shortcutId = "web_${url.hashCode().toUInt().toString(16)}_${System.currentTimeMillis()}"
        val iconBmp = buildAdaptiveBitmap(url, favicon)

        val info = ShortcutInfo.Builder(activity, shortcutId)
            .setShortLabel(shortLabel)
            .setLongLabel(longLabel)
            .setIcon(Icon.createWithAdaptiveBitmap(iconBmp))
            .setIntent(launchIntent)
            .build()

        val requested = try {
            sm.requestPinShortcut(info, null)
        } catch (_: Throwable) {
            false
        }
        val msg = if (requested) {
            "ホーム画面への追加をリクエストしました（追加されない場合は端末のアプリ権限で「ホーム画面のショートカット」を許可してください）"
        } else {
            "ホーム画面への追加に失敗しました"
        }
        Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()
    }

    private fun extractHostLabel(url: String): String {
        val host = try {
            Uri.parse(url).host.orEmpty()
        } catch (_: Exception) {
            ""
        }
        return host.removePrefix("www.").ifBlank { "Web" }
    }

    private fun buildAdaptiveBitmap(url: String, favicon: Bitmap?): Bitmap {
        val size = 192
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)

        if (favicon != null && !favicon.isRecycled && favicon.width > 0 && favicon.height > 0) {
            canvas.drawColor(Color.WHITE)
            val safe = 108f
            val scale = minOf(safe / favicon.width.toFloat(), safe / favicon.height.toFloat())
            val dw = favicon.width * scale
            val dh = favicon.height * scale
            val left = (size - dw) / 2f
            val top = (size - dh) / 2f
            val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
            canvas.drawBitmap(favicon, null, RectF(left, top, left + dw, top + dh), paint)
        } else {
            val host = extractHostLabel(url)
            val bgColor = FALLBACK_COLORS[abs(host.hashCode()) % FALLBACK_COLORS.size]
            canvas.drawColor(bgColor)
            val initial = host.firstOrNull()?.uppercaseChar()?.toString() ?: "W"
            val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = 76f
                typeface = Typeface.DEFAULT_BOLD
                textAlign = Paint.Align.CENTER
            }
            val fm = textPaint.fontMetrics
            val baseline = (size - fm.ascent - fm.descent) * 0.5f
            canvas.drawText(initial, size * 0.5f, baseline, textPaint)
        }
        return bmp
    }
}
