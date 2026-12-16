package music.tune.android

import kotlin.math.roundToInt
import org.junit.Assert.*
import org.junit.Test

class SqGeometryTest {
    private fun assertTargets(width: Int, height: Int, density: Float) {
        val car = SqDashboard(width, height, density)
        val minimum = minOf((48 * density).roundToInt(), width / 5, height)
        assertTrue(car.touch >= minimum)
        var end = 0
        repeat(5) { index ->
            val x = car.targetLeft(index)
            val y = car.targetTop(index)
            assertTrue("overlap at $width x $height, $index", x >= end)
            assertTrue(x + car.touch <= width)
            assertTrue(y >= 0 && y + car.touch <= height)
            end = x + car.touch
        }
        assertEquals(width / 2f, car.targetLeft(2) + car.touch / 2f, .51f)
        assertTrue(car.targetTop(2) <= car.targetTop(0))
    }

    @Test fun fiveTargetsStayInsideTheArtworkAtPhoneAndRadioSizes() {
        for (density in listOf(1f, 1.25f, 1.5f, 2f, 2.625f, 3f)) {
            fun dp(value: Int) = (value * density).roundToInt()
            for (w in listOf(240, 250, 308, 360, 431, 432, 480, 600, 960, 1180)) {
                for (h in listOf(86, 102, 106, 132, 233, 400)) {
                    if (w < 432 && h < 106) continue
                    val layout = SqLayout(dp(w), dp(h), density, quick = true)
                    assertEquals(w >= 432, layout.side)
                    assertEquals(w >= 432 && h >= 102, layout.twoRows)
                    if (layout.side) {
                        assertEquals(dp(w), layout.stageWidth + layout.gap + layout.controlsWidth)
                    } else {
                        assertEquals(dp(h), layout.stageHeight + layout.gap + layout.controlsHeight)
                    }
                    assertTrue(layout.stageWidth >= dp(240))
                    assertTrue(layout.stageHeight >= dp(48))
                    assertTargets(layout.stageWidth, layout.stageHeight, density)
                }
            }
        }
    }

    @Test fun studioFillsLandscapeAndLeavesTheToolsScrollableInPortrait() {
        for ((w, h) in listOf(464 to 236, 580 to 246, 1004 to 526, 1260 to 646)) {
            val layout = SqLayout(w, h, 1f, quick = false)
            assertTrue(layout.side)
            assertEquals(h, layout.stageHeight)
            assertEquals(h, layout.controlsHeight)
            assertEquals(w, layout.stageWidth + layout.gap + layout.controlsWidth)
            assertTrue(layout.stageWidth >= 240)
            assertTargets(layout.stageWidth, layout.stageHeight - 82, 1f)
        }
        for ((w, h) in listOf(300 to 246, 340 to 610, 700 to 900)) {
            val layout = SqLayout(w, h, 1f, quick = false)
            assertFalse(layout.side)
            assertEquals(w, layout.stageWidth)
            assertEquals(h, layout.stageHeight + layout.gap + layout.controlsHeight)
            assertTrue(layout.controlsHeight >= 80)
            assertTrue(layout.stageHeight - 82 >= 48)
            assertTargets(layout.stageWidth, layout.stageHeight - 82, 1f)
        }
    }

    @Test fun clearingWhilePausedRestoresStereoWithoutNeedingAnAudioFrame() {
        val preview = SqPreview()
        try {
            for (point in SqPoint.entries) {
                preview.apply(SqMix(point, delay = 42, invertRight = true))
                assertTrue(SqScene.mix.active)
                preview.clear()
                assertFalse(preview.mix.active)
                assertEquals(SqMix(), SqScene.mix)
            }
        } finally { preview.clear() }
    }

    @Test fun delayedQuickViewCleanupPreservesTheNewStudioSelection() {
        val quick = SqPreview()
        val studio = SqPreview()
        try {
            quick.apply(SqMix(SqPoint.C))
            studio.apply(SqMix(SqPoint.C))
            quick.clear()
            assertSame(studio.mix, SqScene.mix)
            studio.clear()
            assertEquals(SqMix(), SqScene.mix)
        } finally {
            quick.clear()
            studio.clear()
        }
    }
}
