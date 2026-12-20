package music.tune.android

import android.graphics.Canvas
import android.graphics.Paint
import android.os.PowerManager
import android.os.SystemClock
import android.view.View
import androidx.media3.common.C
import androidx.media3.common.DeviceInfo
import androidx.media3.common.Format
import androidx.media3.common.Player
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.pow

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

internal fun spectrumPcmLabel(format: SpectrumFormat?): String? = format?.let {
    val channels = when (it.channels) { 1 -> "моно"; 2 -> "стерео"; else -> "${it.channels} кан." }
    "На анализе · PCM 16 бит · ${it.rate} Гц · $channels"
}

internal fun decoderLabel(mime: String?, sampleRate: Int, channels: Int, bitrate: Int): String? {
    val codec = when (mime) {
        "audio/flac" -> "FLAC"
        "audio/mpeg" -> "MP3"
        "audio/mp4a-latm", "audio/aac" -> "AAC"
        "audio/alac" -> "ALAC"
        "audio/vorbis" -> "Vorbis"
        "audio/opus" -> "Opus"
        "audio/raw" -> "PCM"
        else -> null
    }
    val parts = listOfNotNull(codec, sampleRate.takeIf { it > 0 }?.let { "$it Гц" },
        channels.takeIf { it > 0 }?.let { "$it кан." },
        bitrate.takeIf { it >= 1000 }?.let { "${it / 1000} кбит/с" })
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
}

/** Some source paths (temporary files, explicit downloads, streamed audio)
 * have no complete file header available to the format resolver. */
internal fun Player.selectedAudio(trackId: String): Format? {
    if (playbackState != Player.STATE_READY || playerError != null ||
        currentMediaItem?.mediaId != trackId || !isCommandAvailable(Player.COMMAND_GET_TRACKS)) return null
    for (group in currentTracks.groups) {
        if (group.type != C.TRACK_TYPE_AUDIO) continue
        for (i in 0 until group.length) {
            if (!group.isTrackSelected(i)) continue
            return group.getTrackFormat(i)
        }
    }
    return null
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun Player.decoderInfo(trackId: String): String? = selectedAudio(trackId)?.let {
    decoderLabel(it.sampleMimeType, it.sampleRate, it.channelCount, it.averageBitrate)
}

// Scale the fall time by elapsed audio display time. A slow frame must not
// leave an old peak drawn over a later note for several hundred milliseconds.
internal fun spectrumDecay(deltaMs: Long): Float =
    if (deltaMs !in 0L..400L) 0f else .80f.pow(deltaMs / 40f)

internal fun missingSignalLabel(elapsedMs: Long, gotPcm: Boolean): String = when {
    elapsedMs < 2500L -> "Ожидаем сигнал"
    gotPcm -> "Не удалось синхронизировать звук"
    else -> "Нет доступа к PCM в этом режиме"
}

/** Reads the same timestamped PCM as the EQ seek bar. No microphone or generated signal. */
internal class TrackSpectrum(private val host: MainActivity, private val trackId: String) : View(host) {
    private val token = Any()
    private val power = context.getSystemService(PowerManager::class.java)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fft = FloatArray(SpectrumCapture.BANDS)
    private val bars = FloatArray(fft.size)
    private val labelSize = host.ui.dp(12).toFloat()
    private val colors = host.ui.palette
    private var waitingSince = -1L
    private var lastDrawMs = -1L
    var measuredFormat: SpectrumFormat? = null
        private set
    var buffered = false
        private set
    private var previousCapture: SpectrumCapture? = null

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
        val now = SystemClock.uptimeMillis()
        val unavailable = when {
            host.referencePlayer?.isPlaying == true -> "Играет отдельная запись SQ"
            player == null -> "Плеер не подключён"
            player.currentMediaItem?.mediaId != trackId -> "Выбран другой трек"
            player.deviceInfo.playbackType == DeviceInfo.PLAYBACK_TYPE_REMOTE -> "Звук на другом устройстве"
            player.playerError != null -> "Ошибка воспроизведения"
            player.playbackState == Player.STATE_BUFFERING -> "Буферизация"
            player.playbackState == Player.STATE_ENDED -> "Трек завершён"
            !player.playWhenReady -> "Пауза"
            !player.isPlaying -> "Нет воспроизведения"
            else -> null
        }
        val playing = unavailable == null && player != null
        val saving = power?.isPowerSaveMode == true
        val capture = if (playing && isShown && windowVisibility == VISIBLE) {
            PlayedSpectrum.request(token, saving)
        } else {
            PlayedSpectrum.release(token)
            null
        }
        if (previousCapture !== capture) {
            bars.fill(0f)
            waitingSince = -1L
            previousCapture = capture
        }
        val signal = if (capture != null && player != null) {
            val pos = player.currentPosition
            capture.readPlayback(AudioClockSink.spectrumPositionMs(now, pos), pos, fft)
        } else SpectrumSignal.NONE
        val measured = signal != SpectrumSignal.NONE
        buffered = signal == SpectrumSignal.BUFFER
        if (measured || !playing) waitingSince = -1L else if (waitingSince < 0L) waitingSince = now
        measuredFormat = capture?.format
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
            val label = unavailable ?: missingSignalLabel(now - waitingSince,measuredFormat != null)
            paint.textSize = minOf(labelSize, labelSize * width / paint.measureText(label).coerceAtLeast(1f))
            canvas.drawText(label, width / 2f, bottom * .55f, paint)
            paint.textSize = labelSize
        } else {
            paint.color = colors.accentText
            val decay = spectrumDecay(now - lastDrawMs)
            lastDrawMs = now
            for (i in bars.indices) {
                val x = i * step
                bars[i] = maxOf(fft[i], bars[i] * decay)
                if (bars[i] > 0) canvas.drawRoundRect(x + step * .1f, bottom * (1f - bars[i]),
                    x + step * .9f, bottom, step / 3, step / 3, paint)
            }
        }
        if (isShown) postInvalidateDelayed(if (!playing) 400L else if (saving) 100L else 40L)
    }
}
