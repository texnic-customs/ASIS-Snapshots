package music.tune.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LyricsfileTest {
    private val track = Track("11", "Ночь", listOf(Card(Kind.ARTIST, "1", "Луна")), duration = 100_000L)
    private val good = """
        version: '1.0'
        metadata:
          title: Ночь
          artist: Луна
          duration_ms: 100000
          instrumental: false
        lines:
          - text: "🌕 Раз два!"
            start_ms: 1200
            end_ms: 2800
            words:
              - text: '🌕 '
                start_ms: 1200
                end_ms: 1400
              - text: "Раз "
                start_ms: 1400
              - text: 'два!'
                start_ms: 1900
          - text: 'Здесь'
            start_ms: 3100
        plain: |
          Другой вариант
    """.trimIndent()

    private fun record(duration: Int, yaml: String? = null) =
        JSONObject().put("trackName", track.title).put("artistName", "Луна").put("duration", duration)
            .put("hasWordSync", yaml != null).put("lyricsfile", yaml).put("syncedLyrics", "[00:01.20]Резерв")

    @Test fun absoluteMsAndExclusiveUtf16OffsetsSurviveCache() {
        val lines = lyricsfileWords(track, good)
        assertEquals(2, lines.size)
        val active = lines[0]
        assertEquals("🌕 Раз два!", active.text)
        assertEquals(listOf(
            LyricsWord(1200, 0, 2, 1400), LyricsWord(1400, 3, 6, 1900), LyricsWord(1900, 7, 11, 2800)
        ), active.words)
        assertEquals(-1, active.wordAt(1199))
        assertEquals(1, active.wordAt(1400))
        assertEquals(-1, active.wordAt(2800))
        assertEquals(LyricsLine(3100, "Здесь"), lines[1])
        val text = LyricsText(lines, source = LyricsSource.LRCLIB)
        assertEquals(text, LyricsText.fromCache(text.toCache("w"), "w", false))
    }

    @Test fun acceptsIndentlessBlockListsApostrophesAndEscapedUnicode() {
        val yaml = """
            version: "1.0"
            metadata:
              title: Ночь
              artist: Луна
            lines:
            - start_ms: 200
              text: 'Let''s go'
              words:
              - start_ms: 200
                text: "Let\u0027s"
              - start_ms: 400
                text: ' go'
        """.trimIndent()
        val row = lyricsfileWords(track, yaml).single()
        assertEquals("Let's go", row.text)
        assertEquals(LyricsWord(400, 6, 8, null), row.words.last())
    }

    @Test fun rejectsAmbiguousUnsafeOrUnboundedInput() {
        listOf(
            good.replace("'1.0'", "'2.0'"),
            good.replace("title: Ночь", "title: Лето"),
            good.replace("artist: Луна", "artist: Солнце"),
            good.replace("duration_ms: 100000", "duration_ms: 85000"),
            good.replace("duration_ms: 100000", "offset_ms: 123"),
            good.replace("instrumental: false", "instrumental: true"),
            good.replace("title: Ночь", "title: Ночь\n  title: Ночь"),
            good.replace("text: 'два!'", "text: 'другое'"),
            good.replace("text: 'два!'", "text: *anchor"),
            good.replace("text: 'два!'", "text: !tag hi"),
            good.replace("start_ms: 1900", "start_ms: 1200"),
            good.replace("end_ms: 1400", "end_ms: 100"),
            good.replace("start_ms: 1900", "start_ms: 190000"),
            good.replace("words:", "words: [{text: Раз}]"),
            good + "\n---\nversion: '1.0'",
            good + "\n" + "x".repeat(400_000)
        ).forEach { assertTrue(lyricsfileWords(track, it).isEmpty()) }
    }

    @Test fun preferWordTimingsOnlyForMatchingRecordingsAndKeepLrcFallback() {
        val original = record(100)
        val valid = JSONArray().put(original).put(record(101, good))
        assertEquals(3, matchLrclib(track, valid).first().words.size)
        val bad = JSONArray().put(original).put(record(104, good)).put(record(100, good.replace("'1.0'", "'9.1'")))
        assertEquals(listOf(LyricsLine(1200, "Резерв")), matchLrclib(track, bad))
    }

    @Test fun cooldownAcceptsSecondsOrHttpDatesAndBoundsInvalidInput() {
        val now = 1_000L
        assertEquals(31_000L, lrclibRetryAt("30", now))
        assertEquals(120_000L, lrclibRetryAt("Thu, 01 Jan 1970 00:02:00 GMT", now))
        assertEquals(61_000L, lrclibRetryAt(null, now))
        assertEquals(61_000L, lrclibRetryAt("-12", now))
        assertEquals(now + 86_400_000L, lrclibRetryAt(Long.MAX_VALUE.toString(), now))
    }
}
