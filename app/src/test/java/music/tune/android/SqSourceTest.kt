package music.tune.android

import kotlin.math.abs
import kotlin.math.max
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class SqSourceTest {
    private val rate = SqGenerator.RATE

    private fun SqSignal.generate(hz: Int = 1000, random: Random = Random(7)): FloatArray {
        val generator = SqGenerator(SqSignal.IMAGES, hz, random, imageSource = this)
        return FloatArray(generator.frames) { generator.next() }
    }

    private fun risingCrossings(data: FloatArray, from: Int, to: Int): Int {
        var count = 0
        for (i in from + 1 until to) if (data[i - 1] < 0f && data[i] >= 0f) count++
        return count
    }

    @Test fun toneFrequencyMatchesRequestedHzByZeroCrossings() {
        for (hz in listOf(250, 1000, 4000)) {
            val data = SqSignal.TONE.generate(hz)
            val start = rate / 4
            val crossings = risingCrossings(data, start, start + rate / 2)
            assertEquals(hz / 2.0, crossings.toDouble(), 1.0)
        }
    }

    @Test fun sweepFrequencyRisesInEveryStep() {
        val data = SqSignal.SWEEP.generate()
        repeat(5) {
            val start = it * 2 * rate
            val counts = (0..5).map { j ->
                risingCrossings(data, start+j*rate/4, start+(j+1)*rate/4)
            }
            assertTrue(counts.zipWithNext().all { (a,b) -> a < b })
            assertTrue(counts.first() < 15 && counts.last() > 1000)
        }
    }

    @Test fun pinkAndWhiteNoiseAreDistinct() {
        val white = SqSignal.WHITE.generate(random = Random(7))
        val pink = SqSignal.PINK.generate(random = Random(7))
        var whiteAbs = 0.0
        var pinkAbs = 0.0
        var whiteStep = 0.0
        var pinkStep = 0.0
        var peak = 0f
        var identical = true
        for (i in white.indices) {
            whiteAbs += abs(white[i])
            pinkAbs += abs(pink[i])
            peak = max(peak, max(abs(white[i]), abs(pink[i])))
            if (white[i] != pink[i]) identical = false
            if (i > 0) {
                whiteStep += abs(white[i] - white[i - 1])
                pinkStep += abs(pink[i] - pink[i - 1])
            }
        }
        assertFalse(identical)
        assertTrue(peak <= 0.05f)
        assertTrue(pinkAbs < whiteAbs * 0.9)
        assertTrue(pinkStep < whiteStep * 0.5)
    }

    @Test fun imagesRepeatIdenticalWaveformAtFivePositions() {
        val position = 2 * rate
        val sound = position - rate * 35 / 100
        for (type in SqSignal.entries) {
            val data = type.generate()
            assertEquals(10 * rate, data.size)
            val reference = data.copyOfRange(0,sound)
            assertTrue(reference.maxOf { abs(it) } in .005f.. .05f)
            for (p in 0..4) {
                val start = p * position
                assertArrayEquals(reference, data.copyOfRange(start,start+sound),0f)
                for (i in start + sound until start + position) assertEquals(0f,data[i],0f)
            }
        }
    }
}
