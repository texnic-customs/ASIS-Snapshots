package music.tune.android

import org.junit.Assert.*
import org.junit.Test

class FoldPanelGeometryTest {
    @Test fun shareAndQueueDoNotMoveTheCenterOfTheHeading() {
        for ((width, height) in listOf(320 to 700, 360 to 780, 412 to 915, 441 to 585, 616 to 820, 820 to 616, 858 to 460)) {
            for (hidden in listOf(false, true)) {
                val layout = PlayerGeometry(width, height, hidden)
                val pane = if (layout.sidePanel) width / 2 else width
                val inset = layout.inset - 8
                val right = 96 + if (layout.supportsSidePanel && hidden) 145 else 0
                val title = PlayerGeometry.centeredTitleWidth(pane - 2 * inset, 48, right)
                val left = (pane - title) / 2
                assertTrue(title >= 100)
                assertEquals(pane, left * 2 + title)
                assertTrue(left >= 48 + inset && left + title <= pane - inset - right)
                assertEquals(title, PlayerGeometry.centeredTitleWidth(pane - 2 * inset, right, 48))
            }
        }
        assertEquals(0, PlayerGeometry.centeredTitleWidth(180, 48, 96))
    }

    @Test fun hidingThePaneReflowsAnOpenFoldInBothOrientations() {
        for ((w, h) in listOf(616 to 820, 820 to 616, 648 to 864, 864 to 648, 692 to 692)) {
            val split = PlayerGeometry(w, h)
            val expanded = PlayerGeometry(w, h, panelHidden = true)
            assertTrue(split.supportsSidePanel)
            assertTrue(split.sidePanel)
            assertTrue(expanded.supportsSidePanel)
            assertFalse(expanded.sidePanel)
            assertNotEquals(split.layoutMode, expanded.layoutMode)
            assertEquals(w > h, expanded.sideBySide)
            assertEquals(split.layoutMode, expanded.copy(panelHidden = false).layoutMode)
        }
    }

    @Test fun narrowWindowsKeepThePhoneControlsIndependentOfPreference() {
        for ((w, h) in listOf(441 to 585, 585 to 440, 360 to 768, 720 to 360, 480 to 768)) {
            val regular = PlayerGeometry(w, h)
            assertFalse(regular.supportsSidePanel)
            assertEquals(regular.layoutMode, regular.copy(panelHidden = true).layoutMode)
        }
    }
}
