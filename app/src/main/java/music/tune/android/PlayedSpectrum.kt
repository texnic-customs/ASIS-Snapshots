package music.tune.android

import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt

// ExoPlayer may begin at 10^12 µs, and advances its stream offset on a
// gapless transition. Both consumers must read the PCM timeline, not track ms.
internal fun spectrumClockMs(mediaMs: Long, audibleUs: Long?, streamOffsetUs: Long?): Long {
    if (audibleUs != null && audibleUs >= 0L) return audibleUs / 1000L
    return (mediaMs.coerceAtLeast(0L) + (streamOffsetUs ?: 0L) / 1000L).coerceAtLeast(0L)
}

internal data class SpectrumFormat(val rate: Int, val channels: Int)

/** Preserve peaks if only a few columns fit, interpolate between bands on wide screens. */
internal fun spectrumBar(levels: FloatArray, index: Int, columns: Int): Float {
    if (columns <= levels.size) {
        var peak = 0f
        for (i in index * levels.size / columns until (index + 1) * levels.size / columns) {
            peak = maxOf(peak, levels[i])
        }
        return peak
    }
    val p = index.toFloat() * levels.lastIndex / (columns - 1)
    val left = p.toInt()
    val right = minOf(levels.lastIndex, left + 1)
    return levels[left] + (levels[right] - levels[left]) * (p - left)
}

/** One audio-thread writer. Only a visible, playing phone scale requests data.
 * The deadline also stops work when a window becomes invisible without a final draw. */
internal object PlayedSpectrum {
    @Volatile private var capture: SpectrumCapture? = null
    @Volatile private var requestedNs = 0L
    // Both the seek bar and the inspector can be visible. Closing one must
    // not throw away buffered measurements still needed by the other.
    private class Reader(val token: Any, var lastNs: Long)
    private val readers = mutableListOf<Reader>() // UI thread only, no views

    fun request(token: Any, saving: Boolean): SpectrumCapture {
        val now = System.nanoTime()
        for (i in readers.lastIndex downTo 0) {
            if (now - readers[i].lastNs > 1_000_000_000L) readers.removeAt(i)
        }
        val owner = readers.firstOrNull { it.token === token }
        if (owner == null) readers.add(Reader(token,now)) else owner.lastNs = now
        requestedNs = now
        val current = capture ?: SpectrumCapture().also { capture = it }
        current.saving = saving
        return current
    }

    fun release(token: Any) {
        val i = readers.indexOfFirst { it.token === token }
        if (i < 0) return
        readers.removeAt(i)
        if (readers.isEmpty()) capture = null
    }

    fun flush() {
        capture?.reset()
    }

    fun sample(pcm: ByteBuffer, rate: Int, channels: Int, stamp: () -> Long) {
        val current = capture ?: return
        if (System.nanoTime() - requestedNs !in 0L..250_000_000L) return
        current.accept(pcm, rate, channels, stamp())
    }
}

/** Short Hann windows of the real PCM signal, one every 40 ms (100 ms on battery saver).
 * The decoder runs ahead of the loudspeaker. Retain the measured levels by media time
 * so a transient is drawn when it plays, not when Media3 queues the buffer. */
internal class SpectrumCapture {
    companion object {
        const val BANDS = 32
        private const val N = PcmFft.SIZE
    }

    private class Frame {
        @Volatile var at = -1L
        val levels = FloatArray(BANDS)
    }

    // Allow several seconds of decoder lead with Bluetooth or speed changes.
    private val frames = Array(128) { Frame() }
    private var next = 0
    private val re = FloatArray(N)
    private val im = FloatArray(N)
    private val edges = IntArray(BANDS + 1)
    private var rate = 0
    private var channels = 0
    private var used = 0
    private var skip = 0
    private var originUs = 0L
    private var inputFrames = 0L
    private var lastHintUs = -1L
    @Volatile var saving = false
    @Volatile var format: SpectrumFormat? = null
        private set

    fun reset() {
        format = null
        for (frame in frames) frame.at = -1L
        used = 0
        skip = 0
        inputFrames = 0
        lastHintUs = -1L
    }

    fun accept(pcm: ByteBuffer, sampleRate: Int, channelCount: Int, hintUs: Long) {
        if (sampleRate !in 8_000..384_000 || channelCount !in 1..32) return
        if (sampleRate != rate || channelCount != channels) {
            reset()
            rate = sampleRate
            channels = channelCount
            // Increasing widths, with no overlapping or empty bins even at high rates.
            val top = minOf(N / 2, (18_000f * N / rate).roundToInt())
            for (i in edges.indices) {
                val fraction = (64.0.pow(i.toDouble() / BANDS) - 1.0) / 63.0
                edges[i] = 1 + i + ((top - 1 - BANDS) * fraction).roundToInt()
            }
        }
        val expected = originUs + inputFrames * 1_000_000L / rate
        if (hintUs >= 0L && hintUs != lastHintUs) {
            if (lastHintUs == -1L || abs(hintUs - expected) > 40_000L) {
                reset()
                originUs = hintUs
            }
            lastHintUs = hintUs
        }
        if (lastHintUs < 0) return
        if (format == null) format = SpectrumFormat(sampleRate, channelCount)
        val stride = channels * 2
        val count = pcm.remaining() / stride
        var index = 0
        while (index < count) {
            if (skip > 0) {
                val n = minOf(count - index, skip)
                index += n
                skip -= n
                continue
            }
            val pos = pcm.position() + index * stride
            val rev = PcmFft.bitRev[used]
            val weight = PcmFft.hannWindow[used] / 32768f
            // Pack L and R into a single complex FFT. Opposite phases must not cancel.
            re[rev] = pcm.getShort(pos) * weight
            im[rev] = if (channels > 1) pcm.getShort(pos + 2) * weight else re[rev]
            index++
            if (++used == N) {
                val centerUs = originUs + (inputFrames + index - N / 2) * 1_000_000L / rate
                publish(centerUs / 1000)
                used = 0
                skip = (rate / (if (saving) 10 else 25) - N).coerceAtLeast(0)
            }
        }
        inputFrames += count
    }

    private fun publish(centerMs: Long) {
        PcmFft.transform(re, im)
        val dst = frames[next]
        dst.at = -1L
        for (band in 0 until BANDS) {
            var energy = 0f
            for (k in edges[band] until edges[band + 1]) {
                val mirror = N - k
                energy += re[k] * re[k] + im[k] * im[k] + re[mirror] * re[mirror] + im[mirror] * im[mirror]
            }
            // Decibels relative to full scale with Hann energy compensation. Silence = zero.
            val power = energy * (8f / (3f * N * N))
            dst.levels[band] = if (power <= 1e-6f) 0f else (1f + log10(power) / 6f).coerceIn(0f, 1f)
        }
        dst.at = centerMs
        next = (next + 1) % frames.size
    }

    /** Never block the audio thread or show future audio. Discard a concurrent overwrite. */
    fun read(positionMs: Long, into: FloatArray): Boolean {
        var selected: Frame? = null
        var latest = -1L
        for (frame in frames) {
            val at = frame.at
            if (at > latest && at <= positionMs) {
                selected = frame
                latest = at
            }
        }
        if (selected == null || positionMs - latest > 180L) return false
        selected.levels.copyInto(into)
        return selected.at == latest
    }
}
