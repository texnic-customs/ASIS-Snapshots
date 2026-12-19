package music.tune.android

import org.junit.Assert.*
import org.junit.Test

class HomeGeometryTest {
    @Test fun pullIndicatorClearsCameraBeforeLayoutAndAfterUnfoldingWithoutDoubleInset() {
        for (density in 1..4) {
            val toolbar = HOME_HEADING_DP * density
            val gap = 4 * density
            val status = 24 * density
            val camera = 42 * density
            assertEquals(status + toolbar + gap, homeRefreshOrigin(status, 0, toolbar, gap))
            assertEquals(camera + toolbar + gap, homeRefreshOrigin(camera, status + toolbar, toolbar, gap))
            assertEquals(camera + toolbar + gap, homeRefreshOrigin(camera, camera + toolbar, toolbar, gap))
            val tallHeader = camera + toolbar + 10 * density
            assertEquals(tallHeader + gap, homeRefreshOrigin(camera, tallHeader, toolbar, gap))
            assertEquals(toolbar + gap, homeRefreshOrigin(0, toolbar, toolbar, gap))
        }
    }

    @Test fun compactFiltersOnlyUseTheMixRow() {
        val g = HomeGeometry(405, 640, true)
        val room = g.contentBottom - g.rowHeight - g.stage
        assertTrue(room >= 0)
        assertEquals(0, g.mixTileReduction(0))
        assertEquals(0, g.mixTileReduction(room))
        assertEquals(16, g.mixTileReduction(room + 16))
        for (window in listOf(HomeGeometry(405, 640, false), HomeGeometry(345, 895, true),
            HomeGeometry(658, 878, true), HomeGeometry(878, 658, true))) {
            assertEquals(0, window.mixTileReduction(39))
        }
    }

    @Test fun foldedHeaderClearsArtworkWithTallSystemBar() {
        for (width in listOf(338, 360, 384, 412, 432)) {
            for (inset in listOf(24, 32, 44)) {
                val g = HomeGeometry(width, width * 16 / 10, true, inset, 18)
                assertTrue(g.coverTop >= inset + HOME_HEADING_DP + 14)
                assertTrue(g.coverTop + g.side + g.gap + g.artistHeight + 2 + g.titleHeight <= g.stage)
                if (width >= 360) assertTrue(g.stage + g.rowHeight <= g.contentBottom)
            }
        }
    }

    @Test fun portraitKeepsAllMixesBelowCover() {
        for ((w, h) in listOf(360 to 586, 412 to 891, 658 to 878, 440 to 585)) {
            val view = HomeGeometry(w,h,true)
            assertFalse(view.split)
            assertEquals(0,view.rail)
            assertTrue(view.stage <= h-140)
        }
    }

    @Test fun sideMixesAreReservedForWideWindowsThatHaveRoom() {
        for ((w,h) in listOf(585 to 441,878 to 658,960 to 720,1350 to 900)) {
            val view = HomeGeometry(w,h,true)
            assertTrue(view.split)
            assertTrue(view.rail >= 200 && view.rail < w*.4)
            assertTrue(view.stage <= h-72)
            assertFalse(HomeGeometry(w,h,false).split)
        }
        assertFalse(HomeGeometry(660,310,true).split)
    }

    @Test fun foldKeepsSpacingAndFullMixesAboveControls() {
        for ((w,h) in listOf(441 to 585, 585 to 441, 658 to 878, 878 to 658, 720 to 960, 960 to 720)) {
            for (bottom in listOf(16, 24, 48, 62)) {
                val g = HomeGeometry(w,h,true,30,bottom)
                assertTrue(g.book)
                assertTrue(g.coverTop >= 30 + 48 + 16)
                assertTrue(g.coverTop + g.side + g.gap + g.artistHeight + 2 + g.titleHeight <= g.stage)
                assertTrue(g.stage + (if (g.split) 0 else g.rowHeight) <= g.contentBottom)
                if (g.split) {
                    assertEquals(g.stage, g.railHeight + g.railTop)
                    val available = g.railHeight - 42
                    val rows = homeRailRows(available, 1f)
                    assertTrue(available / rows >= 62)
                }
            }
        }
        assertFalse(isBookWindow(412, 891))
        assertFalse(isBookWindow(360, 586))
    }

    @Test fun railFitsTypicalFoldSizes() {
        assertEquals(2,homeRailRows(348, 2.1875f))
        assertEquals(5,homeRailRows(680, 1.75f))
    }
}
