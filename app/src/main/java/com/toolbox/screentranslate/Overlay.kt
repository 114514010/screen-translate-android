package com.toolbox.screentranslate

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.min

/** 悬浮球 + 全屏译文层（A 方案：原位覆盖） */
class Overlay(private val ctx: Context) {

    private val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var ball: TextView? = null
    private var ballParams: WindowManager.LayoutParams? = null
    private var layer: TranslationLayer? = null

    var paused = false
    var onTap: (() -> Unit)? = null
    var onLongPress: (() -> Unit)? = null

    fun show() {
        if (layer == null) addLayer()
        if (ball == null) addBall()
    }

    fun hide() {
        ball?.let { runCatching { wm.removeView(it) } }
        layer?.let { runCatching { wm.removeView(it) } }
        ball = null
        layer = null
    }

    fun update(blocks: List<OcrBlock>) {
        layer?.let {
            it.blocks = blocks
            it.invalidate()
        }
    }

    fun clear() {
        layer?.let {
            it.blocks = emptyList()
            it.invalidate()
        }
    }

    fun pause(p: Boolean) {
        paused = p
        ball?.alpha = if (p) 0.45f else 1f
        if (p) clear()
    }

    private fun addLayer() {
        val view = TranslationLayer(ctx)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        runCatching { wm.addView(view, lp) }
        layer = view
    }

    private fun addBall() {
        val size = (52 * ctx.resources.displayMetrics.density).toInt()
        val view = TextView(ctx).apply {
            text = "译"
            setTextColor(Color.WHITE)
            textSize = 17f
            gravity = Gravity.CENTER
            typeface = Typeface.DEFAULT_BOLD
            background = RoundRectDrawable(Color.parseColor("#E6405BE8"), size / 2f)
            alpha = 0.92f
        }
        val lp = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 24
            y = 420
        }
        runCatching { wm.addView(view, lp) }
        ball = view
        ballParams = lp

        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        var longPressed = false
        val longPress = Runnable {
            if (!moved) {
                longPressed = true
                onLongPress?.invoke()
            }
        }
        view.setOnTouchListener { v, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY
                    startX = lp.x; startY = lp.y
                    moved = false; longPressed = false
                    v.postDelayed(longPress, 600)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX
                    val dy = e.rawY - downY
                    if (abs(dx) > 8 || abs(dy) > 8) moved = true
                    if (moved) {
                        lp.x = startX + dx.toInt()
                        lp.y = startY + dy.toInt()
                        runCatching { wm.updateViewLayout(v, lp) }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.removeCallbacks(longPress)
                    if (!moved && !longPressed) onTap?.invoke()
                    true
                }
                else -> false
            }
        }
    }
}

/** 全屏透明层：按 OCR 框画译文，盖住原文 */
private class TranslationLayer(ctx: Context) : View(ctx) {

    var blocks: List<OcrBlock> = emptyList()
    private val density = resources.displayMetrics.density
    private val stats = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#99111111")
        textSize = 9f * density
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (blocks.isEmpty()) return
        var hit = 0
        var total = 0
        for (b in blocks) {
            if (b.translated.isBlank() || b.rect.width() <= 8 || b.rect.height() <= 8) continue
            // 译文和原文一样（翻译失败回落 / 本来就是中文）就别糊在白框里盖住原文
            if (b.translated.trim() == b.source.trim()) continue
            hit += b.hit
            total += b.total
            drawBlock(canvas, b)
        }
        if (total > 0) {
            canvas.drawText("术语 $hit/$total", width - 74f * density, height - 18f * density, stats)
        }
    }

    private fun drawBlock(canvas: Canvas, b: OcrBlock) {
        val rect = RectF(b.rect)
        val pad = 2f * density
        val maxW = rect.width() - pad * 2
        val maxH = rect.height() * 1.25f
        if (maxW <= 10f) return

        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#E6101820")
            typeface = Typeface.DEFAULT
        }
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#F2FBFCFE") }

        var size = min(maxH * 0.62f, 19f * density)
        var layout = build(b.translated, paint, size.toInt(), maxW)
        while (layout.height > maxH && size > 9f * density) {
            size -= 0.6f * density
            layout = build(b.translated, paint, size.toInt(), maxW)
        }

        val boxH = min(layout.height + pad * 2, maxH + pad * 2)
        val box = RectF(rect.left - pad, rect.top - pad, rect.right + pad, rect.top + boxH)
        canvas.drawRoundRect(box, 3f * density, 3f * density, bg)

        canvas.save()
        canvas.translate(rect.left, rect.top)
        canvas.clipRect(0f, 0f, maxW, boxH)
        layout.draw(canvas)
        canvas.restore()
    }

    private fun build(text: String, paint: TextPaint, sizePx: Int, width: Float): StaticLayout {
        paint.textSize = sizePx.toFloat().coerceAtLeast(8f)
        return StaticLayout.Builder.obtain(text, 0, text.length, paint, width.toInt().coerceAtLeast(1))
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setIncludePad(false)
            .setLineSpacing(0f, 1.0f)
            .build()
    }
}

private class RoundRectDrawable(private val color: Int, private val radius: Float) : android.graphics.drawable.Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = this@RoundRectDrawable.color.let { it } }
    override fun draw(canvas: Canvas) {
        val r = RectF(bounds)
        canvas.drawRoundRect(r, radius, radius, paint.apply { this.color = this@RoundRectDrawable.color })
    }
    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(cf: android.graphics.ColorFilter?) { paint.colorFilter = cf }
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
