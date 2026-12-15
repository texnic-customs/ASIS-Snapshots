package music.tune.android

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import androidx.core.graphics.ColorUtils
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/** Only the badge is drawn, but the entire artwork is the volume control's touch target. */
internal class WatchVolumeBadge(context: Context) : View(context) {
    private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private val speaker = Path().apply {
        moveTo(-6f,-2.5f)
        lineTo(-3.6f,-2.5f)
        lineTo(-.5f,-5.5f)
        lineTo(-.5f,5.5f)
        lineTo(-3.6f,2.5f)
        lineTo(-6f,2.5f)
        close()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.save()
        val scale = width / 60f
        canvas.scale(scale,scale)
        canvas.translate(49f,49f)
        pen.style = Paint.Style.FILL
        pen.color = 0xed131217.toInt()
        canvas.drawCircle(0f,0f,10.5f,pen)
        pen.color = Color.WHITE
        canvas.drawPath(speaker,pen)
        pen.style = Paint.Style.STROKE
        pen.strokeWidth = 1.35f
        canvas.drawArc(-3f,-3f,3f,3f,-43f,86f,false,pen)
        canvas.drawArc(-5.9f,-5.9f,5.9f,5.9f,-43f,86f,false,pen)
        canvas.restore()
    }
}

/** Phone/watch switch and menu occupy matching targets above the song title. */
internal class WatchFaceShortcut(context: Context, private val menu: Boolean) : View(context) {
    private val icon = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = resources.getFont(R.font.strong)
        textAlign = Paint.Align.CENTER
        color = 0xffd5d2d9.toInt()
    }
    private var phone = false
    private var accent = Palette.accent
    private val label get() = if (menu) "Меню" else if (phone) "Телефон" else "Часы"

    fun device(phone: Boolean, accent: Int) {
        this.phone = phone
        this.accent = accent
        if (!menu) contentDescription = "$label. Выбрать устройство"
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val scale = width / 44f
        canvas.save()
        canvas.scale(scale,scale)
        icon.color = Color.WHITE
        icon.style = Paint.Style.FILL
        when {
            menu -> {
                for (i in 0..1) for (j in 0..1) {
                    val x = 14f + i*9.3f
                    val y = 7f + j*9.3f
                    canvas.drawRoundRect(x,y,x+6.7f,y+6.7f,2f,2f,icon)
                }
            }
            phone -> {
                icon.style = Paint.Style.STROKE
                icon.strokeWidth = 1.8f
                canvas.drawRoundRect(16f,5.5f,28f,24f,2.7f,2.7f,icon)
                icon.color = accent
                canvas.drawLine(20.5f,21.1f,23.5f,21.1f,icon)
            }
            else -> {
                canvas.drawRoundRect(17.5f,4f,26.5f,26f,1.3f,1.3f,icon)
                icon.color = Color.BLACK
                canvas.drawCircle(22f,15f,8.5f,icon)
                icon.style = Paint.Style.STROKE
                icon.strokeWidth = 1.8f
                icon.color = Color.WHITE
                canvas.drawCircle(22f,15f,7.8f,icon)
                icon.color = accent
                canvas.drawLine(22f,11.5f,22f,15f,icon)
                canvas.drawLine(22f,15f,25f,16.5f,icon)
            }
        }
        text.textSize = 9.5f
        canvas.drawText(label,22f,37.2f,text)
        canvas.restore()
    }
}

/** Cache the soft artwork light and wave contours, so an elapsed-time tick only redraws the arc. */
internal class WatchFaceLight(context: Context) : View(context) {
    private var accent = Palette.accent
    private var skin = WatchSkin.COMET
    private var tone = Palette.lifted
    private var home = true
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ribbon = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val curves = List(19) { i ->
        val k = i / 18f
        Path().apply {
            moveTo(4f, 50f + k*11)
            cubicTo(46f, 84f - k*26, 46f, -14f + k*52, 102f, 29f + k*26)
            cubicTo(157f, 70f + k*26, 158f, 10f + k*28, 196f, 47f + k*10)
        }
    }

    fun home(idle: Boolean) { if (home != idle) { home = idle; build() } }
    fun tone(color: Int) { if (tone != color) { tone = color; build() } }
    fun style(color: Int, skin: WatchSkin) {
        if (accent == color && this.skin == skin) return
        accent = color
        this.skin = skin
        build()
    }
    override fun onSizeChanged(w: Int,h: Int,oldw: Int,oldh: Int) = build()

    private fun build() {
        if (skin == WatchSkin.CONTOUR) {
            invalidate()
            return
        }
        val color = when {
            skin == WatchSkin.PULSE -> ColorUtils.blendARGB(
                ColorUtils.blendARGB(if (home) accent else tone,accent,.54f),Color.BLACK,.36f)
            home -> ColorUtils.blendARGB(accent, Color.BLACK, .55f)
            tone == Palette.lifted -> ColorUtils.blendARGB(accent, Color.BLACK, .66f)
            else -> tone
        }
        glow.shader = RadialGradient(100f,35f,90f,
            intArrayOf(ColorUtils.setAlphaComponent(color,230), ColorUtils.setAlphaComponent(color,112),
                ColorUtils.setAlphaComponent(color,0)), floatArrayOf(0f,.52f,1f), Shader.TileMode.CLAMP)
        if (home && skin == WatchSkin.COMET) {
            ribbon.shader = LinearGradient(0f,0f,200f,0f,
                intArrayOf(Color.TRANSPARENT,Color.TRANSPARENT,accent,Color.TRANSPARENT,accent,
                    Color.TRANSPARENT,Color.TRANSPARENT),
                floatArrayOf(0f,.21f,.326f,.5f,.674f,.79f,1f),Shader.TileMode.CLAMP)
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (skin == WatchSkin.CONTOUR) return
        val k = width / 200f
        canvas.save()
        canvas.scale(k,k)
        canvas.drawRect(0f,0f,200f,126f,glow)
        if (skin == WatchSkin.PULSE) {
            ribbon.shader = null
            ribbon.color = accent
            ribbon.strokeWidth = .85f
            for (i in 0..4) {
                ribbon.alpha = 140 - i*29
                canvas.drawCircle(100f,if (home) 41.4f else 37.6f, 27.8f + i*1.58f,ribbon)
            }
        } else if (home) {
            for ((i,path) in curves.withIndex()) {
                ribbon.alpha = 48 + i*3
                ribbon.strokeWidth = .4f
                if (i == curves.lastIndex) {
                    ribbon.alpha = 178
                    ribbon.strokeWidth = .8f
                }
                canvas.drawPath(path,ribbon)
            }
        }
        canvas.restore()
    }
}

/** The break at six o'clock leaves room for the heart and both time labels. */
internal class WatchFaceProgress(context: Context) : View(context) {
    private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val orbit = RectF(4f,4f,196f,196f)
    private val tail = Path()
    private var fraction = 0f
    private var accent = Palette.accent
    private var skin = WatchSkin.COMET
    private val ticks = FloatArray(80 * 4).apply {
        for (i in 0 until 80) {
            val angle = (128.0 + 284.0 * i / 79.0) * PI / 180.0
            val radius = if (i % 5 == 0) 91.0 else 94.0
            this[4*i] = (100 + cos(angle)*radius).toFloat()
            this[4*i+1] = (100 + sin(angle)*radius).toFloat()
            this[4*i+2] = (100 + cos(angle)*97).toFloat()
            this[4*i+3] = (100 + sin(angle)*97).toFloat()
        }
    }

    fun update(pos: Long, length: Long, color: Int, skin: WatchSkin) {
        val value = if (length > 0) (pos.toFloat()/length).coerceIn(0f,1f) else 0f
        if (fraction == value && color == accent && this.skin == skin) return
        this.skin = skin
        accent = color
        fraction = value
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val start = 128f
        val sweep = 284f
        val end = start + fraction * sweep
        val k = width / 200f
        canvas.save()
        canvas.scale(k,k)
        pen.style = Paint.Style.STROKE
        if (skin == WatchSkin.PULSE) {
            pen.strokeWidth = 1.95f
            val played = (fraction * 79).toInt() * 4 + 4
            pen.color = accent
            canvas.drawLines(ticks,0,played,pen)
            pen.color = 0x55ffffff
            if (played < ticks.size) canvas.drawLines(ticks,played,ticks.size-played,pen)
            canvas.restore()
            return
        }
        pen.strokeWidth = if (skin == WatchSkin.CONTOUR) 1.15f else 2.25f
        pen.color = 0x33ffffff
        canvas.drawArc(orbit,start,sweep,false,pen)
        pen.color = accent
        val wave = if (skin == WatchSkin.COMET) min(12f,sweep * fraction) else 0f
        if (end - wave > start) canvas.drawArc(orbit,start,end - wave - start,false,pen)
        if (wave > 0f) {
            tail.rewind()
            for (step in 0..24) {
                val t = step/24.0
                val angle = (end - wave + wave*t) * PI / 180.0
                val r = 96f + wave/12 * 1.82 * sin(PI*t) * sin(4*PI*t)
                val x = (100 + cos(angle)*r).toFloat()
                val y = (100 + sin(angle)*r).toFloat()
                if (step == 0) tail.moveTo(x,y) else tail.lineTo(x,y)
            }
            canvas.drawPath(tail,pen)
        }
        val angle = end*PI/180
        pen.style = Paint.Style.FILL
        canvas.drawCircle((100 + cos(angle)*96).toFloat(),(100 + sin(angle)*96).toFloat(),2.65f,pen)
        canvas.restore()
    }
}
