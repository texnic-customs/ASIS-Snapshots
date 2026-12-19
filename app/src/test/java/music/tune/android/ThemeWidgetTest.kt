package music.tune.android

import org.junit.Assert.*
import org.junit.Test

class ThemeWidgetTest {
    @Test fun galleryContainsOnlyBundledThemes() {
        val ids = AsisThemes.all.map { it.id }
        assertEquals(ids.size, ids.distinct().size)
        assertEquals("standard", AsisThemes.find("old_theme").id)
        assertEquals("standard", AsisThemes.find(null).id)
        val folder = java.io.File("src/main/assets/themes")
        val files = folder.listFiles()!!.filter { it.extension == "webp" }
        assertEquals(ids.drop(1).sorted(), files.map { it.nameWithoutExtension }.sorted())
        for (f in files) {
            val head = f.inputStream().use { it.readNBytes(12) }
            assertEquals("RIFF", String(head, 0, 4))
            assertEquals("WEBP", String(head, 8, 4))
        }
    }

    @Test fun widgetRespectsBothDimensions() {
        assertEquals(WidgetSize.COMPACT, WidgetSize.fit(180, 48))
        assertEquals(WidgetSize.COMPACT, WidgetSize.fit(580, 95))
        assertEquals(WidgetSize.COMPACT, WidgetSize.fit(219, 180))
        assertEquals(WidgetSize.CLASSIC, WidgetSize.fit(220, 96))
        assertEquals(WidgetSize.CLASSIC, WidgetSize.fit(239, 270))
        assertEquals(WidgetSize.CLASSIC, WidgetSize.fit(400, 163))
        assertEquals(WidgetSize.LARGE, WidgetSize.fit(240, 164))
    }

    @Test fun widgetPositionAccountsForPauseAndSeek() {
        val sample = WidgetState("u", Track("1", "test", duration = 8_000L), true, 4_000L, 1f, 900L)
        assertEquals(4_000L, sample.positionAt(700))
        assertEquals(5_000L, sample.positionAt(1900))
        assertEquals(6_000L, sample.copy(speed = 2f).positionAt(1900))
        assertEquals(4_000L, sample.copy(playing = false).positionAt(1900))
        assertEquals(8_000L, sample.positionAt(15_000))
    }
}
