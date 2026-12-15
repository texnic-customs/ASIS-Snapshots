package music.tune.android

import androidx.media3.common.Player
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class AlbumContinuationTest {
    private val album = PlayContext("album", "42", "Альбом")
    private fun seed(
        mode: Int, manual: Boolean, source: PlayContext = album, next: Boolean = false,
        offline: Boolean = false, sleeping: Boolean = false, podcast: Boolean = false,
    ) = AlbumContinuation.seed(source, next, mode, manual, offline, sleeping, podcast)

    @Test fun onlyAnExplicitSkipCanBreakRepeatOneAtTheEnd() {
        assertNull(seed(Player.REPEAT_MODE_ONE, manual = false))
        assertEquals("album:42", seed(Player.REPEAT_MODE_ONE, manual = true))
        for (manual in listOf(false, true)) {
            assertNull(seed(Player.REPEAT_MODE_ALL, manual))
            assertEquals("album:42", seed(Player.REPEAT_MODE_OFF, manual))
            assertNull(seed(Player.REPEAT_MODE_OFF, manual, next = true))
            assertNull(seed(Player.REPEAT_MODE_ONE, manual, next = true))
        }
    }

    @Test fun noStationForPlaylistsRadioPodcastsOfflineOrSleep() {
        for (manual in listOf(false, true)) {
            for (source in listOf(PlayContext(), PlayContext("playlist", "1:42"), PlayContext("search", "42"),
                PlayContext("radio", "album:42"), album.copy(wave = "radio"), album.copy(item = null),
                album.copy(item = "1,artist:2"), album.copy(item = "0"))) {
                assertNull(seed(Player.REPEAT_MODE_OFF, manual, source))
            }
            assertNull(seed(Player.REPEAT_MODE_OFF, manual, offline = true))
            assertNull(seed(Player.REPEAT_MODE_OFF, manual, sleeping = true))
            assertNull(seed(Player.REPEAT_MODE_OFF, manual, podcast = true))
        }
    }

    @Test fun stationUsesAlbumNotLastTrackAndRetainsRadioSession() = runBlocking {
        val last = Track("9", "Последняя")
        val song = Track("10", "Новая", batch = "batch")
        val result = requireNotNull(AlbumContinuation.prepare("album:42", album.name, last.id, { true },
            start = {
                assertEquals("album:42", it)
                Wave("session", listOf(last, song, song))
            },
            more = { error("Unnecessary refill") }, allowed = { true }))
        assertEquals(listOf(song), result.tracks)
        assertEquals(PlayContext("radio", "album:42", "Волна по альбому «Альбом»", "session"), result.source)
    }

    @Test fun refillIsBoundedAndNeverCommitsAnEmptyQueue() = runBlocking {
        var retries = 0
        val result = runCatching {
            AlbumContinuation.prepare("album:42", album.name, "9", { true },
                start = { Wave("session", listOf(Track("9", "Повтор"), Track("4", "Книга", mediaType = "podcast_episode"))) },
                more = {
                    retries++
                    assertEquals("session", it.session)
                    listOf(Track("8", "Недоступно", unavailable = true))
                }, allowed = { !it.unavailable })
        }
        assertTrue(result.exceptionOrNull() is MusicError)
        assertEquals(1, retries)
    }

    @Test fun changingQueueDuringEitherRequestCancelsHandoff() = runBlocking {
        for (duringStart in listOf(true, false)) {
            var current = true
            val result = AlbumContinuation.prepare("album:42", album.name, "9", { current },
                start = {
                    current = !duringStart
                    Wave("session", emptyList())
                },
                more = {
                    assertFalse(duringStart)
                    current = false
                    listOf(Track("1", "Новая"))
                }, allowed = { true })
            assertNull(result)
        }
    }
}
