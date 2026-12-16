package music.tune.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RhythmLyricsTest {
    private val source = privateLyrics("Привет, мир!\n[Припев]\nУлетели за облака\nДомой")

    @Test fun manualCorrectionsOverrideOnlyConflictingDetectionsAndOwnUndoHistory() {
        val plan = requireNotNull(RhythmLyrics.create(source.lines, 60_000))
        val original = plan.timeline()
        assertTrue(plan.detected(0, 3_000))
        assertTrue(plan.detected(2, 15_000))
        assertTrue(plan.detected(3, 18_000))
        assertFalse(plan.canUndo)
        assertTrue(plan.anchor(2, 20_000))
        assertEquals(1, plan.detectedCount)
        assertEquals(1, plan.anchorCount)
        assertFalse(plan.detected(2, 21_000))
        val marked = plan.timeline(120, 470)
        assertEquals(3_000L, marked[0].position)
        assertEquals(20_000L, marked[2].position)
        assertTrue(requireNotNull(marked[3].position) > 20_000L)
        plan.undo()
        assertEquals(0, plan.detectedCount)
        assertFalse(plan.canUndo)
        assertEquals(original, plan.timeline())
    }

    @Test fun rejectsImplausibleDetectionsBetweenManualAndRecognizedLines() {
        val plan = requireNotNull(RhythmLyrics.create(source.lines, 60_000))
        assertTrue(plan.anchor(0, 3_000))
        assertTrue(plan.detected(3, 12_000))
        val before = plan.timeline()
        assertFalse(plan.detected(-1, 0))
        assertFalse(plan.detected(1, 8_000)) // Section heading
        assertFalse(plan.detected(3, 19_000)) // Duplicate
        assertFalse(plan.detected(2, -1))
        assertFalse(plan.detected(2, plan.duration))
        assertFalse(plan.detected(2, 3_359)) // Less than 180 ms per preceding row
        assertFalse(plan.detected(2, 11_821)) // Less than 180 ms until next row
        assertEquals(before, plan.timeline())
        assertEquals(1, plan.detectedCount)
        assertTrue(plan.detected(2, 11_820))
        assertEquals(11_820L, plan.timeline(90, 180)[2].position)
        plan.reset()
        assertEquals(0, plan.detectedCount)
        assertEquals(0, plan.anchorCount)
    }

    @Test fun exactMarksStretchPhrasesAndRemainLockedWhenBeatIsFound() {
        val plan = requireNotNull(RhythmLyrics.create(List(7) { LyricsLine(null, "Ждём ещё") }, 70_000))
        val initial = plan.timeline()
        assertTrue(plan.anchor(1, 7_000))
        assertTrue(plan.anchor(5, 47_000))
        val fitted = plan.timeline()
        assertEquals(27_000L, fitted[3].position)
        assertTrue(requireNotNull(fitted.first().position) in 0 until 7_000L)
        assertTrue(requireNotNull(fitted.last().position) in 47_001L until plan.duration)
        val locked = plan.timeline(120, 10_072)
        assertEquals(7_000L, locked[1].position)
        assertEquals(47_000L, locked[5].position)
        assertNotEquals(fitted, locked)
        assertTrue(plan.anchor(1, 6_000))
        assertEquals(2, plan.anchorCount)
        assertEquals(6_000L, plan.timeline()[1].position)
        plan.undo()
        assertEquals(fitted, plan.timeline())
        plan.undo()
        assertEquals(1, plan.anchorCount)
        plan.reset()
        assertEquals(0, plan.anchorCount)
        assertEquals(initial, plan.timeline())
    }

    @Test fun invalidMarksDoNotChangeHistoryOrMoveOtherLines() {
        val plan = requireNotNull(RhythmLyrics.create(source.lines, 60_000))
        assertTrue(plan.anchor(2, 20_000))
        val fitted = plan.timeline()
        assertTrue(!plan.anchor(-1, 10))
        assertTrue(!plan.anchor(1, 12_000)) // [Припев]
        assertTrue(!plan.anchor(0, 19_999))
        assertTrue(!plan.anchor(3, 20_000))
        assertTrue(!plan.anchor(3, plan.duration))
        assertEquals(fitted, plan.timeline())
        plan.undo()
        assertTrue(!plan.canUndo)
        assertEquals(0, plan.anchorCount)
    }

    @Test fun tightlySpacedMarksClampEveryWordWithinItsOwnRow() {
        val plan = requireNotNull(RhythmLyrics.create(List(10) { LyricsLine(null, "Да, да давай, за нами!") }, 12_000))
        assertTrue(plan.anchor(0, 0))
        assertTrue(plan.anchor(4, 4))
        assertTrue(plan.anchor(8, 11_998))
        for (bpm in listOf(0, 65, 110, 180)) {
            val rows = plan.timeline(bpm, 253)
            for ((i, row) in rows.withIndex()) {
                val next = rows.getOrNull(i+1)?.position ?: plan.duration
                assertTrue(requireNotNull(row.position) < next)
                assertTrue(row.words.all { it.position >= requireNotNull(row.position) &&
                    it.position < requireNotNull(it.until) && requireNotNull(it.until) <= next })
                assertTrue(row.words.zipWithNext().all { (a,b) -> requireNotNull(a.until) <= b.position })
            }
        }
    }

    @Test fun neverReplacesExactTimingsOrPretendsToKnowMissingLength() {
        assertNull(RhythmLyrics.create(parseLyrics("[00:05]Точная строка"), 70_000))
        assertNull(RhythmLyrics.create(parseLyrics("[00:05]<00:05>Слово"), 70_000))
        assertNull(RhythmLyrics.create(source.lines, 0))
        assertNull(RhythmLyrics.create(parseLyrics("[Интро]\n♪"), 80_000))
    }

    @Test fun beatPhaseChangesApproximationWithoutEditingCachedText() {
        val plan = requireNotNull(RhythmLyrics.create(source.lines, 100_000))
        val simple = plan.timeline()
        val locked = plan.timeline(120, 10_072)
        assertNotEquals(simple, locked)
        assertEquals(6_572L, locked.first().position)
        assertEquals(locked, plan.timeline(120, 13_072))
        assertEquals(simple, plan.timeline(0, 221))
        assertEquals(source.lines.map { it.text }, locked.map { it.text })
        assertEquals(LyricsTiming.PLAIN, source.timing)
        assertTrue(locked[1].words.isEmpty())
        assertEquals(-1, locked.lineAt(0))
        assertEquals(0, locked.lineAt(6_572))
        assertEquals(-1, locked.lineAt(6_572 - 500))
        assertEquals(0, locked.lineAt(6_572 + 500))
    }

    @Test fun punctuationLeavesGapsAndLongerWordsReceiveMoreTime() {
        val plan = requireNotNull(RhythmLyrics.create(parseLyrics("Мы, улетели!"), 20_000))
        val line = plan.timeline().single()
        val (first, last) = line.words
        assertTrue(requireNotNull(first.until) < last.position)
        assertEquals(-1, line.wordAt(requireNotNull(first.until)))
        assertTrue(requireNotNull(last.until) - last.position > requireNotNull(first.until) - first.position)
        assertEquals(-1, line.wordAt(plan.duration))
    }

    @Test fun timelineIsBoundedAndOrderedEvenOnUnusuallyShortRecordings() {
        val plain = List(750) { LyricsLine(null, "АБВ а 🕯 вчера.") }
        val plan = requireNotNull(RhythmLyrics.create(plain, 1_000))
        val result = plan.timeline(65, 12)
        assertEquals(plain.size, result.size)
        assertTrue(result.zipWithNext().all { (a,b) -> requireNotNull(a.position) < requireNotNull(b.position) })
        for (row in result) {
            assertTrue(requireNotNull(row.position) in 0 until plan.duration)
            assertTrue(row.words.all { it.position < requireNotNull(it.until) && requireNotNull(it.until) <= plan.duration })
        }
    }
}
