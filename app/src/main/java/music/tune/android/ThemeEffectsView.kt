package music.tune.android

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/** Transparent layer between a theme's still image and the music controls. */
internal class ThemeEffectsView(context: Context, themeId: String, private val motion: Boolean) : View(context) {
    private enum class Style(val count: Int) {
        SNOW(46), PETALS(11), STARS(19), BUBBLES(10), ICE(15), LIGHTS(12), EMBERS(14), NONE(0)
    }

    private val style = when (themeId) {
        "winter" -> Style.SNOW
        "akane", "sakura" -> Style.PETALS
        "eclipse", "orbit" -> Style.STARS
        "aquarium" -> Style.BUBBLES
        "freeze" -> Style.ICE
        "aero", "lantern" -> Style.LIGHTS
        "kokou", "knights" -> Style.EMBERS
        else -> Style.NONE
    }
    private val seed = themeId.hashCode()
    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val petal = if (style == Style.PETALS) Path().apply {
        moveTo(0f, 1f)
        cubicTo(-0.75f, 0.42f, -0.94f, -0.96f, -0.25f, -1f)
        lineTo(0f, -0.70f)
        lineTo(0.23f, -0.98f)
        cubicTo(0.97f, -0.88f, 0.64f, 0.54f, 0f, 1f)
        close()
    } else null

    private class Particle(rng: Random) {
        val x = rng.nextFloat()
        val y = rng.nextFloat()
        val phase = rng.nextFloat() * 6.283185f
        val depth = rng.nextFloat()
        val speed = 0.6f + rng.nextFloat() * 0.4f
    }

    private var particles = emptyArray<Particle>()
    private var lastTime = 0L
    private var elapsed = 0f
    private var visible = false
    private var pending = false
    private val frame = Runnable {
        pending = false
        if (visible && !covered && isShown) invalidate()
    }

    /** Height reserved by the bottom navigation, mini player and system bars in pixels. */
    var dockInsetPx = (148f * density).roundToInt()
        set(value) {
            if (value == field) return
            field = value.coerceAtLeast(0)
            invalidate()
        }

    var covered = false
        set(value) {
            if (field == value) return
            field = value
            if (value) stopFrames() else invalidate()
        }

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean = false

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val area = (w / density) * (h / density)
        val count = (style.count * sqrt(area / (360f * 760f)).coerceIn(0.55f, 2f)).roundToInt()
        if (particles.size != count) {
            val rng = Random(seed)
            particles = Array(count) { Particle(rng) }
        }
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (hasWindowFocus) invalidate() else stopFrames()
    }

    private fun stopFrames() {
        if (pending) removeCallbacks(frame)
        pending = false
        lastTime = 0L
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        visible = isVisible
        if (isVisible) invalidate() else stopFrames()
    }

    override fun onDetachedFromWindow() {
        visible = false
        stopFrames()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        if (covered || particles.isEmpty()) return
        val animate = motion && hasWindowFocus() && visible && isAttachedToWindow && isShown && ValueAnimator.areAnimatorsEnabled()
        if (animate) {
            val now = SystemClock.uptimeMillis()
            if (lastTime != 0L) elapsed += (now - lastTime).coerceIn(0L, 100L) / 1000f
            lastTime = now
        } else stopFrames()

        val w = width / density
        val h = height / density
        canvas.save()
        canvas.scale(density, density)
        for (particle in particles) drawParticle(canvas, particle, w, h)
        if (style == Style.SNOW) {
            val ground = h - dockInsetPx / density - 7f
            if (ground >= 96f && w >= 190f) WinterDecor.corners(canvas, paint, w, ground)
        }
        canvas.restore()

        if (animate && !pending) {
            pending = true
            postOnAnimationDelayed(frame, if (style == Style.STARS) 48L else 24L)
        }
    }

    private fun drawParticle(c: Canvas, p: Particle, w: Float, h: Float) {
        val depth = p.depth
        val time = elapsed * p.speed
        val angle = p.phase + time * 0.90f
        val sway = sin(angle)
        val rise = when (style) {
            Style.SNOW -> 18f + depth * 33f
            Style.PETALS -> 18f + depth * 19f
            Style.ICE -> 9f + depth * 15f
            Style.BUBBLES -> -10f - depth * 20f
            Style.EMBERS, Style.LIGHTS -> -5f - depth * 12f
            else -> 0f
        }
        val span = h + 24f
        val y = ((p.y * span + rise * time) % span + span) % span - 12f
        val x = p.x * w + if (style == Style.STARS) 0f else sway * (4f + depth * 13f)
        val radius = 0.55f + depth * 1.15f
        val opacity = (47 + depth * 85 + sway * 16).roundToInt()
        when (style) {
            Style.SNOW -> {
                paint.color = 0xffeffaff.toInt()
                if (depth > 0.78f) {
                    paint.alpha = 22
                    c.drawCircle(x, y, radius * 2.2f, paint)
                }
                paint.alpha = opacity
                c.drawCircle(x, y, radius, paint)
            }
            Style.PETALS -> {
                paint.color = if (depth > 0.5f) 0xffffb3ca.toInt() else 0xffffe0e9.toInt()
                paint.alpha = opacity
                val size = 2.7f + depth * 3.3f
                c.save()
                c.translate(x, y)
                c.rotate(p.phase * 57.3f + time * 28f)
                c.scale(size * (0.65f + 0.35f * sin(angle * 1.6f)), size)
                c.drawPath(petal!!, paint)
                c.restore()
            }
            Style.BUBBLES -> {
                val r = radius * 3.5f
                paint.color = 0xffb7f5ff.toInt()
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 0.65f
                paint.alpha = opacity / 2
                c.drawCircle(x, y, r, paint)
                paint.style = Paint.Style.FILL
                paint.alpha = opacity
                c.drawCircle(x - r * 0.35f, y - r * 0.5f, r * 0.15f, paint)
            }
            Style.STARS, Style.ICE -> {
                paint.color = if (style == Style.ICE) 0xffbbeaff.toInt() else 0xffece0ff.toInt()
                val r = radius * (0.68f + 0.30f * sway)
                paint.alpha = opacity
                c.drawCircle(x, y, r, paint)
                if (depth > 0.67f) {
                    paint.strokeWidth = 0.55f
                    c.drawLine(x - r * 2.8f, y, x + r * 2.8f, y, paint)
                    c.drawLine(x, y - r * 3.7f, x, y + r * 3.7f, paint)
                }
            }
            Style.EMBERS, Style.LIGHTS -> {
                paint.color = if (style == Style.EMBERS) 0xffffc485.toInt() else 0xffc7fff2.toInt()
                paint.alpha = opacity / 6
                c.drawCircle(x, y, radius * 3.5f, paint)
                paint.alpha = opacity
                c.drawCircle(x, y, radius, paint)
            }
            Style.NONE -> Unit
        }
    }
}

/** Small transparent tree for winter buttons, sized like the other inline icons. */
internal class WinterTreeDrawable(context: Context) : Drawable() {
    private val size = (20f * context.resources.displayMetrics.density).roundToInt()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var drawableAlpha = 255

    override fun getIntrinsicWidth() = size
    override fun getIntrinsicHeight() = size

    override fun draw(canvas: Canvas) {
        val side = minOf(bounds.width(), bounds.height()).toFloat()
        if (side <= 0f || drawableAlpha == 0) return
        WinterDecor.tree(canvas, paint, bounds.exactCenterX(), bounds.exactCenterY() + side * 0.5f, side, drawableAlpha)
    }

    override fun setAlpha(alpha: Int) {
        drawableAlpha = alpha.coerceIn(0, 255)
        invalidateSelf()
    }

    override fun getAlpha() = drawableAlpha

    override fun setColorFilter(filter: ColorFilter?) {
        paint.colorFilter = filter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Android")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}

/** Original 24-unit drawings shared by the background and button icon. */
private object WinterDecor {
    private val branch = Path().apply {
        moveTo(0f, -10f)
        quadTo(2.6f, -4f, 7f, -1f)
        quadTo(7.85f, -0.3f, 6.2f, 0.1f)
        quadTo(0f, 1.55f, -6.2f, 0.1f)
        quadTo(-7.85f, -0.3f, -7f, -1f)
        quadTo(-2.6f, -4f, 0f, -10f)
        close()
    }
    private val snow = Path().apply {
        moveTo(0f, -10f)
        quadTo(1.6f, -6.3f, 4f, -3.7f)
        quadTo(3f, -2.9f, 1.6f, -4.1f)
        quadTo(0.2f, -2.3f, -1.5f, -3.7f)
        quadTo(-3.2f, -2.8f, -4f, -3.7f)
        quadTo(-1.6f, -6.3f, 0f, -10f)
    }
    private val star = Path().apply {
        moveTo(0f, -2.2f)
        lineTo(0.65f, -0.65f)
        lineTo(2.2f, 0f)
        lineTo(0.65f, 0.65f)
        lineTo(0f, 2.2f)
        lineTo(-0.65f, 0.65f)
        lineTo(-2.2f, 0f)
        lineTo(-0.65f, -0.65f)
        close()
    }

    private fun Paint.ink(rgb: Int, opacity: Int) {
        color = rgb or (opacity shl 24)
    }

    fun corners(c: Canvas, p: Paint, w: Float, y: Float) {
        val size = (w * 0.095f).coerceIn(26f, 39f)
        p.ink(0xbad4fa, 42)
        c.drawOval(w - size * 1.68f, y - 2f, w - 3f, y + 1.5f, p)
        tree(c, p, w - size * 1.18f, y, size, 156)
        snowman(c, p, w - size * 0.53f, y, size * 0.86f)
    }

    fun tree(c: Canvas, p: Paint, x: Float, bottom: Float, size: Float, opacity: Int) {
        c.save()
        c.translate(x, bottom)
        c.scale(size / 24f, size / 24f)
        p.ink(0xa26452, opacity)
        c.drawRoundRect(-1.45f, -5f, 1.45f, 0f, 0.65f, 0.65f, p)
        tier(c, p, -3.6f, 1.18f, 0x207261, opacity)
        tier(c, p, -8.6f, 0.94f, 0x2c907c, opacity)
        tier(c, p, -13.25f, 0.79f, 0x47b09a, opacity)
        p.ink(0xff8296, opacity)
        c.drawCircle(-2.05f, -12.25f, 0.94f, p)
        c.drawCircle(4.8f, -4.7f, 0.95f, p)
        p.ink(0xffdf8a, opacity)
        c.drawCircle(3.5f, -9.5f, 0.95f, p)
        c.drawCircle(-4.5f, -5.2f, 0.88f, p)
        c.translate(0f, -21.75f)
        c.drawPath(star, p)
        c.restore()
    }

    private fun tier(c: Canvas, p: Paint, y: Float, scale: Float, color: Int, opacity: Int) {
        c.save()
        c.translate(0f, y)
        c.scale(scale, scale)
        p.ink(color, opacity)
        c.drawPath(branch, p)
        p.ink(0xe4faff, opacity)
        c.drawPath(snow, p)
        c.restore()
    }

    private fun snowman(c: Canvas, p: Paint, x: Float, bottom: Float, size: Float) {
        c.save()
        c.translate(x, bottom)
        c.scale(size / 24f, size / 24f)
        p.ink(0xacc4df, 220)
        p.strokeWidth = 0.9f
        c.drawLine(-5f, -7f, -9f, -11f, p)
        c.drawLine(5f, -7f, 9f, -11f, p)
        c.drawOval(-6.85f, -12f, 6.85f, 0f, p)
        p.ink(0xe1f6ff, 235)
        c.drawCircle(-0.8f, -6.1f, 5.9f, p)
        c.drawCircle(-0.6f, -14.6f, 5.3f, p)
        p.ink(0x253555, 235)
        c.drawCircle(-3f, -14.9f, 0.62f, p)
        c.drawCircle(0.5f, -14.9f, 0.62f, p)
        c.drawCircle(-0.6f, -6.6f, 0.67f, p)
        c.drawCircle(-0.6f, -3.8f, 0.67f, p)
        p.ink(0xff915d, 255)
        c.drawRoundRect(-4.5f, -13.5f, -0.7f, -12.25f, 0.63f, 0.63f, p)
        p.ink(0xdb4366, 240)
        c.drawRoundRect(-5.6f, -11.8f, 5.1f, -9.1f, 1.35f, 1.35f, p)
        c.drawRoundRect(1.65f, -10.4f, 4.1f, -5f, 1f, 1f, p)
        c.rotate(-8f, 0f, -17f)
        c.drawRoundRect(-5.45f, -22f, 4.7f, -16.45f, 3.2f, 3.2f, p)
        p.ink(0xff8492, 250)
        c.drawRoundRect(-6.3f, -18.7f, 5.55f, -16.2f, 1.25f, 1.25f, p)
        p.ink(0xf4fcff, 255)
        c.drawCircle(0f, -22.4f, 1.52f, p)
        c.restore()
    }
}
