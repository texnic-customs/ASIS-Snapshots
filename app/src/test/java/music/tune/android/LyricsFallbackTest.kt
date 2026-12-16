package music.tune.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.URLDecoder
import java.util.concurrent.CancellationException

class LyricsFallbackTest {
    private val five = Track("9000000034","5 минут назад",listOf(
        Card(Kind.ARTIST,"4443004","PHARAOH"), Card(Kind.ARTIST,"2","Boulevard Depo")
    ),duration=222_000L,catalog=true)

    private fun fiveHit(name: String, seconds: Int = 222, title: String = "5 Минут Назад") =
        JSONObject().put("trackName",title).put("artistName",name).put("duration",seconds)
            .put("syncedLyrics","[00:04.25]Вариант $seconds")

    @Test fun compactHitDoesNotNeedTheWholeDuetSearchResponse() {
        val query = requireNotNull(lyricsQuery(five))
        val requests = mutableListOf<String>()
        val lines = lookupPreferredLrclib(five,query,true) {
            requests += it
            fiveHit("PHARAOH")
        }
        assertEquals(listOf(query.exactPath),requests)
        assertEquals("/api/get?track_name=5 минут назад&artist_name=PHARAOH",
            URLDecoder.decode(requests.single(),"UTF-8"))
        assertEquals(4250L,lines.single().position)
    }

    @Test fun missingOrWrongCompactHitFallsBackWithoutLosingPlainText() {
        val query = requireNotNull(lyricsQuery(five))
        val text = fiveHit("PHARAOH").put("syncedLyrics","").put("plainLyrics","Слова песни")
        for (hit in listOf(null, text, fiveHit("PHARAOH",139),fiveHit("Чужая запись"))) {
            val lines = lookupPreferredLrclib(five,query,true) {
                if (it == query.exactPath) hit else JSONArray().put(fiveHit("Boulevard Depo"))
            }
            assertEquals(4250L,lines.single().position)
        }
        assertEquals("Слова песни",lookupPreferredLrclib(five,query,false) {
            if (it == query.exactPath) text else null
        }.single().text)
        assertTrue(lookupPreferredLrclib(five.copy(uploaded=true),query,true) { error("private") }.isEmpty())
    }

    @Test fun fiveMinutesCreditsAndLengthBeatWrongEditionRegardlessOfOrder() {
        val results = JSONArray().put(fiveHit("PHARAOH",139))
            .put(fiveHit("Depo")).put(fiveHit("PHARAOH & Не тот"))
            .put(fiveHit("Boulevard Depo",222,"5 минут назад (Remix)"))
            .put(fiveHit("Boulevard Depo & PHARAOH",222,"Пять минут назад"))
        for (track in listOf(five,five.copy(title="Пять минут назад",artists=five.artists.reversed()))) {
            assertEquals(listOf(LyricsLine(4250,"Вариант 222")),matchLrclib(track,results))
            for (credit in listOf("PHARAOH", "Boulevard Depo", "PHARAOH, Boulevard Depo", "Pharaoh & Boulevard Depo")) {
                assertTrue(lyricsMatch(track,LyricsHit(null,"5 минут назад",credit,222)))
            }
            assertFalse(lyricsMatch(track,LyricsHit(null,"5 минут назад","PHARAOH",139)))
            assertFalse(lyricsMatch(track,LyricsHit(null,"5 минут назад","Depo",222)))
            assertFalse(lyricsMatch(track,LyricsHit(null,"5 минут назад","PHARAOH & Не тот",222)))
            assertFalse(lyricsMatch(track,LyricsHit(null,"5 минут назад (Live)","PHARAOH",222)))
        }
    }

    @Test fun searchesSecondPublicCreditAndSpellingOnlyAfterAMiss() {
        val track = five.copy(title="Пять минут назад",artists=five.artists.reversed())
        val calls = mutableListOf<String>()
        val lines = lookupLrclib(track,requireNotNull(lyricsQuery(track)),false) { path ->
            val decoded = URLDecoder.decode(path,"UTF-8")
            calls += decoded
            if (decoded.endsWith("5 минут назад&artist_name=PHARAOH")) JSONArray().put(fiveHit("PHARAOH"))
            else JSONArray()
        }
        assertEquals(4,calls.size)
        assertTrue(calls.first().endsWith("Пять минут назад&artist_name=Boulevard Depo"))
        assertEquals(listOf(LyricsLine(4250,"Вариант 222")),lines)
        calls.clear()
        lookupLrclib(track,requireNotNull(lyricsQuery(track)),true) { path ->
            calls += path
            JSONArray().put(fiveHit("Boulevard Depo"))
        }
        assertEquals(1,calls.size)
    }

    @Test fun noPrivateIdsOrFileNamesInFallbackQueries() {
        for (localTrack in listOf(five.copy(id="820000000000057"),five.copy(uploaded=true),
                five.copy(mediaType="podcast_episode"))) {
            assertTrue(lyricsQueries(localTrack).isEmpty())
            assertTrue(lookupLrclib(localTrack,requireNotNull(lyricsQuery(five)),true) {
                throw AssertionError("Private query")
            }.isEmpty())
        }
        for (unsafe in listOf(Card(Kind.ARTIST,"812345678","Private"),Card(Kind.ARTIST,"4","content://secret"),
                Card(Kind.ARTIST,"5","90000000001"))) {
            val track = five.copy(artists=listOf(five.artists.first(),unsafe),batch="private")
            val queries = lyricsQueries(track)
            assertTrue(queries.isNotEmpty())
            assertTrue(queries.all { it.artist == "PHARAOH" && "private" !in it.lrclibPath })
        }
    }

    @Test fun lrclibSearchAllowsLargeResponseButCountsInflatedUtf8Bytes() {
        val body = JSONArray().put(fiveHit("PHARAOH")).toString()
        val bytes = (body + " ".repeat(567661 - body.toByteArray().size)).toByteArray()
        val received = requireNotNull(readLyricsPayload(bytes.inputStream(),true))
        assertEquals(567661,received.toByteArray().size)
        assertEquals(listOf(LyricsLine(4250,"Вариант 222")),matchLrclib(five,JSONArray(received)))
        assertNull(readLyricsPayload(bytes.inputStream(),false))
        val compressed = java.io.ByteArrayOutputStream()
        java.util.zip.GZIPOutputStream(compressed).use { it.write("я".repeat(1024*1024+1).toByteArray()) }
        java.util.zip.GZIPInputStream(compressed.toByteArray().inputStream()).use {
            assertNull(readLyricsPayload(it,true))
        }
    }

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

    @Test fun brokenLrcAndSubscriptionPlaceholdersDoNotHideOfficialText() {
        val requests = mutableListOf<String>()
        val fallback = yandexLyricsFormats { format ->
            requests += format
            if (format == "LRC") throw IOException("offline mirror")
            plain
        }
        assertEquals(plain, fallback)
        assertEquals(listOf("LRC","TEXT"),requests)
        val placeholder = LyricsText(listOf(LyricsLine(0, "Текст доступен по подписке")))
        assertEquals(plain, yandexLyricsFormats { if (it == "LRC") placeholder else plain })
        assertEquals(emptyList<LyricsLine>(), placeholder.usableLyrics().lines)
        assertTrue(lyricsRefreshNeeded(placeholder,false,false,false))
    }

    @Test fun manualRetryRespectsLocalOnlyAndRetainsBestCachedTiming() {
        assertFalse(lyricsRefreshNeeded(timed,false,false,false))
        assertTrue(lyricsRefreshNeeded(timed,true,false,false))
        assertFalse(lyricsRefreshNeeded(plain,true,true,false))
        assertFalse(lyricsRefreshNeeded(plain,true,false,true))
        assertTrue(lyricsRefreshNeeded(plain,false,false,false))
        assertSame(timed,bestLyrics(plain,timed))
        assertSame(timed,bestLyrics(LyricsText(),timed))
    }

    @Test fun unauthorizedCancelledAndRateLimitedRequestsStopFormatFallback() {
        for (error in listOf(CancellationException(),MusicError("login",401),MusicError("busy",429))) {
            var requests = 0
            try {
                yandexLyricsFormats { requests++; throw error }
                fail("Expected the original error")
            } catch (e: Exception) {
                assertSame(error,e)
                assertEquals(1,requests)
            }
        }
    }

    @Test fun explicitRetrySearchesTheSameProviderWithPublicWordsOnly() {
        val track = PersonalSongs.now.copy(title = "СЕЙЧАС (feat. Друг)",batch="secret")
        val query = requireNotNull(lyricsQuery(track))
        val requests = mutableListOf<String>()
        val lines = lookupLrclib(track,query,true) { path ->
            requests += URLDecoder.decode(path,"UTF-8")
            if (path == query.lrclibPath) JSONArray() else JSONArray().put(result(99,"Найдено"))
        }
        assertEquals(2, requests.size)
        assertEquals("/api/search?q=NEWLIGHTCHILD СЕЙЧАС",requests.last())
        assertEquals(listOf(LyricsLine(1500,"Найдено")),lines)
        assertFalse(lyricsMatch(track,LyricsHit(null,"СЕЙЧАС (Live)","NEWLIGHTCHILD",99)))
        assertFalse(lyricsMatch(track,LyricsHit(null,"СЕЙЧАС","Чужой",99)))
    }

    @Test fun firstOpenAndCooldownDoNotTriggerExtraProviderRequests() {
        val track = PersonalSongs.now
        val query = requireNotNull(lyricsQuery(track))
        var calls = 0
        assertTrue(lookupLrclib(track,query,false) { calls++; JSONArray() }.isEmpty())
        assertEquals(1,calls)
        assertTrue(lookupLrclib(track,query,true) { calls++; null }.isEmpty())
        assertEquals(2,calls)
        assertTrue(lookupLrclib(track,query,true) { calls++; JSONArray().put(result(99,"Строка")) }.isNotEmpty())
        assertEquals(3,calls)
    }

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
