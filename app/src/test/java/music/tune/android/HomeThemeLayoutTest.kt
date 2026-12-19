package music.tune.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeThemeLayoutTest {
    @Test
    fun everyThemeKeepsStandardGeometry() {
        val devices = listOf(338 to 845, 345 to 850, 360 to 800, 405 to 640, 450 to 711,
            585 to 441, 640 to 483, 658 to 878, 878 to 658, 960 to 720, 1280 to 720)
        for ((w, h) in devices) for (mixes in listOf(true, false)) {
            val base = HomeGeometry(w, h, mixes, 24, 24, AsisThemes.STANDARD)
            for (theme in AsisThemes.all) {
                val g = HomeGeometry(w, h, mixes, 24, 24, theme.id)
                val at = "${theme.id} ${w}x$h mixes=$mixes"
                assertEquals(at, theme.id != AsisThemes.STANDARD, g.illustrated)
                assertTrue(at, g.coverTop >= g.head)
                assertTrue(at, g.coverTop + g.side + g.gap + g.artistHeight + 2 + g.titleHeight <= g.stage)
                assertEquals(at, base.side, g.side)
                assertEquals(at, base.space, g.space)
                assertEquals(at, base.rail, g.rail)
                assertEquals(at, base.coverTop, g.coverTop)
                assertEquals(at, base.stage, g.stage)
                assertEquals(at, base.artistHeight, g.artistHeight)
                assertEquals(at, base.titleHeight, g.titleHeight)
                for (row in listOf(0, 39, 62)) {
                    assertEquals("$at row=$row", base.mixTileReduction(row), g.mixTileReduction(row))
                }
            }
        }
    }

    private data class Case(
        val w: Int, val h: Int, val mixes: Boolean,
        val top: Int, val bottom: Int, val side: Int, val coverTop: Int,
    )

    @Test
    fun coverSizeAndTopMatchRelease230() {
        listOf(
            Case(405, 640, true, 24, 24, 163, 90),
            Case(405, 640, false, 24, 24, 163, 90),
            Case(345, 850, true, 24, 24, 228, 136),
            Case(345, 850, false, 24, 24, 228, 136),
            Case(640, 483, true, 24, 24, 165, 90),
            Case(640, 483, false, 24, 24, 125, 90),
            Case(1024, 768, true, 24, 24, 350, 132),
            Case(390, 844, true, 47, 34, 261, 129),
        ).forEach { c ->
            val g = HomeGeometry(c.w, c.h, c.mixes, c.top, c.bottom)
            val label = "${c.w}x${c.h} mixes=${c.mixes}"
            assertEquals("$label side", c.side, g.side)
            assertEquals("$label coverTop", c.coverTop, g.coverTop)
        }
    }
}
