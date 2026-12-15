package music.tune.android

import org.junit.Assert.*
import org.junit.Test

class MediaHelpersTest {
    @Test fun pagingHandlesLegacyBrowserAndInvalidPages() {
        val tracks = listOf(1,2,3,4,5)
        assertEquals(tracks, tracks.mediaPage(0, Int.MAX_VALUE))
        assertEquals(listOf(3,4), tracks.mediaPage(1,2))
        assertEquals(listOf(5), tracks.mediaPage(2,2))
        assertTrue(tracks.mediaPage(Int.MAX_VALUE, Int.MAX_VALUE).isEmpty())
        assertTrue(tracks.mediaPage(-1, 1).isEmpty())
        assertTrue(tracks.mediaPage(0, -1).isEmpty())
    }

    @Test fun voiceWaveShortcutDoesNotStealSongTitles() {
        assertTrue(mediaWaveRequest("  МОЯ ВОЛНА "))
        assertTrue(mediaWaveRequest("Включи мою волну"))
        assertTrue(mediaWaveRequest(""))
        assertFalse(mediaWaveRequest("Трек моя волна"))
        assertFalse(mediaWaveRequest("Сейчас"))
    }

    @Test fun temporaryIdsArePrivateAndNeverPaths() {
        val id = "830000000000010"
        assertTrue(OpenAudio.temporary(id))
        assertTrue(PersonalSongs.personalId(id))
        assertTrue(AlternateVersions.isSyntheticTrackId(id))
        assertFalse(OpenAudio.temporary(PersonalSongs.NOW))
        assertFalse(OpenAudio.temporary("83../private"))
        assertFalse(OpenAudio.temporary("830000000000010/"))
        assertFalse(OpenAudio.temporary("830000000000010\n"))
    }
}
