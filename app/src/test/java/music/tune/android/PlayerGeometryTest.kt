package music.tune.android

import org.junit.Assert.*
import org.junit.Test

class PlayerGeometryTest {
    @Test fun liftOnlyForUnfoldedLandscapeWithPanelClosed() {
        assertTrue(PlayerGeometry(864, 648, true).liftArtwork)
        assertFalse(PlayerGeometry(864, 648, false).liftArtwork)
        assertFalse(PlayerGeometry(648, 864, true).liftArtwork)
        assertFalse(PlayerGeometry(824, 380, true).liftArtwork)
    }

    @Test fun foldedPortraitKeepsOneReachableColumn() {
        for (width in listOf(300, 320, 360, 384, 412, 480)) {
            val layout = PlayerGeometry(width, width * 16 / 10)
            assertFalse(layout.sidePanel)
            assertFalse(layout.sideBySide)
            assertEquals(width, layout.controlsWidth)
        }
    }

    @Test fun unfoldedScreenSupportsBothOrientations() {
        for ((width, height) in listOf(648 to 864, 864 to 648, 720 to 960, 960 to 720, 692 to 692)) {
            val layout = PlayerGeometry(width, height)
            assertTrue(layout.sidePanel)
            assertFalse(layout.sideBySide)
            assertEquals(width / 2, layout.controlsWidth)
        }
    }

    @Test fun shortLandscapeReservesTransportBesideCover() {
        for ((width, height) in listOf(512 to 320, 576 to 360, 672 to 420, 824 to 380)) {
            val layout = PlayerGeometry(width, height)
            assertFalse(layout.sidePanel)
            assertTrue(layout.sideBySide)
            assertTrue(width - layout.controlsWidth >= 180)
        }
    }

    @Test fun galaxyUltraPortraitAndLandscapeRespectWindowSize() {
        // Samsung QHD+ panels at several Android display zoom factors. S24/S25 share an aspect ratio.
        for (h in listOf(3088,3120)) for (dpi in listOf(480,520,560,600,640)) {
            val window = PlayerGeometry(1440 * 160 / dpi,h * 160 / dpi)
            assertTrue(window.tallPhone)
            assertFalse(window.sidePanel)
            assertTrue(window.playDiameter >= 68)
            assertTrue(PlayerGeometry(window.heightDp,window.widthDp).sideBySide)
        }
        assertFalse(PlayerGeometry(412,660).tallPhone)
    }

    @Test fun wideTransportHasRoomForAllButtons() {
        for (width in 286..1200 step 3) for (height in 300..1040 step 13) {
            val layout = PlayerGeometry(width, height)
            val usable = layout.controlsWidth - layout.inset * 2
            assertTrue(usable >= layout.playDiameter + 12 + 4 * 48)
            assertTrue(usable >= 6 * 42)
            assertFalse(layout.sidePanel && layout.sideBySide)
        }
    }
}
