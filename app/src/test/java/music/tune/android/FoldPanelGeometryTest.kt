package music.tune.android

import org.junit.Assert.*
import org.junit.Test

class FoldPanelGeometryTest {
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
