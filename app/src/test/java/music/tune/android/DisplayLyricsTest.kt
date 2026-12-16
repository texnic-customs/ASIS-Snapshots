package music.tune.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DisplayLyricsTest {
    @Test fun enhancedLrcLightsEntireLineAndKeepsSourceForEditing() {
        val raw = privateLyrics("""
            [00:01.00]<00:01.00>Открываю <00:01.33>окно <00:01.90>утром
            [00:04.30]<00:04.30>На <00:04.50>улице <00:05.00>светло
        """.trimIndent())
        val original = raw.toCache("abc")
        val display = raw.displayLyrics()
        assertEquals(LyricsTiming.WORDS, raw.timing)
        assertEquals(LyricsTiming.LINES, display.timing)
        assertTrue(display.lines.all { it.words.isEmpty() })
        assertEquals("Открываю окно утром", display.lines.first().text)
        assertEquals(-1, display.lines.lineAt(999))
        assertEquals(0, display.lines.lineAt(2000))
        assertEquals(1, display.lines.lineAt(4300))
        assertEquals(0, display.lines.lineAt(1500))
        assertEquals(original, raw.toCache("abc"))
    }

    @Test fun oldSingleWordCacheBecomesTwoPhrasesWithOriginalSeekPoints() {
        val old = JSONArray()
        val words = "Ветер гонит облака. Рядом плывут корабли.".split(" ")
        words.forEachIndexed { index, word ->
            old.put(JSONObject().put("text",word).put("position",1000L + index * 440L))
        }
        val raw = LyricsText.fromCache(old.toString(),null,true)!!
        val result = raw.displayLyrics()
        assertEquals(6, raw.lines.size)
        assertEquals(listOf(LyricsLine(1000L,"Ветер гонит облака."), LyricsLine(2320L,"Рядом плывут корабли.")), result.lines)
        assertEquals(0, result.lines.lineAt(2319))
        assertEquals(1, result.lines.lineAt(2320))
    }

    @Test fun everyRunHasBoundedRowsAndNoOrphan() {
        for (size in 2..64) {
            val words = (0 until size).map { "word" + it }
            val source = LyricsText(words.map { LyricsLine(null, it) }, listOf("Credits"), LyricsSource.LRCLIB)
            val shown = source.displayLyrics()
            assertEquals(LyricsTiming.PLAIN, shown.timing)
            assertEquals(source.authors, shown.authors)
            assertEquals(source.source, shown.source)
            assertTrue(shown.lines.all { it.text.length <= 56 && it.text.split(' ').size in 2..8 })
            assertEquals(words, shown.lines.flatMap { it.text.split(' ') })
            assertEquals(shown, shown.displayLyrics())
        }
    }

    @Test fun noJoiningAcrossPausesHeadersBlankRowsOrManualBoundaries() {
        val plain = "Я\nвижу\nнебо\n[Припев]\nНовый\nсвет\nгорит".split('\n').map { LyricsLine(null, it) }
        val raw = LyricsText(plain, source = LyricsSource.EMBEDDED)
        val grouped = raw.displayLyrics()
        assertEquals(listOf("Я вижу небо","[Припев]","Новый свет горит"),grouped.lines.map { it.text })
        val manual = raw.copy(source = LyricsSource.LOCAL)
        assertEquals(manual,manual.displayLyrics())
        val timed = LyricsText(listOf(LyricsLine(0L,"Тише"), LyricsLine(3000L,"Мы"),
            LyricsLine(3400L,"здесь"), LyricsLine(3500L,""), LyricsLine(3600L,"Стой")))
        assertEquals(listOf("Тише","Мы здесь","","Стой"), timed.displayLyrics().lines.map { it.text })
    }

    @Test fun cachedPlainGuideAndForegroundUseIdenticalRowsAndCalibration() {
        val text = LyricsText("Солнечный свет на окне. Наступает новый день.".split(' ').map {
            LyricsLine(null, it)
        }, source = LyricsSource.YANDEX)
        val cached = LyricsText.fromCache(text.toCache("s"),"s",false)!!
        val live = RhythmLyrics.create(text.displayLyrics().lines,20_000L)!!
        val background = RhythmLyrics.create(cached.displayLyrics().lines,20_000L)!!
        assertEquals(vocalKey("u","t","a", live), vocalKey("u","t","a", background))
        assertTrue(background.detected(0, 1000L))
        assertTrue(live.restoreVocals(background.confirmedVocals()))
        assertTrue(live.anchor(1,12000L))
        assertEquals(12000L, live.timeline()[1].position)
        assertFalse(live.restoreVocals(background.confirmedVocals()))
    }
}
