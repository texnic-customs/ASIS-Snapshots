package music.tune.android

import org.junit.Assert.*
import org.junit.Test

class PlayerSwipeTest {
    @Test fun onlyDeliberateVerticalDragsOnLyricsHideControls() {
        fun read(x: Int, y: Int, fingers: Int = 1, lines: Boolean = true) =
            PlayerSwipe.readingGesture(x.toFloat(), y.toFloat(), 8, fingers, lines)
        assertTrue(read(2, 20))
        assertTrue(read(1, -25))
        assertFalse(read(4, 8))
        assertFalse(read(45, 10))
        assertFalse(read(9, -10))
        assertFalse(read(2, 20, 2))
        assertFalse(read(2, 20, lines = false))
    }

    @Test fun lyricsAllowSwipesOnPhoneAndFoldButQueueAndSeekKeepTheirOwnGestures() {
        assertFalse(PlayerSwipe.childOnly(onSeek = false, inSidePanel = false, inLyrics = true))
        assertFalse(PlayerSwipe.childOnly(onSeek = false, inSidePanel = true, inLyrics = true))
        assertFalse(PlayerSwipe.childOnly(onSeek = false, inSidePanel = false, inLyrics = false))
        assertTrue(PlayerSwipe.childOnly(onSeek = false, inSidePanel = true, inLyrics = false))
        assertTrue(PlayerSwipe.childOnly(onSeek = true, inSidePanel = false, inLyrics = true))
    }

    @Test fun tapsAndCalibrationStayWithTheRowAndVerticalMotionStaysWithTheScroller() {
        fun axis(x: Int, y: Int, held: Boolean = false, dismiss: Boolean = false) =
            PlayerSwipe.axis(x.toFloat(), y.toFloat(), 8, held, dismiss)
        assertNull(axis(4, -5))
        assertNull(axis(8, 8, held = true))
        assertEquals(PlayerDrag.CHILD, axis(-100, 4, held = true))
        assertEquals(PlayerDrag.CHILD, axis(0, -30, dismiss = true))
        assertEquals(PlayerDrag.CHILD, axis(-9, 40))
        assertEquals(PlayerDrag.CHILD, axis(19, -18))
        assertEquals(PlayerDrag.VERTICAL, axis(3, 45, dismiss = true))
        assertEquals(PlayerDrag.HORIZONTAL, axis(-55, 9))
        assertEquals(PlayerDrag.HORIZONTAL, axis(55, -9, dismiss = true))
    }

    @Test fun bothDirectionsWorkAcrossDensitiesAndCancelledOrReversedFlicksDoNotSkip() {
        for (density in listOf(1f, 2.5f, 3f)) {
            fun direction(dx: Int, speed: Int = 0, complete: Boolean = true) =
                PlayerSwipe.direction(dx * density, speed * density, density, complete)
            assertEquals(1, direction(-90))
            assertEquals(-1, direction(90))
            assertEquals(1, direction(-30, -1400))
            assertEquals(-1, direction(30, 1400))
            assertEquals(0, direction(-120, -1500, complete = false))
            assertEquals(0, direction(-30, 1800))
            assertEquals(0, direction(12, 1800))
            assertEquals(0, direction(48))
        }
    }
}
