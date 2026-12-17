package music.tune.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricPhrasesTest {
    @Test fun activeBlockCentersInsideTheVisibleLyricsPane() {
        // Closed Fold: 520 px available between the header and the controls.
        assertEquals(320, lyricScrollTarget(520, 640, 520, 1800))
        assertEquals(30, lyricScrollTarget(260, 320, 520, 1800))
        assertEquals(1240, lyricScrollTarget(1460, 1540, 520, 1800))
        assertEquals(0, lyricScrollTarget(0, 40, 800, 700))
        assertEquals(180, lyricScrollTarget(520, 640, 800, 1800))
    }

    @Test fun rendererTimestampsUseTheCurrentTrackIncludingAfterAGaplessTransition() {
        val unset = androidx.media3.common.C.TIME_UNSET
        assertEquals(unset, trackTimestampUs(unset, 1_000_000_000_000L))
        assertEquals(unset, trackTimestampUs(1_000_026_100_000L, unset))
        assertEquals(26_100_000L, trackTimestampUs(1_000_026_100_000L, 1_000_000_000_000L))
        assertEquals(500_000L, trackTimestampUs(1_000_090_500_000L, 1_000_090_000_000L))
        assertEquals(0L, trackTimestampUs(899_000L, 900_000L))
    }

    private fun guide(vararg rows: String) =
        requireNotNull(RhythmLyrics.create(rows.map { LyricsLine(null, it) }, 60_000))

    private fun RhythmLyrics.blocks() = phrases({ 1 }) { _, _ -> true }

    @Test fun shortLinesStayTogetherButLongLinesStandAlone() {
        val plan = guide("Смотри", "как свет", "ложится на воду",
            "Утренний трамвай идёт вдоль тихой набережной", "Ветер", "пахнет весной")
        assertEquals(listOf(0..2, 0..2, 0..2, 3..3, 4..5, 4..5), plan.blocks())
    }

    @Test fun breaksHeadingsAndPunctuationSeparatePhrases() {
        val plan = guide("", "Раз", "два!", "Три", "[Припев]", "Дождь", "♪", "Свет", "в окне")
        val gap = IntRange.EMPTY
        assertEquals(listOf(gap, 1..2, 1..2, 3..3, gap, 5..5, gap, 7..8, 7..8), plan.blocks())
    }

    @Test fun narrowAndShortPanesLimitTheSameSourceDifferently() {
        val plan = guide("За углом", "первый трамвай", "на мосту")
        assertEquals(0..2, plan.blocks()[1])
        val wrapped = plan.phrases({ if (it == 1) 2 else 1 }) { _, _ -> true }
        assertEquals(listOf(0..1, 0..1, 2..2), wrapped)
        val compact = plan.phrases({ 1 }) { first, last -> first == last }
        assertEquals(listOf(0..0, 1..1, 2..2), compact)
    }

    @Test fun recognitionAndLongPressKeepTheirOwnRowWithinOneHighlight() {
        val plan = guide("Наши", "окна", "на восток", "Светло")
        val blocks = plan.blocks()
        assertTrue(plan.detected(0, 4_000))
        assertTrue(plan.detected(1, 6_000))
        assertTrue(plan.anchor(1, 6_500))
        assertTrue(plan.anchor(2, 9_000))
        val lines = plan.timeline(120, 71, includeWords = false)
        assertEquals(plan.timeline(120, 71).map { it.position }, lines.map { it.position })
        assertEquals(plan.plain.map { it.text }, lines.map { it.text })
        assertTrue(lines.all { it.words.isEmpty() })
        assertEquals(-1, lines.lineAt(3_999))
        assertEquals(0, lines.lineAt(6_499))
        assertEquals(1, lines.lineAt(6_500))
        assertEquals(2, lines.lineAt(9_000))
        assertEquals(blocks[lines.lineAt(9_000)], blocks[lines.lineAt(4_000)])
        assertEquals(3..3, blocks[lines.lineAt(requireNotNull(lines.last().position))])
        plan.undo()
        assertEquals(6_500L, plan.timeline(includeWords = false)[1].position)
        plan.reset()
        assertEquals(blocks, plan.blocks())
    }
}
