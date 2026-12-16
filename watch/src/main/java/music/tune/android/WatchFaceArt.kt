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
import android.os.SystemClock
import android.view.Display
import android.view.View
import androidx.core.graphics.ColorUtils
import kotlin.math.PI
import kotlin.math.cos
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
    private var skin = WatchSkin.RIBBON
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
        if (home && skin != WatchSkin.PULSE) {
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
    private val motion = PlaybackMotion.forProgress(this)
    private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val model = WatchRing()
    private val orbit = RectF(5f,5f,195f,195f)
    private val path = Path()
    private val ticks = FloatArray(71 * 4)
    // Fixed one-degree samples avoid trigonometry per point, per frame.
    private val dx = FloatArray(285) { cos((WatchRing.START + it) * PI / 180).toFloat() }
    private val dy = FloatArray(285) { sin((WatchRing.START + it) * PI / 180).toFloat() }
    private var accent = Palette.accent
    private var skin = WatchSkin.RIBBON
    private var scheduled = false
    private val frame = Runnable {
        scheduled = false
        invalidate()
    }

    fun update(pos: Long, length: Long, color: Int, skin: WatchSkin, playing: Boolean = false) {
        this.skin = skin
        accent = color
        model.update(pos, length, playing, SystemClock.uptimeMillis())
        if (!playing) hold()
        invalidate()
    }

    private fun hold() {
        model.hold()
        if (scheduled) {
            removeCallbacks(frame)
            scheduled = false
        }
    }

    override fun onDetachedFromWindow() {
        hold()
        super.onDetachedFromWindow()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (hasWindowFocus) invalidate() else hold()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (isVisible) invalidate() else hold()
    }

    override fun onDraw(canvas: Canvas) {
        val now = SystemClock.uptimeMillis()
        val delayMs = motion.progressDelayMs
        val active = hasWindowFocus() && isShown && windowVisibility == VISIBLE &&
            display?.state == Display.STATE_ON && delayMs > 0L
        if (model.advance(now, active) && !scheduled) {
            // At most one callback. The media clock and phone polling keep their old cadence.
            scheduled = true
            postOnAnimationDelayed(frame, delayMs)
        }
        val played = model.sweep(now)
        val angle = (WatchRing.START + played) * PI / 180
        val x = 100f + cos(angle).toFloat() * WatchRing.RADIUS
        val y = 100f + sin(angle).toFloat() * WatchRing.RADIUS
        val k = width / 200f
        canvas.save()
        canvas.scale(k,k)
        pen.style = Paint.Style.STROKE
        if (skin == WatchSkin.PULSE) {
            drawTicks(canvas, played)
        } else {
            // Leave the space between the ribbon strands clear.
            pen.strokeWidth = if (skin == WatchSkin.CONTOUR) 1.15f else 2f
            pen.color = 0x40ffffff
            if (played < WatchRing.SWEEP) {
                canvas.drawArc(orbit, WatchRing.START + played, WatchRing.SWEEP - played, false, pen)
            }
            pen.color = accent
            when (skin) {
                WatchSkin.RIBBON, WatchSkin.COMET -> drawWave(canvas, played, x, y)
                WatchSkin.ORBITS -> drawOrbits(canvas, played)
                WatchSkin.METRONOME -> drawDots(canvas, played)
                else -> canvas.drawArc(orbit, WatchRing.START, played, false, pen)
            }
        }
        pen.style = Paint.Style.FILL
        pen.color = accent
        if (skin == WatchSkin.CONTOUR) {
            val pulse = .5f + .5f * WatchRing.wave(model.seconds * .75f)
            pen.alpha = 64
            canvas.drawCircle(x,y,3.2f + 1.6f * pulse,pen)
            pen.color = accent
            canvas.drawCircle(x,y,1.9f + pulse,pen)
        } else {
            canvas.drawCircle(x,y,2.8f,pen)
        }
        canvas.restore()
    }

    private fun drawWave(canvas: Canvas, played: Float, x: Float, y: Float) {
        val comet = skin == WatchSkin.COMET
        val start = if (comet) (played - WatchRing.TAIL).coerceAtLeast(0f) else 0f
        if (start > 0f) canvas.drawArc(orbit, WatchRing.START, start, false, pen)
        val angle = (WatchRing.START + start) * PI / 180
        for (strand in (if (comet) 1 else 0)..1) {
            path.rewind()
            path.moveTo(100f + cos(angle).toFloat() * WatchRing.RADIUS,
                100f + sin(angle).toFloat() * WatchRing.RADIUS)
            var i = start.toInt() + 1
            while (i < played) {
                val r = if (comet) model.comet(i.toFloat(),played)
                    else model.ribbon(i.toFloat(),played, strand == 0)
                path.lineTo(100f + dx[i] * r, 100f + dy[i] * r)
                i++
            }
            path.lineTo(x, y)
            if (comet) {
                pen.alpha = 62
                pen.strokeWidth = 3.6f
                canvas.drawPath(path,pen)
            }
            pen.alpha = if (strand == 0) 150 else 255
            pen.strokeWidth = if (strand == 0) 1.2f else 1.9f
            canvas.drawPath(path,pen)
        }
    }

    private fun drawTicks(canvas: Canvas, played: Float) {
        var count = 0
        var filled = 0
        for (i in 2 until 284 step 4) {
            val rise = if (i < played) {
                val beat = WatchRing.wave(i / 35f - model.seconds) + WatchRing.wave(i / 13f + model.seconds * .75f)
                filled += 4
                3f + beat * 1.4f
            } else 0f
            val radius = 94f - rise
            ticks[count++] = 100f + dx[i] * radius
            ticks[count++] = 100f + dy[i] * radius
            ticks[count++] = 100f + dx[i] * 97f
            ticks[count++] = 100f + dy[i] * 97f
        }
        pen.strokeWidth = 2.1f
        pen.color = accent
        if (filled > 0) canvas.drawLines(ticks,0,filled,pen)
        pen.color = 0x55ffffff
        if (filled < count) canvas.drawLines(ticks,filled,count - filled,pen)
    }

    private fun drawOrbits(canvas: Canvas, played: Float) {
        pen.strokeWidth = 1.25f
        canvas.drawArc(orbit,WatchRing.START,played,false,pen)
        var i = 12
        while (i + 3 < played) {
            val x = 100f + dx[i] * WatchRing.RADIUS
            val y = 100f + dy[i] * WatchRing.RADIUS
            pen.style = Paint.Style.STROKE
            pen.alpha = 165
            canvas.drawCircle(x,y,3f,pen)
            val phase = i / 90f + model.seconds * .625f
            val u = 3f * WatchRing.wave(phase)
            val v = 3f * WatchRing.wave(phase + .25f)
            pen.style = Paint.Style.FILL
            pen.alpha = 255
            canvas.drawCircle(x + u,y + v,1.45f,pen)
            canvas.drawCircle(x - u,y - v,1.45f,pen)
            i += 24
        }
    }

    private fun drawDots(canvas: Canvas, played: Float) {
        pen.alpha = 104
        pen.strokeWidth = 1f
        canvas.drawArc(orbit,WatchRing.START,played,false,pen)
        pen.style = Paint.Style.FILL
        var i = 2
        while (i + 2 < played) {
            val beat = .5f + .5f * WatchRing.wave(i / 44f - model.seconds)
            val peak = beat * beat * beat
            pen.alpha = 158 + (97 * peak).toInt()
            canvas.drawCircle(100f + dx[i] * WatchRing.RADIUS, 100f + dy[i] * WatchRing.RADIUS,
                1.3f + 1.8f * peak, pen)
            i += 5
        }
    }
}
