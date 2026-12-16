package music.tune.android

import org.junit.Assert.*
import org.junit.Test

class CarDisplayTest {
    @Test fun wideControlsWithoutFoldQueue() {
        for ((w,h) in listOf(1024 to 600, 1280 to 720, 800 to 480, 600 to 360, 960 to 540)) {
            for (p in 90..150 step 5) {
                val dpi = CarDisplay.density(160, w, h, p)
                val g = PlayerGeometry(w * 160 / dpi, h * 160 / dpi, car = true)
                assertFalse(g.sidePanel || g.sideBySide || g.supportsSidePanel)
                assertEquals(g.widthDp, g.controlsWidth)
                assertTrue(g.heightDp >= minOf(387,h))
            }
        }
        assertTrue(PlayerGeometry(1024, 600).sidePanel)
        assertTrue(PlayerGeometry(800, 480).sideBySide)
    }

    @Test fun scaleBoundsAndReset() {
        assertEquals(144, CarDisplay.density(160,1024,600,-1))
        assertEquals(184, CarDisplay.density(160,1024,600,CarDisplay.DEFAULT))
        assertEquals(240, CarDisplay.density(160,1024,600,9999))
        assertEquals(240, CarDisplay.density(240,580,320,150))
    }
}
