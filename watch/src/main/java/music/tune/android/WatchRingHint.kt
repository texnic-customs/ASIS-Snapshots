package music.tune.android

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.CornerPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.text.TextPaint
import android.text.TextUtils
import android.view.MotionEvent
import android.view.View

/** Visual feedback only. The activity owns the gesture, including on the lyrics page. */
internal class WatchRingHint(context: Context) : View(context) {
    private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()
    private val rounded = CornerPathEffect(1.8f)
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = resources.getFont(R.font.strong)
        color = Color.WHITE
    }
    private val hide = Runnable { clear() }
    private var volume = false
    private var tint = 0
    private var value = ""
    private var halfWidth = 0f

    init {
        visibility = INVISIBLE
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        isFocusable = false
        isClickable = false
    }

    override fun dispatchTouchEvent(event: MotionEvent) = false
    override fun dispatchGenericMotionEvent(event: MotionEvent) = false

    fun show(role: BezelRole, label: String, accent: Int) {
        volume = role == BezelRole.VOLUME
        tint = accent
        text.textSize = 14f
        val widthAtFullSize = text.measureText(label)
        if (widthAtFullSize > 82f) text.textSize = (14f * 82f / widthAtFullSize).coerceAtLeast(10f)
        value = TextUtils.ellipsize(label, text, 82f, TextUtils.TruncateAt.END).toString()
        halfWidth = 19f + text.measureText(value) / 2f
        visibility = VISIBLE
        invalidate()
        removeCallbacks(hide)
        postDelayed(hide, 1_100L)
    }

    fun clear() {
        removeCallbacks(hide)
        visibility = INVISIBLE
        value = ""
    }

    override fun onDetachedFromWindow() {
        clear()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        // One coordinate system for the dial, icon and label at any screen density.
        val scale = minOf(width, height) / 200f
        if (scale <= 0f) return
        canvas.save()
        canvas.translate(width / 2f, height / 2f)
        canvas.scale(scale, scale)
        val start = if (volume) 195f else 15f
        pen.style = Paint.Style.STROKE
        pen.strokeWidth = 7f
        pen.color = 0xe5100f14.toInt()
        canvas.drawArc(-94f, -94f, 94f, 94f, start, 150f, false, pen)
        pen.strokeWidth = 4f
        pen.color = tint
        canvas.drawArc(-94f, -94f, 94f, 94f, start, 150f, false, pen)

        // Keep the current lyric visible at the centre of the dial.
        canvas.translate(0f, if (volume) -62f else 62f)
        pen.style = Paint.Style.FILL
        pen.color = 0xf516151b.toInt()
        canvas.drawRoundRect(-halfWidth, -13f, halfWidth, 13f, 13f, 13f, pen)
        canvas.drawText(value, 29f - halfWidth, -(text.ascent() + text.descent()) / 2f, text)
        canvas.translate(8f - halfWidth, -8f)
        pen.strokeWidth = 2f
        drawSymbol(canvas, if (volume) Symbol.SPEAKER else Symbol.CLOCK,
            16, 16, 16f, tint, pen, path, rounded)
        canvas.restore()
    }
}
