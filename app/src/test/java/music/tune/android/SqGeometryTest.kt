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

    @Test fun sameWidePlayerInBothModesWithoutChangingSidePreference() {
        for ((width, height) in listOf(320 to 728, 412 to 892, 512 to 320, 616 to 500,
            648 to 864, 692 to 692, 864 to 648, 824 to 380, 1280 to 720)) {
            for (hidden in listOf(false, true)) {
                val regular = PlayerGeometry(width, height, hidden)
                val scene = regular.forScene()
                assertEquals(PlayerGeometry(width, height, hidden, car = true), scene)
                assertSame(scene, scene.forScene())
                assertFalse(scene.sidePanel)
                assertFalse(scene.sideBySide)
                assertEquals(width, scene.controlsWidth)
                assertEquals(hidden, regular.panelHidden)
                assertFalse(regular.car)
            }
        }
    }

    @Test fun resizeAcrossRadioButtonThresholdsUpdatesLayout() {
        for ((w,h) in listOf(449 to 590, 525 to 410)) {
            assertNotEquals(PlayerGeometry(w,h).forScene().layoutMode, PlayerGeometry(w+1,h).forScene().layoutMode)
        }
        assertNotEquals(PlayerGeometry(824,461).forScene().layoutMode, PlayerGeometry(824,462).forScene().layoutMode)
    }

    @Test fun actualQuickSceneKeepsSliderAndTargetsClearOfActions() {
        for (density in listOf(1f,1.25f,1.5f,2f,2.625f,3.5f)) {
            fun dp(x: Int) = (x*density).roundToInt()
            for (width in listOf(240, 278, 312, 344, 396, 431, 432, 448, 460, 510, 585, 615, 670, 766, 832, 1036, 1250)) {
                for (height in listOf(108, 116, 120, 130, 152, 156, 160, 182, 211, 226, 259, 315, 390, 500, 600, 800)) {
                    if (width < 432 && height < 226) continue
                    val w = dp(width)
                    val h = dp(height)
                    val q = SqQuickLayout(w,h,density)
                    val items = listOf(q.car,q.leftStep,q.rightStep,q.caption,q.stereo,q.studio,q.close).filter { it.height > 0 }
                    for ((i,rect) in items.withIndex()) {
                        assertTrue(rect.toString(), rect.x >= 0 && rect.y >= 0 && rect.x+rect.width <= w && rect.y+rect.height <= h)
                        for (other in items.drop(i+1)) {
                            assertTrue("Overlap $rect and $other at $width x $height",
                                rect.x + rect.width <= other.x || other.x + other.width <= rect.x ||
                                rect.y + rect.height <= other.y || other.y + other.height <= rect.y)
                        }
                    }
                    for (box in listOf(q.leftStep,q.rightStep,q.close,q.stereo,q.studio)) {
                        assertTrue(box.toString(), box.height >= dp(48)-1 && box.width >= dp(48)-1)
                    }
                    val car = SqDashboard(q.car.width, q.car.height,density)
                    assertTrue(car.speakerHeight >= dp(48)-1)
                    assertTrue(car.speakerTop + car.speakerHeight <= car.height)
                    for (i in 0..4) {
                        assertTrue(car.targetTop(i) + car.touch <= car.speakerTop)
                        assertEquals(car.targetLeft(i) + car.touch/2f, car.speakerX(i * 500), 1.1f)
                        assertEquals(i * 500, car.positionAt(car.speakerX(i * 500)))
                    }
                    assertEquals(0,car.positionAt(-10f))
                    assertEquals(2000,car.positionAt(car.width + 10f))
                    assertTargets(q.car.width, q.car.height, density)
                }
            }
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
