package music.tune.android

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class WidgetShelfTest {
    private val album = Card(Kind.ALBUM, "123", "Длинное название".repeat(50))
    private val song = Track("777", "Трек", album = album, cover = "image")
    @Test fun recentAlbumOrPlaylist() {
        assertEquals(album.copy(cover = "image"), WidgetShelf.current(song, PlayContext()))
        val playlist = PlayContext("playlist", "1:3", "Мне нравится")
        assertEquals(Card(Kind.PLAYLIST, "3", "Мне нравится", owner = "1", cover = "image"),
            WidgetShelf.current(song, playlist))
        assertNull(WidgetShelf.current(song.copy(id = "831234567890123"), playlist))
        assertNull(WidgetShelf.current(song.copy(album = null), PlayContext()))
    }

    @Test fun latestThreeStayDistinct() {
        val old = listOf(album, album.copy(id = "456"), album.copy(id = "789"))
        assertEquals(listOf("456", "123", "789"), WidgetShelf.merge(old[1], old).map { it.id })
        assertEquals(listOf("1", "123", "456"), WidgetShelf.merge(album.copy(id = "1"), old).map { it.id })
        assertNotEquals(WidgetShelf.token("1", album), WidgetShelf.token("2", album))
    }

    @Test fun pinArtistsAndWavesOnly() {
        val artist = Card(Kind.ARTIST, "47", "Артист")
        val choices = WidgetShelf.waves(listOf(album, artist, artist, Card(Kind.WAVE, "1", "Назад к привычному")))
        assertTrue(choices.all { it.kind == Kind.WAVE })
        assertEquals(listOf("artist:47"), choices.first().stationSeeds())
        assertEquals(5, choices.size)
        assertTrue(WidgetShelf.waves(emptyList()).all { it.stationSeeds().first() == HOME_SEED })
    }

    @Test fun layoutsAndPreviewsSurviveFolding() {
        val variants = listOf(WidgetSize.COVER, WidgetSize.CONSOLE, WidgetSize.WAVE, WidgetSize.RECENT)
        val manifest = File("src/main/AndroidManifest.xml").readText()
        for (size in variants) {
            assertEquals(size, size.resized(180, 60))
            assertEquals(size, size.resized(780, 500))
            val name = size.name.lowercase() + "_asis_widget"
            assertTrue(manifest.contains("@xml/" + name))
            val xml = File("src/main/res/xml/" + name + ".xml").readText()
            assertTrue(xml.contains("android:previewLayout=\"@layout/" + name + "\""))
            assertTrue(xml.contains("android:updatePeriodMillis=\"0\""))
            val layout = File("src/main/res/layout/" + name + ".xml").readText()
            assertEquals(size.hasCover, layout.contains("@+id/widget_cover"))
            assertTrue(layout.contains("@+id/widget_background"))
        }
        assertEquals(WidgetSize.LARGE, WidgetSize.COMPACT.resized(780, 500))
    }
}
