package music.tune.android

import org.junit.Assert.assertEquals
import org.junit.Test

class LyricPlacementTest {

    private val surfaceHeight = 966
    private val viewportTop = 140
    private val viewportHeight = 810

    @Test
    fun foldSeekNearScreenCenterIsUsed() {
        assertEquals(335, lyricFocusY(viewportHeight, viewportTop, surfaceHeight, 475))
    }

    @Test
    fun narrowPhoneFallsBackToViewportCenter() {
        assertEquals(405, lyricFocusY(viewportHeight, viewportTop, surfaceHeight, null))
        assertEquals(405, lyricFocusY(viewportHeight, viewportTop, 0, 475))
        assertEquals(0, lyricFocusY(0, viewportTop, surfaceHeight, 475))
    }

    @Test
    fun farSeekFallsBackToSurfaceCenter() {
        assertEquals(343, lyricFocusY(viewportHeight, viewportTop, surfaceHeight, 200))
    }

    @Test
    fun focusIsClampedToViewportThirds() {
        assertEquals(133, lyricFocusY(400, 400, surfaceHeight, 483))
        assertEquals(267, lyricFocusY(400, 0, surfaceHeight, 483))
    }

    @Test
    fun scrollCentersWholePhrase() {
        // The two visible lines span y=510..580 on the reference display.
        val scroll = lyricScrollTarget(370, 440, viewportHeight, 2000, 335)
        assertEquals(70, scroll)
        assertEquals(475, viewportTop + (370 + 440) / 2 - scroll)
        assertEquals(65, lyricScrollTarget(100, 700, viewportHeight, 2000, 335))
    }

    @Test
    fun scrollIsClampedByContent() {
        assertEquals(0, lyricScrollTarget(0, 200, viewportHeight, 900, 335))
        assertEquals(90, lyricScrollTarget(740, 900, viewportHeight, 900, 335))
        assertEquals(0, lyricScrollTarget(400, 460, viewportHeight, 500, 335))
    }

    @Test
    fun firstAndLastRowsReachSeekLevelAfterReflow() {
        for ((height, focus) in listOf(810 to 335, 540 to 244, 356 to 178)) {
            for (row in listOf(44, 98, 133)) {
                val lastBottom = focus + 1600
                val content = lastBottom + (height - focus)
                val first = lyricScrollTarget(focus, focus + row, height, content, focus)
                val last = lyricScrollTarget(lastBottom - row, lastBottom, height, content, focus)
                assertEquals(focus, focus + row / 2 - first)
                assertEquals(focus, lastBottom - row + row / 2 - last)
            }
        }
    }
}
