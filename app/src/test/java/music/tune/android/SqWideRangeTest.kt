package music.tune.android

import kotlin.math.PI
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.*
import org.junit.Test

class SqWideRangeTest {
    private val rate = 48000
    private val warm = 4096
    private val count = 4096
    private val lag = 512

    // 512 samples of FFT latency, no inter-channel delay.
    private fun measure(lc: Int, rc: Int, point: SqPoint, hz: Double): Double {
        val dsp = SqMixer(rate, SqMix(lcShift = lc, rcShift = rc))
        val frame = FloatArray(2)
        val sums = FloatArray(warm + count)
        val step = 2 * PI * hz / rate
        var sumL = 0.0
        var sumR = 0.0
        repeat(warm + count) { i ->
            val s = .2 * sin(step * i)
            frame[0] = (s * point.left).toFloat()
            frame[1] = (s * point.right).toFloat()
            sums[i] = frame[0] + frame[1]
            dsp.process(frame)
            if (i >= warm) {
                sumL += frame[0].toDouble() * frame[0]
                sumR += frame[1].toDouble() * frame[1]
                assertEquals(sums[i - lag], frame[0] + frame[1], 1e-6f)
            }
        }
        // Keep the original direction, so a centre crossing cannot look like success.
        val ratio = if (point == SqPoint.LC) sqrt(sumR / sumL) else sqrt(sumL / sumR)
        return ratio
    }

    @Test fun bothDirectionsReachTheirNeighbourWithoutMovingTheOtherImage() {
        for (hz in listOf(480.0, 937.5, 5500.0)) {
            for (p in listOf(SqPoint.LC, SqPoint.RC)) {
                val left = p == SqPoint.LC
                val original = min(p.left,p.right) / max(p.left,p.right)
                fun inward(n: Int) = if (left) measure(n, 0, p, hz) else measure(0, -n, p, hz)
                val ratios = listOf(-300, -200, -100, -99, 99, 100, 200, 300).map { inward(it) }
                assertTrue(ratios.toString(), ratios.zipWithNext().all { (a,b) -> a < b })
                assertTrue(ratios.first() < .02)
                assertEquals(1.0, ratios.last(), .01)
                assertEquals(original.toDouble(), measure(if (left) 0 else 300, if (left) -300 else 0, p, hz), .001)
            }
        }
    }
}
