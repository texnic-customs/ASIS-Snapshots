package music.tune.android

import org.junit.Assert.assertEquals
import org.junit.Test

class CoverSizeTest {
    private fun car(width: Int, inset: Int = 0, density: Float = 2f) =
        PlayerGeometry.coverSize(width, 2000, inset, density, car = true)

    private fun player(width: Int, inset: Int = 0, density: Float = 2f) =
        PlayerGeometry.coverSize(width, 2000, inset, density, car = false)

    @Test fun carCapsAt180dp() {
        assertEquals(360, car(1000))
        assertEquals(540, car(1000, density = 3f))
    }

    @Test fun playerCapsAt536dp() {
        assertEquals(1072, player(2000))
        assertEquals(1608, player(2000, density = 3f))
    }

    @Test fun roundsDpToNearestPixel() {
        assertEquals(234, car(1000, density = 1.3f))
        assertEquals(235, car(1000, density = 1.305f))
    }

    @Test fun widthMinusDoubleInsetCaps() {
        assertEquals(280, car(300, inset = 10))
        assertEquals(0, player(48, inset = 24))
    }

    @Test fun shortViewportKeepsTheTransportClear() {
        assertEquals(138, PlayerGeometry.coverSize(800, 150, 16, 1f, true))
        assertEquals(126, PlayerGeometry.coverSize(800, 150, 16, 1f, false))
        assertEquals(0, PlayerGeometry.coverSize(320, 8, 8, 1f, true))
    }

    @Test fun neverNegative() {
        assertEquals(0, car(20, inset = 15))
    }
}
