package music.tune.android

import org.junit.Assert.*
import org.junit.Test

class LiveLyricTimingTest {
    private fun guide(vararg rows: String) =
        requireNotNull(RhythmLyrics.create(rows.map { LyricsLine(null, it) }, 90_000))

    private val first = "Сегодня утром ярко светит солнце"
    private val second = "Завтра вечером откроется новый магазин"

    @Test fun provisionalPrefixDoesNotWeakenTheScoreForPermanentMarks() {
        LocalWordClock(listOf(first, second).map { LyricsLine(null, it) }).use { clock ->
            assertEquals(1, clock.preview("завтра вечером", 0))
            assertEquals(0, clock.preview("сегодня утром", -1))
            assertEquals(1, clock.preview("светит солнце завтра", 0))
            assertNull(clock.preview("завтра", 0))
            assertNull(clock.preview("завтра [unk] вечером", 0))
            assertNull(clock.preview("сегодня утром", 0))
            assertNull(clock.match(listOf("завтра" to 10L, "вечером" to 20L), 0))
        }
    }

    @Test fun repeatedAndDistantPrefixesAreNotEnoughForPreview() {
        val rows = listOf(first,second,"Было тихо", "Мимо школы", "Тёмный город засыпает",second)
        LocalWordClock(rows.map { LyricsLine(null, it) }).use { clock ->
            assertNull(clock.preview("завтра вечером", 0))
            assertNull(clock.preview("тёмный город", 0))
            assertEquals(4, clock.preview("темный город", 3))
        }
    }

    @Test fun promptHighlightDoesNotReplaceTheTimelineOrLeakAfterSeeking() {
        val plan = guide(first, second)
        assertTrue(plan.detected(0, 12_320))
        val original = plan.timeline(includeWords = false)
        plan.preview(1, 16_800)
        assertEquals(0, plan.liveLine(original, 0, 16_000, true))
        assertEquals(1, plan.liveLine(original, 0, 16_900, true))
        assertEquals(1, plan.liveLine(original, 0, 16_910, false))
        assertEquals(1, plan.detectedCount)
        assertEquals(original, plan.timeline(includeWords = false))
        assertFalse(plan.canUndo)
        assertEquals(0, plan.liveLine(original, 0, 12_500, true))
        assertTrue(plan.detected(1, 16_160))
        assertEquals(16_160L, plan.timeline()[1].position)
    }

    @Test fun silencePauseAndManualAnchorsCannotBeSkippedByAHint() {
        val plan = guide(first, second, first)
        plan.anchor(0, 2_000)
        plan.anchor(1, 6_000)
        val rows = plan.timeline()
        plan.preview(2, 4_000)
        assertEquals(0, plan.liveLine(rows, 0, 4_200, true))
        assertEquals(0, plan.liveLine(rows, 0, 5_980, true))
        plan.preview(2, 8_000)
        assertEquals(1, plan.liveLine(rows, 1, 8_020, false))
        assertEquals(2, plan.anchorCount)
        assertEquals(0, plan.detectedCount)
        assertTrue(plan.anchor(2, 11_000))
        assertEquals(1, plan.liveLine(plan.timeline(), 1, 8_200, true))
    }

    @Test fun recentLocalPaceBeatsAStretchedInstrumentalOutro() {
        val plan = guide(first, first, first, first, first)
        assertTrue(plan.detected(0, 10_000))
        assertTrue(plan.detected(1, 12_500))
        val timeline = plan.timeline(includeWords = false)
        assertEquals(15_000L, timeline[2].position)
        assertEquals(17_500L, timeline[3].position)
        assertEquals(2, plan.liveLine(timeline, 1, 14_900, true))
        assertTrue(plan.detected(2, 16_300))
        assertEquals(16_300L, plan.timeline()[2].position)
        assertTrue(plan.anchor(2, 16_600))
        assertEquals(16_600L, plan.timeline()[2].position)
    }

    @Test fun predictionsDoNotCrossABreakOrCompressTheEndOfATrack() {
        val plan = guide(first, first, "[Припев]", second)
        plan.detected(0, 10_000)
        plan.detected(1, 12_500)
        assertTrue(requireNotNull(plan.timeline()[3].position) > 25_000)
        val nearEnd = guide(first, first, first, first)
        nearEnd.detected(0, 87_000)
        nearEnd.detected(1, 89_000)
        val times = nearEnd.timeline(170, 15).map { requireNotNull(it.position) }
        assertTrue(times.zipWithNext().all { (a,b) -> a < b })
        assertTrue(times.last() < nearEnd.duration)
    }
}
