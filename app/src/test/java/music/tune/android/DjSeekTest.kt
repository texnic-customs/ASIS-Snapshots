package music.tune.android

import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Test

class DjSeekTest {
    private val plan = DjPlan(500.0, 60_000.0/119, 0.0, 750.0, .6f, .55f, true)
    private val deck = FadeWindow(88_000, 120_000, 750, 33_019, dj = true, mixPlan = plan)

    @Test fun lateSeekStillGetsBoundedTimeForColdAnalysis() {
        val raw = FadeWindow(80_000,120_000,0,40_000)
        assertEquals(15500L, djScanWaitMs(raw,10_000,1f))
        assertEquals(4000L, djScanWaitMs(raw,80_000,1f))
        assertTrue(djScanWaitMs(raw,100_000,1f) in 1..3000)
        assertTrue(djScanWaitMs(raw,115_000,1f) in 1..400)
        assertEquals(0L, djScanWaitMs(raw,115_000,2f))
        assertEquals(0L, djScanWaitMs(raw,120_001,1f))
    }

    @Test fun seekWithFortySecondsLeftKeepsAnUpcomingTransition() {
        assertSame(deck, deck.fitDjWindow(80_000,1f))
        val full = deck.copy(start=80_000, incomingEnd=41_087)
        val adjusted = requireNotNull(full.fitDjWindow(80_000,1f))
        assertEquals(84_000L,adjusted.start)
        assertSame(plan, adjusted.mixPlan)
    }

    @Test fun seekWithTwentySecondsLeftStartsOnABarAndKeepsTheIntro() {
        val r = requireNotNull(deck.fitDjWindow(100_000, 1f))
        assertEquals(104_000L,r.start)
        assertEquals(120_000L,r.end)
        assertSame(plan,r.mixPlan)
        assertEquals(deck.incomingStart, r.incomingStart)
        assertTrue(r.incomingEnd < deck.incomingEnd)
        assertTrue(abs(plan.phaseError(r.start,r.incomingStart)) < 1)
        assertTrue(abs(plan.phaseError(r.end,r.incomingEnd)) < 1)
    }

    @Test fun seekInsideLastFiveSecondsCannotLeaveAStaleThirtySecondFilter() {
        val r = requireNotNull(deck.fitDjWindow(115_000,1f))
        assertNull(r.mixPlan)
        assertEquals(3_500L,r.end-r.start)
        assertEquals(3_500L,r.incomingEnd-r.incomingStart)
        assertEquals(deck.incomingStart,r.incomingStart)
        assertTrue(r.incomingEnd < 5_000)
        assertSame(deck, deck.fitDjWindow(50_000,1f))
    }

    @Test fun ordinaryFadesAndManualLimitsAreRespected() {
        val normal = deck.copy(dj=false, mixPlan=null)
        assertSame(normal, normal.fitDjWindow(117_000,1f))
        for (limit in listOf(3000,5000,8000,15000)) {
            val manual = deck.copy(start = deck.end - limit, incomingEnd = deck.incomingStart + limit, mixPlan=null)
            val r = requireNotNull(manual.fitDjWindow(117_000,1f))
            assertTrue(r.start >= manual.start)
            assertTrue(r.incomingEnd <= manual.incomingEnd)
            assertTrue(r.end - r.start == r.incomingEnd - r.incomingStart)
        }
    }

    @Test fun noRoomOrMutedTailLeavesOriginalPlaying() {
        assertNull(deck.fitDjWindow(119_200,1f))
        assertNull(deck.fitDjWindow(117_500,2f))
        assertNull(deck.fitDjWindow(122_000,1f))
        assertNull(deck.copy(end=112_000).fitDjWindow(113_000,1f))
        assertNotNull(deck.fitDjWindow(115_000,2f))
    }

    @Test fun clockAtEndMustActuallyBeStalled() {
        assertFalse(djTailDrained(90,100))
        assertFalse(djTailDrained(500,1200))
        assertTrue(djTailDrained(91,310))
    }

    @Test fun repeatedScrubbingNeverRewindsOrExpandsAnEnvelope() {
        for (speed in listOf(.5f,1f,1.25f,2f)) {
            for (position in 79_000L..120_000L step 23L) {
                val r = deck.fitDjWindow(position,speed) ?: continue
                assertTrue(r.start > position)
                assertTrue(r.start >= deck.start && r.end == deck.end && r.start < r.end)
                assertTrue(r.incomingStart == deck.incomingStart && r.incomingEnd <= deck.incomingEnd)
                assertTrue(r.incomingEnd > r.incomingStart)
                assertTrue(abs((r.end-r.start) / (r.mixPlan?.speed ?: 1f) - (r.incomingEnd-r.incomingStart)) < 1f)
            }
        }
    }
}
