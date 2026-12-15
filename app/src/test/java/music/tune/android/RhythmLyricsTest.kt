package music.tune.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RhythmLyricsTest {
    private val source = privateLyrics("Привет, мир!\n[Припев]\nУлетели за облака\nДомой")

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
