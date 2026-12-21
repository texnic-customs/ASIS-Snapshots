package music.tune.android

import org.junit.Assert.*
import org.junit.Test

class MiniSwipeTest {
    @Test fun aDelayedForwardSwipeCannotAnimateTheWrongCoverOnBack() {
        assertEquals(-1, MiniSwipe.rotation("prev", "now", "next", "prev", 1, -1, -1))
        assertEquals(0, MiniSwipe.rotation("prev", "now", "next", "other", 1, -1, -1))
        assertEquals(1, MiniSwipe.rotation("prev", "now", "next", "next", -1, -1, -1))
    }

    @Test fun adjacentEdgesStayVisibleOnCompactAndUnfoldedScreens() {
        for (width in listOf(280, 360, 412, 768, 1024)) {
            val step = MiniSwipe.stride(width, 16, 8)
            val cardWidth = width - 32
            assertEquals(8f, 16 + cardWidth - step, .01f)
            assertEquals(8f, width - (16 + step), .01f)
            assertEquals(8f, step - cardWidth, .01f)
        }
    }

    @Test fun gestureMovesAllContentsAtFingerSpeedAndResistsQueueEnds() {
        assertEquals(-128f, MiniSwipe.offset(-128f, 320f, true), .001f)
        assertEquals(128f, MiniSwipe.offset(128f, 320f, true), .001f)
        assertEquals(-320f, MiniSwipe.offset(-450f, 320f, true), .001f)
        assertEquals(18f, MiniSwipe.offset(100f, 320f, false), .001f)
    }

    @Test fun tapsAndShortReversalsNeverSkip() {
        fun select(dx: Float, speed: Float) = MiniSwipe.direction(dx, speed, 352f, 8f, 1f)
        assertEquals(0, select(5f, 900f))
        assertEquals(0, select(30f, -1000f))
        assertEquals(0, select(-15f, 0f))
        assertEquals(1, select(-115f, 0f))
        assertEquals(-1, select(105f, 0f))
        assertEquals(1, select(-17f, -1300f))
    }

    @Test fun progressIsBoundedAndUnknownDurationsAreDark() {
        assertEquals(0f, MiniSwipe.fraction(-1L, 200L), 0f)
        assertEquals(0f, MiniSwipe.fraction(5L, Long.MIN_VALUE), 0f)
        assertEquals(.45f, MiniSwipe.fraction(900L, 2000L), .0001f)
        assertEquals(1f, MiniSwipe.fraction(Long.MAX_VALUE, 99L), 0f)
    }

    @Test fun repeatedTrackIdsUseTheQueuePositionInsteadOfReplayingSwipe() {
        assertEquals(0, MiniSwipe.rotation("1", "1", "1", "1", 1, 1, 1))
        assertEquals(1, MiniSwipe.rotation("1", "1", "1", "1", 1, 1, 2))
        assertEquals(-1, MiniSwipe.rotation("2", "1", "2", "2", -1, 1, 0))
        assertEquals(0, MiniSwipe.rotation("1", "2", "3", null, 1, 1, -1))
        assertEquals(0, MiniSwipe.rotation("1", "2", "3", "9", 1, 1, 0))
    }
}
