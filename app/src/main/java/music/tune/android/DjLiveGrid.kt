package music.tune.android

import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.sqrt

/** One audio-thread writer. Retain only 12 seconds of 25 ms energy readings.
 * The expensive grid fit runs on the skip worker, never in the render loop. */
internal class DjLiveGrid {
    private val levels = FloatArray(480)
    private var count = 0
    private var rate = 0
    private var originUs = 0L
    private var frames = 0L
    private var sum = 0.0
    private var samples = 0
    private var boundary = 0L
    private var endUs = 0L

    @Synchronized fun reset() {
        count = 0
        rate = 0
        frames = 0L
        sum = 0.0
        samples = 0
    }

    fun consume(pcm: ByteBuffer, rate: Int, channels: Int, startUs: Long) {
        if (rate < 8000 || channels !in 1..8 || startUs < 0) return
        val expected = originUs + frames * 1_000_000L / rate
        if (this.rate != rate || abs(expected - startUs) > 60_000L) {
            reset()
            this.rate = rate
            originUs = startUs
            boundary = rate / 40L
        }
        val stride = channels * 2
        var pos = pcm.position()
        val end = frames + pcm.remaining() / stride
        while (frames < end) {
            val until = minOf(boundary,end)
            val limit = pos + (until - frames).toInt() * stride
            var i = pos
            while (i < limit) {
                val a = pcm.getShort(i).toDouble()
                val b = if (channels > 1) pcm.getShort(i + 2).toDouble() else a
                sum += a*a + b*b
                samples++
                i += 8 * stride
            }
            pos = limit
            frames = until
            if (frames == boundary) {
                val rms = (sqrt(sum / (2 * samples)) / 32768).toFloat()
                synchronized(this) {
                    levels[count++ % levels.size] = rms
                    endUs = originUs + count * 25_000L
                }
                samples = 0
                sum = 0.0
                boundary = (count + 1L) * rate / 40
            }
        }
    }

    fun grid(positionMs: Long): DjGrid? {
        val origin: Double
        val values: FloatArray
        synchronized(this) {
            val size = minOf(count,levels.size)
            // Allow for PCM queued ahead of the actual playback head.
            if (size < 400 || endUs / 1000 - positionMs !in -250L..6500L) return null
            origin = endUs / 1000.0 - size * 25
            values = FloatArray(size) { levels[(count-size+it) % levels.size] }
        }
        return detectDjGrid(values,null,25.0,origin)?.takeIf { it.confidence >= .34 }
    }
}
