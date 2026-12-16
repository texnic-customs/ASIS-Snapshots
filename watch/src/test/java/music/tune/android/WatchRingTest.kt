package music.tune.android

import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Test

class WatchRingTest {
    @Test fun twoStrandsAndTailMoveBetweenMediaSamples() {
        val ring = WatchRing()
        ring.update(10_000,20_000,true,0)
        fun samples() = listOf(ring.ribbon(60f,142f,false),ring.ribbon(64f,142f,true),ring.comet(130f,142f))
        val before = samples()
        for (frame in 0..8) assertTrue(ring.advance(frame * 32L,true))
        for ((a,b) in before.zip(samples())) assertTrue("Motion $a to $b", abs(a-b) > 1f)
        assertTrue(ring.sweep(256) > ring.sweep(0))
    }

    @Test fun pauseScrubAndHiddenFramesDoNotAnimateOrJumpOnResume() {
        val ring = WatchRing()
        ring.update(500,1000,true,0)
        ring.advance(0,true)
        ring.advance(33,true)
        val phase = ring.seconds
        assertFalse(ring.advance(66,false))
        assertTrue(ring.advance(300,true))
        assertEquals(phase,ring.seconds,0f)
        ring.update(750,1000,false,300)
        assertFalse(ring.advance(333,true))
        assertEquals(phase,ring.seconds,0f)
        assertEquals(213f,ring.sweep(999),0f)
        ring.update(100,1000,true,1_000)
        assertTrue(ring.advance(1_000,true))
        assertEquals(phase,ring.seconds,0f)
        assertFalse(ring.advance(3_000,true))
    }

    @Test fun missingDurationAndTrackEndHaveNoTimer() {
        val ring = WatchRing()
        ring.update(30,0,true,0)
        assertFalse(ring.advance(20,true))
        assertEquals(0f,ring.sweep(20),0f)
        ring.update(120,100,true,30)
        assertFalse(ring.advance(30,true))
        assertEquals(WatchRing.SWEEP,ring.sweep(30),0f)
        ring.update(Long.MAX_VALUE-1,Long.MAX_VALUE,true,40)
        assertEquals(WatchRing.SWEEP,ring.sweep(1000),0f)
    }

    @Test fun pathsJoinExactlyAndStrokesFitOnRoundDisplay() {
        val ring = WatchRing()
        ring.update(20,100_000,true,0)
        for (frame in 0..40) {
            ring.advance(frame * 32L,true)
            for (end in listOf(.5f,6f,19f,160f,284f)) {
                for (x in listOf(0f,end)) {
                    assertEquals(95f,ring.comet(x,end),0f)
                    assertEquals(95f,ring.ribbon(x,end,false),0f)
                    assertEquals(95f,ring.ribbon(x,end,true),0f)
                }
                for (i in 0..end.toInt()) {
                    val x = i.toFloat()
                    assertTrue(ring.comet(x,end) + 1.8f < 100f)
                    assertTrue(ring.ribbon(x,end,false) + .95f < 100f)
                    assertTrue(ring.ribbon(x,end,true) + .6f < 100f)
                    if (end - x > WatchRing.TAIL) assertEquals(95f,ring.comet(x,end),0f)
                }
            }
        }
    }
}
