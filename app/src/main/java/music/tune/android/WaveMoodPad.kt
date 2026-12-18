package music.tune.android

import android.graphics.Canvas
import android.graphics.Paint
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs

internal object WaveMood {
    val labels = listOf("Любое настроение","Энергичный","Весёлый","Спокойный","Грустный")
    val keys = listOf("", "active","fun","calm","sad").map { if (it.isEmpty()) it else "settingMoodEnergy:$it" }
    fun at(x: Float, y: Float) = when {
        abs(x-.5f) <= .12f && abs(y-.5f) <= .12f -> 0
        y < .5f -> if (x < .5f) 1 else 2
        else -> if (x < .5f) 4 else 3
    }
    fun x(choice: Int) = when (choice) { 1,4 -> .16f; 2,3 -> .84f; else -> .5f }
    fun y(choice: Int) = when (choice) { 1,2 -> .19f; 3,4 -> .81f; else -> .5f }
}

internal class WaveMoodPad(private val ui: TuneUi, initial: Int, val picked: (Int) -> Unit): View(ui.context) {
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG)
    private var current = initial
    private var xPos = WaveMood.x(initial)
    private var yPos = WaveMood.y(initial)
    private val gap = ui.dp(22).toFloat()
    private var dragging = false
    init {
        isClickable = true
        isFocusable = true
        contentDescription = "Настроение. " + WaveMood.labels[initial]
        background = ui.shape(ui.palette.lifted, 24)
    }
    override fun onDraw(canvas: Canvas) {
        val w = width-2*gap
        val h = height-2*gap
        ink.textSize = (12*resources.displayMetrics.scaledDensity).coerceAtMost(width*.046f)
        for (i in 1..4) {
            val left = i==1 || i==4
            ink.textAlign = if (left) Paint.Align.LEFT else Paint.Align.RIGHT
            ink.color = if (i==current) ui.palette.accent else ui.palette.text
            ink.isFakeBoldText = i==current
            canvas.drawText(WaveMood.labels[i], if (left) gap else width-gap, if (i<=2) gap else height-gap*.6f,ink)
        }
        ink.color = ui.palette.muted
        ink.alpha = 102
        for (i in 0..4) for (j in 0..4)
            canvas.drawCircle(gap+w*(.16f+.17f*i),gap+h*(.19f+.155f*j),gap*.061f,ink)
        val x=gap+w*xPos
        val y=gap+h*yPos
        ink.color=ui.palette.accent
        ink.alpha=42
        canvas.drawCircle(x,y,gap*1.08f,ink)
        ink.color=ui.palette.text
        canvas.drawCircle(x,y,gap*.64f,ink)
        ink.color=ui.palette.accent
        canvas.drawCircle(x,y,gap*.52f,ink)
    }
    private fun choose(index: Int) {
        current=index
        xPos=WaveMood.x(current)
        yPos=WaveMood.y(current)
        contentDescription="Настроение. " + WaveMood.labels[current]
        picked(current)
        invalidate()
    }
    override fun performClick(): Boolean {
        super.performClick()
        choose(if (dragging) WaveMood.at(xPos,yPos) else (current+1)%5)
        return true
    }
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> { dragging=true; parent.requestDisallowInterceptTouchEvent(true) }
            MotionEvent.ACTION_CANCEL -> { dragging=false; choose(current); return true }
            MotionEvent.ACTION_UP,MotionEvent.ACTION_MOVE -> if (!dragging) return false
            else -> return true
        }
        xPos=((event.x-gap)/(width-gap*2).coerceAtLeast(1f)).coerceIn(.08f,.92f)
        yPos=((event.y-gap)/(height-gap*2).coerceAtLeast(1f)).coerceIn(.16f,.84f)
        invalidate()
        if (event.actionMasked==MotionEvent.ACTION_UP) { performClick(); dragging=false; parent.requestDisallowInterceptTouchEvent(false) }
        return true
    }
}
