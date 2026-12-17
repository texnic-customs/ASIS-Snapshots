package music.tune.android

import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.roundToInt

/**
 * A continuous master requires a single clock. Preserve every input frame while
 * transferring the outgoing ambience onto the beginning of the next recording.
 * Three early reflections diffuse the tail rather than repeating an entire kick.
 * Nothing is retained beyond this transition or written to disk.
 */
internal class DjSeam(private val rate: Int, private val channels: Int, endMs: Long) {
    private val lastUs = endMs * 1000L
    private val frames = rate * 160 / 1000
    private val taps = intArrayOf(rate * 53 / 1000, rate * 89 / 1000, rate * 131 / 1000)
    private val ring = FloatArray(frames * channels)
    private val low = FloatArray(channels)
    private val wet = FloatArray(frames) { i ->
        val t = (i + .5) / frames
        (.105 * sin(PI * t) * (1 - t)).toFloat()
    }
    private var captured = 0
    private var transferred = 0
    private var cursor = 0
    private var finished = false
    fun accepts(hz: Int, count: Int) = hz == rate && count == channels

    fun process(ptsUs: Long, input: ByteBuffer, output: ByteBuffer) {
        if (finished || ptsUs < 0 || (ptsUs < lastUs - 500_000L && captured == 0)) {
            output.put(input)
            return
        }
        // On normal Media3 gapless playback the presentation clock, corrected
        // for its stream offset, returns to zero at the next item.
        val next = ptsUs < 240_000L
        if (!next && transferred > 0) finished = true
        while (!finished && input.remaining() >= 2 * channels) {
            for (ch in 0 until channels) {
                val x = input.short
                val at = cursor * channels + ch
                if (next) {
                    var carry = 0f
                    for (delay in taps) {
                        val index = at - delay * channels
                        carry += ring[if (index < 0) index + ring.size else index]
                    }
                    val mix = wet[transferred]
                    output.putShort((x * (1f - mix) + carry * (mix / 3)).roundToInt()
                        .coerceIn(-32768,32767).toShort())
                    ring[at] = 0f
                } else {
                    // Keep the new attack intact and do not double sub-bass.
                    low[ch] += .02f * (x - low[ch])
                    ring[at] = (x - low[ch]) * .72f
                    output.putShort(x)
                }
            }
            if (++cursor == frames) cursor = 0
            if (next) finished = ++transferred == frames else captured++
        }
        output.put(input)
    }
}
