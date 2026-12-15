package music.tune.android

import android.content.Context
import android.graphics.*
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.animation.OvershootInterpolator
import android.widget.LinearLayout
import kotlin.math.sin

/** System gestures stay below the hit area. The page owns the translucent fade. */
internal class DockTabs(context: Context, private val ui: TuneUi) : LinearLayout(context) {
    private val indicators = mutableListOf<Pair<IconView,android.widget.TextView>>()
    var selectedTintColor = ui.palette.accentText
    var selectedIndex = 0
        private set
    var onTabSelected: ((Int) -> Unit)? = null
    var onTabReselected: ((Int) -> Unit)? = null

    fun setTabs(items: List<Pair<String,Symbol>>) {
        orientation = HORIZONTAL
        val margin = ((context.resources.configuration.screenWidthDp - 660) / 2).coerceAtLeast(0)
        setPadding(ui.dp(margin), 0, ui.dp(margin), 0)
        items.forEachIndexed { i, (name, symbol) ->
            val icon = IconView(context, symbol, ui.palette.muted).apply { iconSize = 25 }
            val label = ui.line(name, 11, ui.palette.muted, true).apply { gravity = Gravity.CENTER }
            indicators.add(icon to label)
            addView(ui.column().apply {
                gravity = Gravity.CENTER
                contentDescription = name
                isFocusable = true
                addView(icon, LayoutParams(ui.dp(29),ui.dp(29)))
                addView(ui.space(2))
                addView(label)
                pressFeedback(.94f)
                setOnClickListener {
                    if (i == selectedIndex) onTabReselected?.invoke(i)
                    else onTabSelected?.invoke(i)
                }
            },LayoutParams(0,-1,1f))
        }
    }
    fun setSelectedQuietly(index: Int) {
        val changed = index != selectedIndex && isAttachedToWindow
        selectedIndex = index
        indicators.forEachIndexed { i,(icon,label) ->
            val active = i == index
            getChildAt(i).isSelected = active
            val color = if (active) selectedTintColor else if (ui.palette.light) 0xff555555.toInt() else 0xffc1c1c1.toInt()
            label.setTextColor(color)
            icon.tint = color
            icon.invalidate()
            if (active && changed && android.animation.ValueAnimator.areAnimatorsEnabled()) {
                icon.animate().cancel()
                icon.scaleX = .84f
                icon.scaleY = .84f
                icon.animate().scaleX(1f).scaleY(1f).setDuration(230).setInterpolator(OvershootInterpolator(1.6f)).start()
            }
        }
    }
}

/** Broad pools of light, sampled well below display resolution and filtered when drawn. */
internal class SignalArt(private val activity: MainActivity) : View(activity) {
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val bounds = Rect()
    private var surface: Bitmap? = null
    private var pixels = IntArray(0)
    private var edge = FloatArray(0)
    private var drift = FloatArray(0)
    private val hsv = FloatArray(3)
    private val light = FloatArray(9)
    private val target = FloatArray(9)
    private var accent = 0
    private var background = 0
    private var tone: Int? = null
    @Volatile private var requestedTone: Int? = null
    private var phase = 0f
    private var dirty = true
    private var onScreen = false
    private var lastTick = 0L
    private var pending = false
    private val frame = Runnable {
        pending = false
        if (onScreen && !covered) invalidate()
    }

    var covered = false
        set(value) {
            if (field == value) return
            field = value
            if (value) stopFrame() else invalidate()
        }
    var hasTrack = false
        set(value) {
            if (field == value) return
            field = value
            stopFrame()
            invalidate()
        }
    var playing = false
        set(value) {
            if (field == value) return
            field = value
            stopFrame()
            invalidate()
        }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        activity.playbackMotion.observe(this)
    }

    // Only the UI thread touches the bitmap and palette. A late image callback
    // can safely request a redraw without queueing one runnable per colour.
    fun coverTone(value: Int?) {
        if (requestedTone == value) return
        requestedTone = value
        postInvalidateOnAnimation()
    }

    private fun stopFrame() {
        if (pending) removeCallbacks(frame)
        pending = false
        lastTick = 0L
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        onScreen = isVisible
        if (isVisible) invalidate() else stopFrame()
    }

    override fun onDetachedFromWindow() {
        onScreen = false
        stopFrame()
        super.onDetachedFromWindow()
    }

    private fun fade(v: Float, span: Float): Float {
        val x = (minOf(v, 1f - v) / span).coerceIn(0f, 1f)
        return x * x * (3f - 2f * x)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        if (w <= 0 || h <= 0) return
        bounds.set(0, 0, w, h)
        val columns = (w / 6).coerceIn(112, 184)
        val rows = (h / 6).coerceIn(88, 154)
        if (surface?.width == columns && surface?.height == rows) return
        surface = Bitmap.createBitmap(columns, rows, Bitmap.Config.ARGB_8888)
        pixels = IntArray(columns * rows)
        drift = FloatArray(columns)
        edge = FloatArray(columns * rows) { i ->
            val x = (i % columns).toFloat() / (columns - 1)
            val y = (i / columns).toFloat() / (rows - 1)
            val a = (x - .5f) * 1.84f
            val b = (y - .54f) * 2.12f
            val r = (1.24f - a * a - b * b).coerceIn(0f,1f)
            r * r * (3f - 2f * r) * fade(x,.24f) * fade(y,.31f)
        }
        dirty = true
    }

    private fun setLight(index: Int, hue: Float, saturation: Float, strength: Float, accentShare: Float = 0f) {
        hsv[0] = (hue + 360f) % 360f
        hsv[1] = saturation.coerceIn(0f, 1f)
        hsv[2] = 1f
        val color = androidx.core.graphics.ColorUtils.blendARGB(Color.HSVToColor(hsv), accent, accentShare)
        target[index] = (Color.red(color) - Color.red(background)) * strength
        target[index + 1] = (Color.green(color) - Color.green(background)) * strength
        target[index + 2] = (Color.blue(color) - Color.blue(background)) * strength
    }

    private fun palette(theme: TuneColors, cover: Int?, animate: Boolean) {
        val snap = !animate || background != theme.background || (tone == null) != (cover == null)
        background = theme.background
        accent = theme.accent
        tone = cover
        Color.colorToHSV(cover ?: accent, hsv)
        val hue = hsv[0]
        val saturation = hsv[1]
        val strength = if (theme.light) .66f else 1f
        if (cover == null) {
            val neon = hue > 307f || hue < 15f
            val base = if (saturation < .1f) 216f else hue
            val chroma = if (saturation < .1f) .32f else .94f
            setLight(0, base + if (neon) 18f else -8f, chroma, .86f * strength)
            setLight(3, base - if (neon) 37f else 29f, chroma, .85f * strength)
            setLight(6, base + if (neon) -7f else 9f, chroma * .66f, .72f * strength)
        } else {
            // Recover colour from a dim sleeve without making grey covers red.
            val neutral = saturation < .095f
            val base = if (neutral) 215f else hue
            val chroma = if (neutral) .24f else (.34f + saturation * .87f).coerceAtMost(.89f)
            setLight(0, base - 9f, chroma, .57f * strength)
            setLight(3, base + 14f, chroma * .94f, .53f * strength, .075f)
            setLight(6, base - 24f, chroma * .84f, .38f * strength, .18f)
        }
        if (snap) target.copyInto(light)
        dirty = true
    }

    private fun cloud(x: Float, y: Float): Float {
        val distance = 1f + .55f * (x * x + y * y)
        return 1f / (distance * distance)
    }

    private fun drawField(bitmap: Bitmap) {
        val w = bitmap.width
        val h = bitmap.height
        val t = phase
        val idle = tone == null
        // Independent, low-frequency pulses. Compute once per frame, outside the pixel loop.
        val inhale = if (idle) 0f else sin(1.34f * t)
        val echo = if (idle) 0f else sin(1.09f * t + 1.94f)
        val reach = if (idle) .202f else .268f + .043f * inhale
        val range = if (idle) .115f else .092f
        val warp = if (idle) .096f else .059f
        val spreadA = 4.7f - .95f * inhale
        val spreadB = 4.4f - .8f * echo
        val riseA = 3.64f + .55f * echo
        val riseB = 3.28f + .58f * inhale
        val left = .5f - reach + range * sin(.83f * t)
        val right = .5f + reach + range * sin(.69f * t + .7f)
        val top = .40f + range * sin(t + 2.9f)
        val bottom = .60f + range * sin(.79f * t)
        val bounce = .5f + .218f * sin(.61f * t + .5f)
        val depth = .34f + .115f * sin(.71f * t)
        val lift = .86f + .13f * sin(.81f * t + .2f)
        val leftLight = lift + .17f * inhale
        val rightLight = 1.77f - lift + .16f * echo
        val indexX = 1f / (w - 1)
        val indexY = 1f / (h - 1)
        for (i in 0 until w) {
            val x = i * indexX
            drift[i] = warp * (sin(8f * x + t) + .57f * sin(13f * x - .7f * t))
        }
        val red = Color.red(background)
        val green = Color.green(background)
        val blue = Color.blue(background)
        var k = 0
        for (row in 0 until h) {
            val y = row * indexY
            val offset = warp * sin(9f * y - t)
            for (col in 0 until w) {
                val x = col * indexX + offset
                val v = y + drift[col]
                val a = cloud((x - left + .27f * (v - top)) * spreadA, (v - top) * riseA) * leftLight
                val b = cloud((x - right + .32f * (v - bottom)) * spreadB, (v - bottom) * riseB) * rightLight
                val c = cloud((x - bounce) * 4.25f, (v - depth) * 4.74f) +
                    .72f * cloud((x + bounce - 1f) * 5.3f, (v - .68f) * 4.1f)
                val e = if (idle) {
                    val dx = col * indexX - .5f
                    val dy = y - .61f
                    edge[k] * (.3f + .7f * ((dx * dx + dy * dy) * 18f).coerceAtMost(1f))
                } else edge[k]
                val r = red + e * (a * light[0] + b * light[3] + c * light[6])
                val g = green + e * (a * light[1] + b * light[4] + c * light[7])
                val z = blue + e * (a * light[2] + b * light[5] + c * light[8])
                pixels[k++] = Color.rgb(channel(r), channel(g), channel(z))
            }
        }
        bitmap.setPixels(pixels, 0, w, 0, 0, w, h)
    }

    private fun channel(value: Float) = (value + .5f).toInt().coerceIn(0, 255)

    override fun onDraw(c: Canvas) {
        val bitmap = surface ?: return
        val theme = activity.ui.palette
        val live = (!hasTrack || playing) && onScreen && !covered && activity.playbackMotion.enabled && isShown && windowVisibility == VISIBLE
        val cover = requestedTone
        if (cover != tone || theme.accent != accent || theme.background != background) {
            palette(theme, cover, live)
        }
        val now = SystemClock.uptimeMillis()
        val interval = if (playing) 33L else 50L
        if (!live) {
            stopFrame()
            if (!light.contentEquals(target)) {
                target.copyInto(light)
                dirty = true
            }
        } else if (lastTick == 0L || now - lastTick >= interval - 2L) {
            val dt = if (lastTick == 0L) 0f else (now - lastTick).coerceAtMost(160L) * .001f
            lastTick = now
            phase += dt * if (playing) .94f else .58f
            if (phase >= 628.31854f) phase -= 628.31854f
            for (i in light.indices) light[i] += (target[i] - light[i]) * (dt * 5f)
            dirty = true
        }
        if (dirty) {
            drawField(bitmap)
            dirty = false
        }
        c.drawBitmap(bitmap, null, bounds, paint)
        if (live && !pending) {
            val delay = (interval - (SystemClock.uptimeMillis() - lastTick)).coerceAtLeast(1L)
            pending = postDelayed(frame, delay)
        }
    }
}
