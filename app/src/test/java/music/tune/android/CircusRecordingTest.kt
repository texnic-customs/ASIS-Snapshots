package music.tune.android

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class CircusRecordingTest {
    private val id = "118841478"
    private val bundled = File("circus.mp3")
    private val manual = File("manual.flac")
    private val oldDownload = File("previous-original.aac")

    @Test fun publicSongKeepsBothArtistLinksAndAlbum() {
        val song = requireNotNull(PersonalSongs.track(id))
        assertEquals("na Circus", song.title)
        assertEquals(listOf("12666124", "3246342"), song.artists.map { it.id })
        assertEquals("118841478:28026987", song.fullId)
        assertEquals(191_548L, song.duration)
        assertEquals("circus.mp3", PersonalSongs.asset(id))
        assertTrue(PersonalSongs.bundled(id))
        assertFalse(PersonalSongs.personalId(id))
        assertFalse(AlternateVersions.isSyntheticTrackId(id))
        assertEquals(true, song.originalAvailable)
        assertTrue(song.alternate)
        assertFalse(song.unavailable)
        val restored = requireNotNull(Track.parse(song.stored()))
        assertEquals(song.fullId, restored.fullId)
        assertEquals(song.artistText, restored.artistText)
    }

    @Test fun existingBundledChoicesKeepTheirSemantics() {
        fun pick(id: String, mode: String) =
            preferredLocalAudio(id, mode, { null }) { File(requireNotNull(PersonalSongs.asset(it))) }
        assertEquals(File("london.mp3"), pick(PersonalSongs.LONDON, "auto"))
        assertNull(pick(PersonalSongs.LONDON, "original"))
        assertEquals(File("now.mp3"), pick(PersonalSongs.NOW, "auto"))
        assertEquals(File("now.mp3"), pick(PersonalSongs.NOW, "original"))
        assertEquals(false, PersonalSongs.now.originalAvailable)
        assertEquals(true, PersonalSongs.london.originalAvailable)
    }

    @Test fun searchAndOfflineCachePreferTheBundledMetadataWithoutDuplicates() {
        val songs = PersonalSongs.tracks
        for (text in listOf(id, "NA CIRCUS", "Скриптонит Circus", "friendly thug na circus", "на циркус")) {
            assertEquals(text, id, SearchAliases.personal(songs, text).first().id)
        }
        val old = PersonalSongs.circus.copy(alternate = false)
        val result = SearchAliases.cached("na Circus", SearchResults(listOf(PersonalSongs.circus), emptyList()),
            null, listOf(old), offline = true)
        assertEquals(listOf(PersonalSongs.circus), result?.tracks)
        assertNull(PersonalSongs.asset("118841479"))
    }

    @Test fun autoAndLocalResolveBeforeTheOldDownloadAndDoNotExtractOverManualAudio() {
        for (preference in listOf("auto", "local")) {
            val own = preferredLocalAudio(id, preference, { manual }) { error("Manual recording must win") }
            assertEquals(manual, own)
            val chosen = preferredLocalAudio(id, preference, { null }) { File(requireNotNull(PersonalSongs.asset(it))) }
                ?: oldDownload
            assertEquals(bundled, chosen)
        }
    }

    @Test fun explicitNonLocalEditionsAndUnrelatedIdsDoNotOpenTheBundledFile() {
        for (preference in listOf("original", "alternate")) {
            assertNull(preferredLocalAudio(id, preference, { error("Should skip manual audio") }) {
                error("Should skip bundled audio")
            })
        }
        assertNull(preferredLocalAudio("118841479", "auto", { null }) { error("Unknown ID") })
        assertEquals(manual, preferredLocalAudio("823456789123456", "original", { manual }) { null })
    }
}
