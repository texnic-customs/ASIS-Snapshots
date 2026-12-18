package music.tune.android

import android.graphics.Canvas
import android.graphics.Paint
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View

internal class WaveMoodPad(private val ui: TuneUi, initial: WaveBlend?, val picked: (WaveBlend) -> Unit): View(ui.context) {
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG)
    private val names = listOf("Энергично","Весело","Спокойно","Грустно")
    private val side = ui.dp(22).toFloat()
    private val edge = ui.dp(47).toFloat()
    private var current = initial
    private var dragging = false
    private var preview = initial
    private var labels = names
    init {
        isClickable = true
        isFocusable = true
        background = ui.shape(ui.palette.lifted,24)
        display(initial)
    }

    private fun display(point: WaveBlend?) {
        preview = point
        val percentages = point?.percentages()
        labels = if (percentages == null) names else names.mapIndexed { i,name -> name + " " + percentages[i] + "%" }
        contentDescription = if (point == null) "Настроение не выбрано" else labels.joinToString(", ")
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width - 2*side
        val h = height - 2*edge
        ink.textSize = 13f * resources.displayMetrics.scaledDensity
        val longest = labels.maxOf { ink.measureText(it) }
        ink.textSize *= ((w/2 - ui.dp(3)).coerceAtLeast(1f)/longest).coerceAtMost(1f)
        for (i in labels.indices) {
            val left = i == 0 || i == 3
            ink.textAlign = if (left) Paint.Align.LEFT else Paint.Align.RIGHT
            ink.color = if (preview == null) ui.palette.muted else ui.palette.text
            canvas.drawText(labels[i],if (left) side else width-side,if (i<2) side else height-side*.65f,ink)
        }
        ink.color = ui.palette.muted
        ink.alpha = 102
        for (i in 0..4) for (j in 0..4)
            canvas.drawCircle(side + w*i/4,edge + h*j/4,side*.075f,ink)
        val point = preview ?: return
        val x = side + w*point.x/WaveBlend.AXIS
        val y = edge + h*point.y/WaveBlend.AXIS
        ink.color = ui.palette.accent
        ink.alpha = 42
        canvas.drawCircle(x,y,side*.95f,ink)
        ink.color = ui.palette.text
        canvas.drawCircle(x,y,side*.64f,ink)
        ink.color = ui.palette.accent
        canvas.drawCircle(x,y,side*.52f,ink)
    }

    private fun choose(point: WaveBlend) {
        current = point
        display(point)
        picked(point)
    }

    override fun performClick(): Boolean {
        super.performClick()
        choose(if (dragging) preview ?: WaveBlend.center else WaveBlend.center)
        return true
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val p = current ?: WaveBlend.center
        val step = WaveBlend.AXIS/100
        val (x,y) = when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> p.x-step to p.y
            KeyEvent.KEYCODE_DPAD_RIGHT -> p.x+step to p.y
            KeyEvent.KEYCODE_DPAD_UP -> p.x to p.y-step
            KeyEvent.KEYCODE_DPAD_DOWN -> p.x to p.y+step
            else -> return super.onKeyDown(keyCode,event)
        }
        choose(WaveBlend(x.coerceIn(0,WaveBlend.AXIS),y.coerceIn(0,WaveBlend.AXIS)))
        return true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> { dragging = true; parent?.requestDisallowInterceptTouchEvent(true) }
            MotionEvent.ACTION_CANCEL -> {
                dragging = false
                parent?.requestDisallowInterceptTouchEvent(false)
                display(current)
                return true
            }
            MotionEvent.ACTION_UP,MotionEvent.ACTION_MOVE -> if (!dragging) return false
            else -> return true
        }
        display(WaveBlend.at((event.x-side)/(width-2*side).coerceAtLeast(1f),
            (event.y-edge)/(height-2*edge).coerceAtLeast(1f)))
        if (event.actionMasked == MotionEvent.ACTION_UP) {
            performClick()
            dragging = false
            parent?.requestDisallowInterceptTouchEvent(false)
        }
        return true
    }
}
