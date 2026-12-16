package music.tune.android

import android.graphics.Canvas
import android.graphics.Paint
import android.os.PowerManager
import android.view.View
import java.util.Locale
import kotlin.math.roundToInt

internal fun analysisLabel(track: Track, profile: AudioProfile?, original: Boolean): String = buildList {
    val bpm = profile?.tempo ?: track.waveBpm?.takeIf { original }
    val energy = profile?.energy ?: track.waveEnergy?.takeIf { original }
    bpm?.takeIf { it in 35f..240f }?.let { add("≈ " + it.roundToInt() + " BPM") }
    energy?.takeIf { it in 0f..1f }?.let { add("Энергия " + (100 * it).roundToInt() + "%") }
    if (original) {
        track.loudness?.takeIf { it.isFinite() }?.let { add(String.format(Locale.getDefault(), "%.1f LUFS", it)) }
        track.peak?.takeIf { it.isFinite() }?.let { add(String.format(Locale.getDefault(), "%.1f dBTP", it)) }
    }
}.joinToString("   ·   ")

/** Reads the same timestamped PCM as the EQ seek bar. No microphone or generated signal. */
internal class TrackSpectrum(private val host: MainActivity, private val trackId: String) : View(host) {
    private val token = Any()
    private val power = context.getSystemService(PowerManager::class.java)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fft = FloatArray(SpectrumCapture.BANDS)
    private val bars = FloatArray(fft.size)
    private val labelSize = host.ui.dp(12).toFloat()
    private val colors = host.ui.palette

    init {
        contentDescription = "Спектр записи от низких частот к высоким. 32 полосы."
        paint.textSize = labelSize
    }

    override fun onDetachedFromWindow() {
        PlayedSpectrum.release(token)
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val player = host.controller
        val playing = player?.isPlaying == true && player.currentMediaItem?.mediaId == trackId
        val saving = power?.isPowerSaveMode == true
        val measured = if (playing && isShown) {
            PlayedSpectrum.request(token, saving).read(player.currentPosition, fft)
        } else {
            PlayedSpectrum.release(token)
            false
        }
        val step = width.toFloat() / fft.size
        val bottom = height - 2f * labelSize
        paint.color = colors.muted
        for (i in 0..3) {
            paint.alpha = 40
            val y = bottom * i / 3
            canvas.drawLine(0f, y, width.toFloat(), y, paint)
        }
        paint.alpha = 255
        paint.textAlign = Paint.Align.LEFT
        canvas.drawText("Низкие", 0f, height - labelSize * .5f, paint)
        paint.textAlign = Paint.Align.RIGHT
        canvas.drawText("Высокие", width.toFloat(), height - labelSize * .5f, paint)
        paint.textAlign = Paint.Align.CENTER
        canvas.drawText("−60 … 0 dBFS", width / 2f, height - labelSize * .5f, paint)
        if (!measured) {
            bars.fill(0f)
            canvas.drawText(if (playing) "Ожидаем сигнал" else "Нет воспроизведения",
                width / 2f, bottom * .55f, paint)
        } else {
            paint.color = colors.accentText
            for (i in bars.indices) {
                val x = i * step
                bars[i] = maxOf(fft[i], bars[i] * if (saving) .56f else .80f)
                if (bars[i] > 0) canvas.drawRoundRect(x + step * .1f, bottom * (1f - bars[i]),
                    x + step * .9f, bottom, step / 3, step / 3, paint)
            }
        }
        if (isShown) postInvalidateDelayed(if (!playing) 400L else if (saving) 100L else 40L)
    }
}
