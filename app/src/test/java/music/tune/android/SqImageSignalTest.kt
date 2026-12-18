package music.tune.android

import kotlin.math.abs
import kotlin.math.max
import org.junit.Assert.*
import org.junit.Test

class SqImageSignalTest {
    @Test fun stereoSequenceUsesReferenceWeightsEqualPowerAndSilentIntervals() {
        val generator = SqGenerator(SqSignal.IMAGES, 20000)
        val frame = FloatArray(2)
        val n = 2 * SqGenerator.RATE
        val sound = n - SqGenerator.RATE * 35 / 100
        assertEquals(10 * SqGenerator.RATE,generator.frames)
        assertNull(SqGenerator.imagePoint(-1))
        var previousPower = 0.0
        for (point in SqPoint.entries) {
            val first = point.ordinal * n
            assertEquals(point,SqGenerator.imagePoint(first))
            assertEquals(point,SqGenerator.imagePoint(first + sound - 1))
            assertNull(SqGenerator.imagePoint(first + sound))
            assertNull(SqGenerator.imagePoint(first + n - 1))
            var power = 0.0
            var peak = 0f
            var mismatch = 0f
            var startPeak = 0f
            var endPeak = 0f
            var pausePeak = 0f
            repeat(n) { i ->
                generator.nextStereo(frame)
                val l = frame[0]
                val r = frame[1]
                val amplitude = max(abs(l),abs(r))
                power += l*l + r*r
                peak = max(peak,amplitude)
                mismatch = max(mismatch,abs(l * point.right - r * point.left))
                if (i < 480) startPeak = max(startPeak,amplitude)
                if (i in sound - 480 until sound) endPeak = max(endPeak,amplitude)
                if (i >= sound) pausePeak = max(pausePeak,amplitude)
            }
            assertTrue(peak in .01f..0.05f)
            assertTrue(startPeak < .001f && endPeak < .001f)
            assertEquals(0f,pausePeak,0f)
            assertEquals(0f,mismatch,.000001f)
            assertTrue(power > 0.0)
            if (previousPower != 0.0) assertEquals(previousPower,power,.0001)
            previousPower = power
        }
        assertNull(SqGenerator.imagePoint(generator.frames))
        generator.nextStereo(frame)
        assertArrayEquals(floatArrayOf(0f,0f),frame,0f)
    }

    @Test fun ordinaryToneRemainsDualMono() {
        val tone = SqGenerator(SqSignal.TONE,1000)
        val reference = SqGenerator(SqSignal.TONE,1000)
        val frame = FloatArray(2)
        repeat(4800) {
            tone.nextStereo(frame)
            assertEquals(reference.next(),frame[0],0f)
            assertEquals(frame[0],frame[1],0f)
        }
    }
}
