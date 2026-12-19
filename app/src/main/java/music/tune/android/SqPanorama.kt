package music.tune.android

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.View

/** Schematic control positions, not an acoustic measurement of the cabin. */
internal class SqPanorama(private val ui: TuneUi) : View(ui.context) {
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        textAlign = Paint.Align.CENTER
        typeface = ui.strong
    }
    private val arch = Path()
    private var lc = 0
    private var rc = 0
    private var bypass = false
    private val density = resources.displayMetrics.density
    private val accent get() = if (bypass) Palette.muted else Palette.accent

    fun show(mix: SqMix, muted: Boolean) {
        if (lc == mix.lcShift && rc == mix.rcShift && bypass == muted) return
        lc = mix.lcShift
        rc = mix.rcShift
        bypass = muted
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width * .5f
        val h = height.toFloat()
        val span = (cx - 24 * density).coerceAtLeast(1f)
        fun x(i: Float) = cx + span * i
        fun y(i: Float) = h * (.32f + .23f * i * i)
        ink.style = Paint.Style.STROKE
        ink.strokeWidth = density
        for (row in 0..3) {
            val scale = 1f - row * .18f
            val offset = h * .90f * (1f - scale)
            arch.rewind()
            arch.moveTo(x(-scale), offset + scale * y(-1f))
            arch.quadTo(cx, offset + scale * h * .09f, x(scale), offset + scale * y(1f))
            ink.color = if (row == 0) 0x66ffffff else 0x17ffffff
            canvas.drawPath(arch, ink)
        }
        for (i in -2..2) {
            val u = i * .5f
            ink.color = 0x20ffffff
            canvas.drawLine(cx, .9f*h, x(u), y(u), ink)
            ink.color = Palette.muted
            ink.style = Paint.Style.FILL
            canvas.drawCircle(x(u), y(u), 3*density, ink)
            ink.textSize = 12*density
            if (i % 2 == 0) canvas.drawText(SqPoint.entries[i+2].name, x(u), y(u)-13*density, ink)
        }
        // Reserve room beside the centre so the two handles stay distinct at full travel.
        fun marker(side: Int, shift: Int, label: String) {
            val u = (side * .5f + .5f * shift / SqImageScale.CENTER)
            val px = if (side < 0) minOf(x(u), cx-13*density) else maxOf(x(u), cx+13*density)
            val py = y(u)
            ink.color = accent
            ink.alpha = 62
            canvas.drawLine(cx, .9f*h, px, py, ink)
            canvas.drawCircle(px,py,11*density,ink)
            ink.color = accent
            canvas.drawCircle(px,py,5*density,ink)
            ink.textSize = 14*density
            canvas.drawText(label,px,py+26*density,ink)
        }
        marker(-1,lc,"LC")
        marker(1,rc,"RC")
        ink.color = Palette.text
        canvas.drawCircle(cx,.9f*h,4*density,ink)
        ink.style = Paint.Style.STROKE
        ink.strokeWidth = 1.6f*density
        canvas.drawArc(cx-10*density,.9f*h-10*density,cx+10*density,.9f*h+10*density,185f,170f,false,ink)
    }
}
