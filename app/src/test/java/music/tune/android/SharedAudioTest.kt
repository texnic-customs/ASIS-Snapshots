package music.tune.android
import org.junit.Test
import org.junit.Assert.*
import java.io.File

class SharedAudioTest {
    @Test fun sharedSongsAreSearchableWithNoPersonalFiles() {
        val assets = File("src/main/assets")
        val catalog = SharedAudio.parse(File(assets, "asis-library.json").readText(), File(assets, "library210.pub").readBytes())
        fun find(q: String, local: List<Track> = emptyList()) = PersonalSongs.sharedSearch(q, local, catalog.tracks::get)
        val now = find("сейчас").single()
        assertEquals(PersonalSongs.SHARED_NOW, now.id)
        assertTrue(AlternateVersions.isSyntheticTrackId(now.id))
        assertNull(now.publicLink())
        assertNull(now.cover)
        assertFalse(PersonalSongs.personalId(now.id))
        assertEquals(now, find("newlightchild").single())
        assertEquals(now, find("Нью Лайт Чайлд сейчас").single())
        assertEquals(PersonalSongs.LONDON, find("4 утра в Лондоне").single().id)
        assertEquals(PersonalSongs.CIRCUS, find("na Circus").single().id)
        assertTrue(find("сейчас", listOf(PersonalSongs.now)).isEmpty())
        assertTrue(PersonalSongs.sharedSearch("сейчас", emptyList()) { null }.isEmpty())
        assertTrue(PersonalSongs.sharedSearch("сейчас", emptyList()) { catalog.tracks[it]?.copy(album="5") }.isEmpty())
        assertTrue(find("Other Singer").isEmpty())
        assertTrue(find("").isEmpty())
        val results = SearchResults(listOf(PersonalSongs.london, now), emptyList(), null, false)
        assertEquals(now, SearchAliases.preferPersonal("сейчас", results).tracks.first())
    }

    @Test fun signedBundleAndTamper(){
        val assets=File("src/main/assets")
        val key=File(assets,"library210.pub").readBytes()
        val raw=File(assets,"asis-library.json").readText()
        val song=SharedAudio.parse(raw,key).tracks.getValue("143970958")
        assertEquals("38638490",song.album)
        assertTrue(song.url.endsWith(".mp3"))
        assertTrue(runCatching{SharedAudio.parse(raw.replace("143970958","143970959"),key)}.isFailure)
    }
}
