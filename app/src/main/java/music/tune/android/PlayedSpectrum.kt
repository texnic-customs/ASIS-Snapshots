package music.tune.android

import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicReference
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
internal enum class SpectrumSignal { CLOCK, BUFFER, NONE }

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
    private val capture = AtomicReference<SpectrumCapture?>()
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
        val current = capture.get() ?: SpectrumCapture().also { capture.set(it) }
        current.saving = saving
        return current
    }

    fun release(token: Any) {
        val i = readers.indexOfFirst { it.token === token }
        if (i < 0) return
        readers.removeAt(i)
        if (readers.isEmpty()) flush()
    }

    fun flush() {
        // A seek or a DJ handoff can race an FFT in progress. Do not clear
        // arrays the renderer is still writing or let it publish into the new deck.
        capture.getAndSet(null)?.retire()
    }

    fun sample(pcm: ByteBuffer, rate: Int, channels: Int, foreground: (() -> Boolean)? = null, stamp: () -> Long) {
        val current = capture.get() ?: return
        if (foreground?.invoke() == false) return
        if (System.nanoTime() - requestedNs !in 0L..250_000_000L) return
        current.accept(pcm, rate, channels, stamp())
    }

    // The final per-deck PCM stage calls this before Media3 consumes the buffer.
    // Do not read the public clock of the other deck during a DJ handoff.
    fun sampleDeck(pcm: ByteBuffer, rate: Int, channels: Int, bus: DjBus) {
        val current = capture.get() ?: return
        val now = System.nanoTime()
        if (!bus.foreground || now - requestedNs !in 0L..1_500_000_000L) return
        val clock = bus.clock
        current.accept(pcm, rate, channels, clock?.lastInputPresentationUs ?: -1L, now,
            clock?.trackInputUs ?: -1L)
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
        @Volatile var trackMs = -1L
        @Volatile var queuedNs = 0L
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
    private var offsetUs: Long? = null
    @Volatile private var newest: Frame? = null
    @Volatile private var observedLeadMs = -1L
    @Volatile private var retired = false
    @Volatile var saving = false
    @Volatile var format: SpectrumFormat? = null
        private set

    fun retire() {
        retired = true
        format = null
    }

    fun reset() {
        format = null
        for (frame in frames) frame.at = -1L
        used = 0
        skip = 0
        inputFrames = 0
        lastHintUs = -1L
        offsetUs = null
        newest = null
        observedLeadMs = -1L
    }

    fun accept(pcm: ByteBuffer, sampleRate: Int, channelCount: Int, hintUs: Long,
               nowNs: Long = System.nanoTime(), trackHintUs: Long = -1L) {
        if (retired) return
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
            // A FLAC packet of 4096 samples is 85-93 ms at 48/44.1 kHz.
            // Android can split or coalesce packets. Clearing all frames on
            // each shifted timestamp erases them before the 520-800 ms
            // AudioTrack buffer drains. Count samples within a continuous run.
            val drift = hintUs - expected
            if (lastHintUs == -1L || abs(drift) > 1_000_000L) {
                reset()
                originUs = hintUs
            } else if (abs(drift) > 120_000L) {
                originUs += drift.coerceIn(-4_000L, 4_000L)
            }
            lastHintUs = hintUs
        }
        if (hintUs >= 0 && trackHintUs >= 0) offsetUs = hintUs - trackHintUs
        // A missing decoder timestamp need not discard real PCM. Keep those
        // frames outside either playback timebase until a valid stamp arrives.
        if (lastHintUs < 0L) originUs = Long.MAX_VALUE / 4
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
                publish(centerUs / 1000, nowNs - (count - index + N / 2) * 1_000_000_000L / rate)
                used = 0
                skip = (rate / (if (saving) 10 else 25) - N).coerceAtLeast(0)
            }
        }
        inputFrames += count
    }

    private fun publish(centerMs: Long, queuedNs: Long) {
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
        dst.queuedNs = queuedNs
        dst.trackMs = offsetUs?.let { centerMs - it / 1000L } ?: -1L
        dst.at = centerMs
        newest = dst
        next = (next + 1) % frames.size
    }

    /** Never block the audio thread or show future audio. Discard a concurrent overwrite. */
    fun read(positionMs: Long, into: FloatArray): Boolean =
        frameAt(positionMs, into, relative = false) != null

    private fun frameAt(positionMs: Long, into: FloatArray, relative: Boolean): Frame? {
        if (retired) return null
        var selected: Frame? = null
        var latest = -1L
        var stamp = -1L
        for (frame in frames) {
            val raw = frame.at
            if (raw < 0L) continue
            val at = if (relative) frame.trackMs else raw
            if (at > latest && at <= positionMs) {
                selected = frame
                latest = at
                stamp = raw
            }
        }
        if (selected == null || positionMs - latest > 180L) return null
        selected.levels.copyInto(into)
        return selected.takeIf { it.at == stamp && !retired }
    }

    /** Prefer the audible clock, then track-relative PTS (some decoders
     * expose these directly). If both clocks stay unavailable, show actual
     * buffered PCM with a visible approximation label, never invented bars.
     * Account for the configured maximum PCM queue and reject stale captures. */
    fun readPlayback(rendererMs: Long, mediaMs: Long, into: FloatArray,
                     nowNs: Long = System.nanoTime()): SpectrumSignal {
        if (retired) return SpectrumSignal.NONE
        val tail = newest ?: return SpectrumSignal.NONE
        val end = tail.at
        if (end < 0L) return SpectrumSignal.NONE
        val elapsedMs = (nowNs - tail.queuedNs) / 1_000_000L
        // Prefer the sink clock and then the stream offset recorded with each
        // block. On a gapless boundary the global offset can already have moved.
        val exact = frameAt(rendererMs, into, relative = false)
            ?: frameAt(mediaMs, into, relative = true)
            ?: if (rendererMs != mediaMs) frameAt(mediaMs, into, relative = false) else null
        if (exact != null) {
            val lead = end - exact.at + elapsedMs
            if (lead in 0L..4000L && elapsedMs in 0L..400L) {
                observedLeadMs = if (observedLeadMs < 0L) lead else (observedLeadMs * 3 + lead) / 4
            }
            return SpectrumSignal.CLOCK
        }
        if (elapsedMs !in 0L..400L || tail.at != end) return SpectrumSignal.NONE
        // Wait for known future samples to reach the output. If clocks really
        // differ, reuse the observed decoder lead, never a fixed 800 ms offset.
        if (end - rendererMs in 1L..4000L || tail.trackMs - mediaMs in 1L..4000L ||
            end - mediaMs in 1L..4000L) return SpectrumSignal.NONE
        val target = end - (observedLeadMs - elapsedMs).coerceAtLeast(0L)
        return if (read(target, into)) SpectrumSignal.BUFFER else SpectrumSignal.NONE
    }
}
