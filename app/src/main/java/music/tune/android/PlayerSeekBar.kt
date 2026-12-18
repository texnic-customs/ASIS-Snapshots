package music.tune.android

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.SharedPreferences
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.os.SystemClock
import android.view.Display
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.SeekBar
import androidx.core.graphics.ColorUtils
import androidx.media3.common.Player
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin

internal enum class TrackScale(val id: String, val title: String, val animated: Boolean = true) {
    COMET("comet", "Комета"),
    EQUALIZER("played", "Эквалайзер слева"),
    RIBBON("ribbon", "Лента"),
    ORBITS("orbits", "Орбиты"),
    METRONOME("metronome", "Метроном"),
    CLASSIC("classic", "Классика", animated = false);

    companion object {
        fun from(id: String?) = entries.firstOrNull { it.id == id } ?: RIBBON
    }
}

internal val trackScaleOptions = TrackScale.entries
    .filterNot { BuildConfig.IS_WATCH && it == TrackScale.EQUALIZER }
    .map { it.id to it.title }

/** Smoothly taper ornaments at both ends of the played interval. */
internal fun scaleEnvelope(x: Float, distance: Float, ramp: Float): Float {
    if (ramp <= 0f || x <= 0f || x >= distance) return 0f
    val t = (minOf(x, distance - x) / ramp).coerceAtMost(1f)
    return t * t * (3f - 2f * t)
}

/** The touch mapping and thumb share the same two inset endpoints. */
internal fun seekCenter(width: Int, inset: Int, tick: Int, limit: Int, rtl: Boolean): Float {
    val edge = inset.coerceIn(0, width.coerceAtLeast(0) / 2)
    val fraction = if (limit <= 0) 0f else tick.coerceIn(0, limit).toFloat() / limit
    return edge + (width - 2 * edge) * (if (rtl) 1f - fraction else fraction)
}

/** All decorations stay on the played side. Only the equalizer uses live PCM levels. */
private class PositionWave(private val host: View, preview: TrackScale? = null) :
    View.OnAttachStateChangeListener {
    private val unit = host.resources.displayMetrics.density
    private val motion = PlaybackMotion.forProgress(host)
    // A picker owns a draft. Only the live player listens for committed changes.
    private val preferences = if (preview == null) (host.context.applicationContext as? TuneApp)?.store?.preferences else null
    private var scale = preview ?: TrackScale.RIBBON
    private val styleListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key == STYLE) readStyle()
    }
    private val bounds = Rect()
    private val path = Path()
    private val brush = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val bars = FloatArray(MAX_BARS * 4)
    private val spectrumToken = Any()
    private val measured = FloatArray(SpectrumCapture.BANDS)
    private val levels = FloatArray(SpectrumCapture.BANDS)
    private var spectrumPlayer: Player? = null
    private val spectrumListener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            if (events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION) || events.contains(Player.EVENT_POSITION_DISCONTINUITY)) {
                levels.fill(0f)
            }
            if (!player.isPlaying) hold()
            host.invalidate()
        }
    }
    private var phaseMs = 0L
    private var lastTime = 0L
    private var posted = false
    private val tick = Runnable {
        posted = false
        if (playing && !covered && host.isShown) host.invalidate()
    }
    var playing = false
        set(value) {
            if (field == value) return
            field = value
            if (!value) hold()
            host.invalidate()
        }
    var covered = false
        set(value) {
            if (field == value) return
            field = value
            if (value) hold() else host.invalidate()
        }

    init {
        host.addOnAttachStateChangeListener(this)
    }

    private fun readStyle() = setStyle(TrackScale.from(preferences?.getString(STYLE, null)))

    fun setStyle(style: TrackScale) {
        scale = if (BuildConfig.IS_WATCH && style == TrackScale.EQUALIZER) TrackScale.CLASSIC else style
        if (scale != TrackScale.EQUALIZER) unbindSpectrum()
        if (!scale.animated) hold()
        host.invalidate()
    }

    private fun unbindSpectrum() {
        if (spectrumPlayer == null) return
        spectrumPlayer?.removeListener(spectrumListener)
        spectrumPlayer = null
        PlayedSpectrum.release(spectrumToken)
        levels.fill(0f)
    }

    override fun onViewAttachedToWindow(v: View) {
        preferences?.registerOnSharedPreferenceChangeListener(styleListener)
        if (preferences != null) readStyle()
    }

    override fun onViewDetachedFromWindow(v: View) {
        preferences?.unregisterOnSharedPreferenceChangeListener(styleListener)
        unbindSpectrum()
        hold()
    }

    private fun hold() {
        if (spectrumPlayer != null) PlayedSpectrum.release(spectrumToken)
        lastTime = 0L
        if (posted) {
            host.removeCallbacks(tick)
            posted = false
        }
    }

    private fun advance() {
        var delayMs = motion.progressDelayMs
        if (!playing || covered || delayMs == 0L || !host.isShown || host.windowVisibility != View.VISIBLE ||
            host.display?.state != Display.STATE_ON || !host.getLocalVisibleRect(bounds)) {
            hold()
            return
        }
        val now = SystemClock.uptimeMillis()
        if (scale == TrackScale.EQUALIZER) {
            // The settings preview follows actual playback too, including pause/resume.
            val player = (host.context as? MainActivity)?.controller
            if (spectrumPlayer !== player) {
                unbindSpectrum()
                spectrumPlayer = player
                player?.addListener(spectrumListener)
            }
            if (player == null || !player.isPlaying) {
                hold()
                return
            }
            val saving = !motion.enabled
            if (saving) delayMs = 92L
            val capture = PlayedSpectrum.request(spectrumToken, saving)
            val elapsed = if (lastTime == 0L) 40L else (now - lastTime).coerceIn(0L, 120L)
            val decay = exp(-elapsed / 85f)
            val pos = player.currentPosition
            val positionMs = AudioClockSink.spectrumPositionMs(now, pos)
            if (capture.readPlayback(positionMs, pos, measured) == SpectrumSignal.NONE) measured.fill(0f)
            for (i in levels.indices) {
                val value = measured[i]
                levels[i] = if (value >= levels[i]) value else value + (levels[i] - value) * decay
            }
        }
        if (lastTime != 0L) phaseMs += (now - lastTime).coerceIn(0L, 80L)
        lastTime = now
        // Never queue multiple ticks when the player also sends progress events.
        if (!posted) {
            posted = true
            host.postOnAnimationDelayed(tick, if (host.hasWindowFocus()) delayMs else maxOf(delayMs, 250L))
        }
    }

    fun drawPlayed(canvas: Canvas, start: Float, current: Float, width: Float, accent: Int, stroke: Float) {
        val center = host.height * .5f
        val distance = abs(current - start)
        if (distance <= 0f) {
            hold()
            return
        }
        val direction = if (current > start) 1f else -1f
        val visible = scale.animated && distance > 5f * unit && center > stroke
        if (visible) advance() else hold()
        val save = canvas.save()
        // The local x axis starts at the beginning of the track, including in RTL.
        canvas.translate(start, center)
        canvas.scale(direction, 1f)
        canvas.clipRect(-stroke * .5f, -center, distance, center)
        val effect = if (visible) scale else TrackScale.CLASSIC
        if (effect == TrackScale.EQUALIZER) drawBars(canvas, distance, accent, center)
        brush.strokeWidth = stroke
        brush.color = accent
        when (effect) {
            TrackScale.CLASSIC, TrackScale.EQUALIZER -> canvas.drawLine(0f, 0f, distance, 0f, brush)
            TrackScale.COMET -> drawComet(canvas, distance, accent, stroke, center)
            TrackScale.RIBBON -> drawRibbon(canvas, distance, accent, stroke, center)
            TrackScale.ORBITS -> drawOrbits(canvas, distance, accent, stroke, center)
            TrackScale.METRONOME -> drawMetronome(canvas, width, distance, accent, stroke, center)
        }
        canvas.restoreToCount(save)
    }

    private fun drawRibbon(canvas: Canvas, distance: Float, accent: Int, stroke: Float, center: Float) {
        val height = minOf(6.6f * unit, center - stroke)
        val samples = (distance / (1.8f * unit)).roundToInt().coerceIn(12, 360)
        val phase = (phaseMs / 7L).toInt()
        // Two fine strands move at slightly different rates and meet at the thumb.
        for (strand in 0..1) {
            path.rewind()
            path.moveTo(0f, 0f)
            for (i in 1 until samples) {
                val x = distance * i / samples
                val beat = (x * 5.2f / unit).roundToInt() - phase
                val envelope = scaleEnvelope(x, distance, 16f * unit)
                val swell = .57f + .43f * pulse(beat / 3 - phase / 4)
                val wave = if (strand == 0) 2f * pulse(beat + 128 + (phase / 3)) - 1f else 2f * pulse(beat) - 1f
                path.lineTo(x, wave * swell * height * envelope)
            }
            path.lineTo(distance, 0f)
            brush.strokeWidth = stroke * if (strand == 0) .5f else .78f
            brush.color = if (strand == 0) ColorUtils.setAlphaComponent(accent, 112) else accent
            canvas.drawPath(path, brush)
        }
    }

    private fun drawOrbits(canvas: Canvas, distance: Float, accent: Int, stroke: Float, center: Float) {
        brush.strokeWidth = stroke * .65f
        canvas.drawLine(0f, 0f, distance, 0f, brush)
        val spacing = 62f * unit
        val height = minOf(center - stroke, 7.8f * unit)
        var x = (phaseMs % 2_400L) / 2_400f * spacing
        while (x < distance) {
            val envelope = scaleEnvelope(x, distance, 15f * unit)
            val theta = (x * 3f / unit).roundToInt() + (phaseMs / 8L).toInt()
            val radius = height * (.72f + .28f * pulse(theta)) * envelope
            if (radius > 1.5f * unit) {
                brush.strokeWidth = 1.35f * unit
                brush.color = ColorUtils.setAlphaComponent(accent, (156 * envelope).roundToInt())
                canvas.drawCircle(x, 0f, radius, brush)
                val dx = radius * (2f * pulse(theta + 64) - 1f)
                val dy = radius * (2f * pulse(theta) - 1f)
                brush.strokeWidth = 3.8f * unit * envelope
                brush.color = accent
                canvas.drawPoint(x + dx, dy, brush)
                canvas.drawPoint(x - dx, -dy, brush)
            }
            x += spacing
        }
    }

    private fun drawMetronome(canvas: Canvas, width: Float, distance: Float, accent: Int, stroke: Float, center: Float) {
        brush.strokeWidth = stroke * .45f
        brush.color = ColorUtils.setAlphaComponent(accent, 115)
        canvas.drawLine(0f, 0f, distance, 0f, brush)
        val count = (width / (7.5f * unit)).roundToInt().coerceIn(1, MAX_BARS)
        val step = width / count
        val phase = (phaseMs / 6L).toInt()
        for (i in 0 until count) {
            val x = (i + .5f) * step
            if (x >= distance) break
            val beat = pulse(phase - 23 * i)
            val swell = beat * beat * beat * scaleEnvelope(x, distance, 9f * unit)
            brush.color = ColorUtils.setAlphaComponent(accent, 165 + (90 * swell).roundToInt())
            brush.strokeWidth = minOf(center * 1.8f, stroke * .8f + 3.8f * unit * swell)
            canvas.drawPoint(x, 0f, brush)
        }
    }

    private fun drawComet(canvas: Canvas, distance: Float, accent: Int, stroke: Float, center: Float) {
        // About 5 mm. Only the last section of the line bends. Its amplitude
        // and slope both reach zero where it joins the straight track.
        val length = minOf(distance, 34f * unit)
        val amplitude = minOf(9.2f * unit, center - stroke) * minOf(1f, length / (26f * unit))
        val phase = (phaseMs / 4L).toInt()
        if (distance > length) canvas.drawLine(0f, 0f, distance - length, 0f, brush)
        path.rewind()
        path.moveTo(distance - length, 0f)
        for (i in 1..64) {
            val t = i / 64f
            val behind = (1f - t) * length
            val tip = minOf(1f, behind / (9f * unit))
            val envelope = t * t * tip * tip * (3f - 2f * tip)
            val wave = 2f * pulse((behind * 16f / unit).roundToInt() - phase) - 1f
            path.lineTo(distance - behind, wave * amplitude * envelope)
        }
        brush.strokeWidth = stroke + 3f * unit
        brush.color = ColorUtils.setAlphaComponent(accent, 38)
        canvas.drawPath(path, brush)
        brush.strokeWidth = stroke
        brush.color = accent
        canvas.drawPath(path, brush)
    }

    private fun drawBars(canvas: Canvas, distance: Float, accent: Int, center: Float) {
        brush.strokeWidth = unit * 2.1f
        val high = minOf(center - brush.strokeWidth * .5f - .5f, unit * 11.5f)
        val available = distance - unit * 5f
        if (high <= 0f || available < unit * 2f) return
        // Spread the whole spectrum over the played interval, even near the start.
        val count = (available / (unit * 4.2f)).roundToInt().coerceIn(1, MAX_BARS)
        val step = available / count
        var size = 0
        for (i in 0 until count) {
            val x = (i + .5f) * step
            val half = high * spectrumBar(levels, i, count)
            if (half <= .65f * unit) continue
            bars[size++] = x
            bars[size++] = -half
            bars[size++] = x
            bars[size++] = half
        }
        brush.color = ColorUtils.setAlphaComponent(accent, 196)
        if (size > 0) canvas.drawLines(bars, 0, size, brush)
    }

    private companion object {
        const val STYLE = "progressMotion"
        const val MAX_BARS = 180
        val cycle = FloatArray(256) { (.5 + .5 * sin(it * Math.PI / 128)).toFloat() }
        fun pulse(phase: Int) = cycle[phase and 255]
    }
}

/** A non-interactive sample. It uses the same painter and motion limits as the player. */
@SuppressLint("ViewConstructor")
internal class TrackScalePreview(private val ui: TuneUi, style: TrackScale) : View(ui.context) {
    private val wave = PositionWave(this, style).apply { playing = true }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private val unit = resources.displayMetrics.density
    var accent = ui.palette.accent
        set(value) {
            field = value
            invalidate()
        }

    fun showStyle(style: TrackScale) = wave.setStyle(style)

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(resolveSize(ui.dp(280), widthMeasureSpec), resolveSize(ui.dp(48), heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        val inset = ui.dp(18)
        if (width <= 2 * inset) return
        val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
        val start = seekCenter(width, inset, 0, 100, rtl)
        val end = seekCenter(width, inset, 100, 100, rtl)
        val current = seekCenter(width, inset, 67, 100, rtl)
        val center = height * .5f
        paint.color = 0x32ffffff
        paint.strokeWidth = unit * 3.5f
        canvas.drawLine(current, center, end, center, paint)
        wave.drawPlayed(canvas, start, current, abs(end - start), accent, paint.strokeWidth)
        paint.color = accent
        canvas.drawCircle(current, center, unit * 5.3f, paint)
    }
}

/**
 * A real SeekBar keeps native touch, keyboard and accessibility behavior.
 * Draw in view coordinates so no part of the thumb or halo ever relies on a
 * parent allowing drawing outside its padding.
 */
@SuppressLint("ViewConstructor")
internal class PlayerSeekBar(ui: TuneUi) : SeekBar(ui.context) {
    private val unit = resources.displayMetrics.density
    private val wave = PositionWave(this)
    private val brush = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private var amount = 0f
    private var animator: ValueAnimator? = null

    init {
        max = 1000
        contentDescription = "Позиция трека"
        background = null
        thumb = null
        thumbOffset = 0
        splitTrack = false
        progressDrawable = ColorDrawable(Color.TRANSPARENT)
        setPadding(ui.dp(11), 0, ui.dp(11), 0)
    }

    fun setPlaying(active: Boolean) { wave.playing = active }

    fun emphasize(active: Boolean) {
        wave.covered = active
        animator?.cancel()
        val target = if (active) 1f else 0f
        if (amount == target || !ValueAnimator.areAnimatorsEnabled()) {
            amount = target
            invalidate()
            return
        }
        animator = ValueAnimator.ofFloat(amount, target).apply {
            duration = if (active) 115 else 165
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                amount = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    fun stopMotion() {
        wave.playing = false
        wave.covered = false
        animator?.cancel()
        animator = null
        amount = 0f
    }

    override fun onDetachedFromWindow() {
        stopMotion()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
        val left = paddingLeft.toFloat()
        val right = width - paddingRight.toFloat()
        if (right <= left) return
        val start = if (rtl) right else left
        val center = height * .5f
        val current = seekCenter(width, paddingLeft, progress, max, rtl)
        val loaded = seekCenter(width, paddingLeft, secondaryProgress, max, rtl)
        val emphasis = if (isFocused && !isInTouchMode) 1f else amount
        val accent = Palette.accent
        brush.strokeWidth = unit * (3.5f + 2.5f * emphasis)
        brush.color = 0x32ffffff
        canvas.drawLine(current, center, if (rtl) left else right, center, brush)
        if (secondaryProgress > progress) {
            brush.color = 0x3cffffff
            canvas.drawLine(current, center, loaded, center, brush)
        }
        wave.drawPlayed(canvas, start, current, right - left, accent, brush.strokeWidth)
        val safeRadius = (minOf(left, center) - .5f).coerceAtLeast(0f)
        val radius = minOf(safeRadius, unit * (5.3f + 2.2f * emphasis))
        if (emphasis > 0f) {
            brush.color = ColorUtils.setAlphaComponent(accent, (57 * emphasis).toInt())
            canvas.drawCircle(current, center, minOf(safeRadius, radius + unit * 3), brush)
        }
        brush.color = if (isEnabled) accent else ColorUtils.setAlphaComponent(accent, 130)
        canvas.drawCircle(current, center, radius, brush)
    }
}
