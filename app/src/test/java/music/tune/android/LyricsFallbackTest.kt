package music.tune.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.URLDecoder
import java.util.concurrent.CancellationException

class LyricsFallbackTest {
    @Test fun naCircusPicksTimedEditionForFullLengthDuet() {
        val main = "FRIENDLY THUG 52 NGG"
        val track = Track("118841478", "na Circus", listOf(
            Card(Kind.ARTIST, "1", main), Card(Kind.ARTIST, "2", "Скриптонит")
        ), duration = 191548L)
        fun hit(seconds: Int) = result(seconds, "Тест $seconds")
            .put("trackName", track.title).put("artistName", main)
        val hits = JSONArray()
            .put(hit(100))
            .put(hit(192).put("syncedLyrics", "").put("plainLyrics", "Тест"))
            .put(hit(191))
        assertEquals(listOf(LyricsLine(1500, "Тест 191")), matchLrclib(track, hits))
    }

    private val timed = LyricsText(listOf(LyricsLine(700, "Строка")), source = LyricsSource.LRCLIB)
    private val plain = LyricsText(listOf(LyricsLine(null, "Слова")), listOf("Автор"), LyricsSource.YANDEX)

    @Test fun bundledNowUsesOnlyPublicSongMetadata() {
        val track = PersonalSongs.now
        assertTrue(AlternateVersions.isSyntheticTrackId(track.id))
        val query = requireNotNull(lyricsQuery(track))
        assertEquals("/api/search?track_name=СЕЙЧАС&artist_name=NEWLIGHTCHILD",
            URLDecoder.decode(query.lrclibPath, "UTF-8"))
        assertEquals("https://genius.com/search?q=NEWLIGHTCHILD СЕЙЧАС",
            URLDecoder.decode(requireNotNull(geniusSearchUrl(track)), "UTF-8"))
    }

    @Test fun privateTagsAndInvalidMetadataHaveNoExternalQuery() {
        val track = PersonalSongs.london
        listOf(
            track.copy(id = "820000000000057"),
            track.copy(uploaded = true),
            track.copy(mediaType = "podcast_episode"),
            track.copy(title = "content://private/test"),
            track.copy(title = PersonalSongs.NOW),
            track.copy(artists = emptyList()),
            track.copy(title = "\n")
        ).forEach {
            assertNull(lyricsQuery(it))
            assertNull(geniusSearchUrl(it))
        }
    }

    @Test fun encodeBothUrlsWithoutAlbumBatchOrDurations() {
        val track = PersonalSongs.london.copy(title = "Night & Day+1#?", batch = "internal")
        assertEquals("/api/search?track_name=Night+%26+Day%2B1%23%3F&artist_name=T-Fest",
            lyricsQuery(track)?.lrclibPath)
        assertEquals("https://genius.com/search?q=T-Fest+Night+%26+Day%2B1%23%3F", geniusSearchUrl(track))
    }

    @Test fun noExternalRequestsWhenYandexAlreadyHasSync() {
        val original = timed.copy(source = LyricsSource.YANDEX)
        val selected = selectLyrics(listOf({ original }, { throw AssertionError("Unexpected fallback") }), false)
        assertEquals(original, selected)
        assertEquals(timed, selectLyrics(listOf({ original }, { timed }), true))
    }

    @Test fun recoverFromMissingOrUnsyncedTextWithoutDroppingCredits() {
        assertEquals(timed, selectLyrics(listOf({ LyricsText() }, { timed }), false))
        assertEquals(timed, selectLyrics(listOf({ throw IOException() }, { timed }), false))
        assertEquals(plain, selectLyrics(listOf({ plain }, { throw IOException() }), false))
        val picked = selectLyrics(listOf({ plain }, { timed }), false)
        assertEquals(timed.copy(authors = plain.authors), picked)
        assertEquals(picked, LyricsText.fromCache(picked.toCache("LRCLIB"), "LRCLIB", false))
    }

    @Test fun cancellationAndExpiredAuthorizationDoNotStartFallback() {
        for (error in listOf(CancellationException(), MusicError("session", 401))) {
            try {
                selectLyrics(listOf({ throw error }, { throw AssertionError("Unexpected fallback") }), false)
                fail("Expected the original exception")
            } catch (caught: Exception) {
                assertSame(error, caught)
            }
        }
    }

    private fun result(seconds: Int, line: String) = JSONObject()
        .put("trackName", "Сейчас").put("artistName", "Newlightchild")
        .put("duration", seconds).put("syncedLyrics", "[00:01.50]$line")

    @Test fun preferClosestCorrectTimedRecordingToPlainTextAndOtherArtists() {
        val results = JSONArray()
            .put(result(99, "Нет").put("artistName", "Другой"))
            .put(result(99, "Нет").put("trackName", "Сейчас (live)"))
            .put(result(99, "Нет").put("instrumental", true))
            .put(result(99, "Нет").put("syncedLyrics", "").put("plainLyrics", "Слова"))
            .put(result(96, "Дальше"))
            .put(result(100, "Ближе"))
        assertEquals(listOf(LyricsLine(1500, "Ближе")), matchLrclib(PersonalSongs.now, results))
    }

    @Test fun rejectsMismatchesAndOversizedRowsBeforeShowingPlainText() {
        val results = JSONArray().put(result(150, "Другая версия")).put(result(99, "A".repeat(900)))
        assertTrue(matchLrclib(PersonalSongs.now, results).isEmpty())
        results.put(result(99, "Нет").put("syncedLyrics", "Неверная разметка").put("plainLyrics", "Слова"))
        assertEquals(listOf(LyricsLine(null, "Слова")), matchLrclib(PersonalSongs.now, results))
    }
}
