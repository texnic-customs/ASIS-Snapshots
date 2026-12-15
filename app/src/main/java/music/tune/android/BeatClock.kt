package music.tune.android

import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Per-player state, single audio-thread writer. Only timing measurements leave the audio thread. */
internal object BeatClock {
    private class Session(val id: String) {
        @Volatile var tempo = 0
        @Volatile var beatNs = 0L
        var detector: PulseDetector? = null
    }
    @Volatile private var current: Session? = null

    fun setEnabled(trackId: String?) {
        if (current?.id != trackId) current = trackId?.let(::Session)
    }
    fun bpm(): Int = current?.tempo ?: 0
    fun lastBeatAgoMs(): Long? {
        val t = current?.beatNs ?: return null
        return if (t == 0L) null else ((System.nanoTime() - t) / 1_000_000L).takeIf { it in 0..1800 }
    }
    fun flush() {
        val session = current ?: return
        session.detector = null
        session.beatNs = 0L
        session.tempo = 0
    }

    fun sample(pcm: ByteBuffer, rate: Int, channels: Int) {
        val session = current ?: return
        if (rate < 8000 || channels <= 0) return
        val detector = session.detector?.takeIf { it.rate == rate }
            ?: PulseDetector(rate).also { session.detector = it }
        val before = detector.lastPeak
        detector.consume(pcm, channels)
        session.tempo = detector.tempo
        if (detector.lastPeak != before) session.beatNs = System.nanoTime()
    }
}

/** 10 ms onset envelope. Correlate up to eight seconds of energy, never store the audio. */
internal class PulseDetector(val rate: Int) {
    private val values = FloatArray(800)
    private var frame = 0
    private var energy = 0f
    private var smooth = 0f
    private var count = 0
    private var lastTempo = 0
    var tempo = 0
        private set
    var lastPeak = -100
        private set

    fun consume(pcm: ByteBuffer, channels: Int) {
        val stride = channels * 2
        var pos = pcm.position()
        val limit = pcm.limit() - stride
        while (pos <= limit) {
            // A sparse rectified envelope is sufficient, and leaves the playback buffer untouched.
            if ((frame / 100 and 3) == 0) energy += abs(pcm.getShort(pos).toInt())
            pos += stride
            frame += 100
            if (frame < rate) continue
            frame -= rate
            val level = energy / rate
            energy = 0f
            val attack = (level - smooth * 1.35f - 0.6f).coerceAtLeast(0f)
            if (attack > 0.9f && count - lastPeak >= 25) lastPeak = count
            smooth += (level - smooth) * (if (level > smooth) .38f else .09f)
            values[count++ % values.size] = attack
            if (count >= 350 && count % 50 == 0) estimate()
        }
    }

    private fun estimate() {
        val size = minOf(count, values.size)
        var bestLag = 0
        var best = .25
        for (lag in 33..92) {
            var xy = 0.0
            var xx = 0.0
            var yy = 0.0
            for (i in count - size + lag until count) {
                val x = values[i % values.size]
                val y = values[(i - lag) % values.size]
                xx += x * x
                yy += y * y
                xy += x * y
            }
            if (xx < 4 || yy < 4) continue
            val score = xy / sqrt(xx * yy)
            if (score > best + .005) { best = score; bestLag = lag }
        }
        val candidate = if (bestLag == 0) 0 else (6000f / bestLag).roundToInt().coerceIn(65,180)
        if (candidate == 0 && lastTempo == 0) tempo = 0
        if (candidate > 0 && abs(candidate - lastTempo) <= 4) tempo = candidate
        lastTempo = candidate
    }
}
