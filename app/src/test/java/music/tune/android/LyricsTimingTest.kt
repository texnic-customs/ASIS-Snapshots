package music.tune.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricsTimingTest {
    private val enhanced = privateLyrics("""
        [offset:+45]
        [00:01.005][01:01.005]<00:01.005>Мой <00:01,25>мир!<00:01.905>
        [00:05.001]Только строка
    """.trimIndent())

    @Test fun enhancedUsesRealOffsetsAndRepeatedTagsWithoutPrintingMarkup() {
        assertEquals(LyricsTiming.WORDS, enhanced.timing)
        val (first, ordinary, repeated) = enhanced.lines
        assertEquals("Мой мир!", first.text)
        assertEquals(1_050L, first.position)
        assertEquals(listOf(LyricsWord(1_050L, 0, 3, 1_295L), LyricsWord(1_295L, 4, 8, 1_950L)), first.words)
        assertEquals(LyricsLine(5_046L, "Только строка"), ordinary)
        assertEquals(61_050L, repeated.position)
        assertEquals(1, repeated.wordAt(61_295L))
        assertEquals(-1, repeated.wordAt(61_950L))
    }

    @Test fun actualClockHandlesBoundariesPauseSpeedSeekRepeatAndNextTrack() {
        val lines = enhanced.lines
        fun cursor(ms: Long): Pair<Int, Int> {
            val index = lines.lineAt(ms)
            return index to (lines.getOrNull(index)?.wordAt(ms) ?: -1)
        }
        assertEquals(-1 to -1, cursor(1_049))
        assertEquals(0 to 0, cursor(1_050))
        assertEquals(0 to 1, cursor(1_295))
        assertEquals(0 to 1, cursor(1_295))
        assertEquals(0 to -1, cursor(1_950))
        assertEquals(1 to -1, cursor(5_046))
        assertEquals(2 to 1, cursor(61_500))
        assertEquals(0 to 0, cursor(1_051))
        assertEquals(-1 to -1, cursor(0))
        assertEquals(-1, parseLyrics("[00:30.00]Следующий трек").lineAt(1_051))
        assertEquals(2 to 1, cursor(61_500))
    }

    @Test fun ordinaryLinesDoNotInventWordTimingsAndMalformedTagsKeepReadableText() {
        val plain = privateLyrics("[00:00]\nПросто слова")
        val timed = privateLyrics("[00:02]Раз два\n[00:04]Три")
        assertEquals(LyricsTiming.PLAIN, plain.timing)
        assertEquals(LyricsTiming.LINES, timed.timing)
        assertEquals(-1, timed.lines.first().wordAt(3_000))
        val broken = privateLyrics("[00:00]<00:03>Раз <00:02>два")
        assertEquals(LyricsTiming.LINES, broken.timing)
        assertEquals("Раз два", broken.lines.single().text)
        val unicode = privateLyrics("<00:01>🎶 <00:02>Привет")
        val line = unicode.lines.single()
        val second = line.words.last()
        assertEquals("Привет", line.text.substring(second.start, second.end))
    }

    @Test fun cacheKeepsWordsAndChecksEditionEvenOffline() {
        val raw = enhanced.toCache("LRCLIB", "original", 70_000)
        assertEquals(enhanced, LyricsText.fromCache(raw, "LRCLIB", false, "original", 70_030))
        assertNull(LyricsText.fromCache(raw, "other", false, "original", 70_000))
        assertEquals(enhanced.withoutTiming(), LyricsText.fromCache(raw, "other", true, "alternate", 70_000))
        assertEquals(enhanced.withoutTiming(), LyricsText.fromCache(raw, "other", true, "original", 79_000))
        val legacy = enhanced.toCache("local")
        assertEquals(enhanced.withoutTiming(), LyricsText.fromCache(legacy, null, true, "local-v2"))
        assertEquals(enhanced, LyricsText.fromCache(raw, "other", true, "original", 70_000))
    }

    @Test fun cachedPlainTextIsOnlyAFallbackAndDoesNotMaskSynchronizedSources() {
        val plain = enhanced.withoutTiming()
        val timed = privateLyrics("[00:04]Строка")
        assertEquals(timed, bestLyrics(plain, timed))
        assertEquals(enhanced, bestLyrics(plain, timed, enhanced))
        assertEquals(plain, bestLyrics(plain, null, LyricsText()))
        assertEquals(plain, bestLyrics(plain, privateLyrics("Другой текст")))
    }

    @Test fun sameTrackIdDoesNotAuthorizeTimingsOfDifferentEditions() {
        val original = LyricsRecording.original
        val alternate = LyricsRecording.alternate("https://example.test/a", "1", 72_000)
        val revised = LyricsRecording.alternate("https://example.test/a", "2", 72_000)
        val local = LyricsRecording(AudioEdition.LOCAL, "local")
        assertNotEquals(alternate.key, revised.key)
        assertFalse(alternate.key.contains("example.test"))
        assertEquals(0L, local.lookupDuration(0L, 70_000L))
        assertEquals(72_000L, alternate.lookupDuration(0L, 70_000L))
        assertEquals(73_000L, alternate.lookupDuration(73_000L, 70_000L))
        assertEquals(enhanced, original.fromYandex(enhanced, 70_000, 70_000))
        for (edition in listOf(alternate, local)) {
            assertEquals(LyricsTiming.PLAIN, edition.fromYandex(enhanced, 70_000, 70_000).timing)
        }
        assertEquals(LyricsTiming.PLAIN, original.fromYandex(enhanced, 76_000, 70_000).timing)
    }

    @Test fun lrclibRejectsWrongIntroLengthButCanStillSupplyPlainText() {
        val track = PersonalSongs.now
        val hit = JSONObject().put("trackName", track.title).put("artistName", track.artistText)
            .put("duration", 105).put("syncedLyrics", "[00:04]<00:04>Строка")
        val results = JSONArray().put(hit)
        assertEquals(listOf(LyricsLine(null, "Строка")), matchLrclib(track, results))
        hit.put("duration", 99)
        assertEquals(LyricsTiming.WORDS, LyricsText(matchLrclib(track, results)).timing)
        assertTrue(lyricsTimingsMatch(99_100, 100))
        assertFalse(lyricsTimingsMatch(0L, 100))
        assertFalse(lyricsTimingsMatch(99_100, 0))
    }
}
