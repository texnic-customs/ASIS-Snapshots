package music.tune.android

import org.junit.Assert.*
import org.junit.Test

class Lyrics220Test {
    @Test fun standaloneLibraryLyricsRoundTripUsesSameTrackAndNoAlbum() {
        val id = "9700000012"
        val song = requireNotNull(PersonalSongs.sharedTrack(id) {
            SharedAudio.Entry("0", "", AudioPin(id,"a".repeat(64),100_000),123_000,
                title="Тест", artist="Исполнитель", artistId="752")
        })
        assertNull(song.album)
        val raw = "[00:02.500]Рассвет\n[00:04.625]Утро"
        val sent = SharedLyricDraft.payload(song, raw, true)
        assertEquals(id, sent.getString("track"))
        assertEquals("0", sent.getString("album"))
        assertEquals("track=$id&album=0&duration=123000", Community.lyricsQuery(song))
        val shared = Community.sharedText(sent.getString("text"), sent.getLong("duration"))
        assertEquals(listOf(2500L,4625L), shared.lines.map { it.position })
    }

    @Test fun invalidMarksIncludeTheOffendingLineAndRepeatedChorusIsKept() {
        val raw="[00:01.123][00:10.456]Припев\n[00:04,20]Куплет"
        validateLyricTimes(raw)
        assertEquals(listOf(1123L,4200L,10456L),parseLyrics(raw).map { it.position })
        val bad=runCatching { validateLyricTimes("[00:01.00]Строка\n[00:61.00]Не время") }.exceptionOrNull()
        assertTrue(bad?.message?.contains("Строка 2")==true)
        assertTrue(runCatching{validateLyricTimes("[00:02.500]A\n[00:01.100]B")}.isFailure)
    }

    @Test fun reportsKeepTheirOwnEditionAndCannotResetTheTimer() {
        val issue=PublicIssues.Issue(147,"[Текст] [T121A52] Demo","Момент: 01:23\nПроблема: Нет текста")
        assertEquals("121",issue.track)
        assertEquals("52",issue.album)
        assertEquals(83000L,issue.moment)
        assertEquals("Нет текста",issue.reason)
        val mark=IssueMark(1000,false)
        assertFalse(mark.pending(87399))
        assertTrue(mark.pending(87400))
        assertTrue(IssueMark(1000,true).pending(1000))
        assertNull(PublicIssues.Issue(3,"Общее обращение","").track)
    }

    @Test fun noEarlyJumpIntoSungPhraseOrWhenSeeking() {
        val lines=listOf(LyricsLine(7000,"Рассвет",listOf(LyricsWord(7000,0,7,9940))),LyricsLine(10000,"Утро"))
        assertEquals(0, lines.visualLine(9939,0))
        assertEquals(1, lines.visualLine(9940,0))
        assertEquals(0, lines.lineAt(9940))
        assertEquals(1, lines.lineAt(10000))
        val dense = listOf(LyricsLine(9200,"Слишком много слогов для паузы"),lines[1])
        assertEquals(0,dense.visualLine(9999,0))
    }

    @Test fun phraseAfterLongBreakWithOmittedFirstWord() {
        val clock=LocalWordClock(listOf("За рекой на рассвете", "Тихо светит яркая звезда", "Последняя строчка").map { LyricsLine(null,it) })
        val heard=listOf("рассвете" to 350L,"светит" to 15_320L,"яркая" to 15_640L,"звезда" to 15_960L)
        assertEquals(1 to 15_000L,clock.match(heard,0))
        assertNull(clock.match(heard.takeLast(2),0))
    }

    @Test fun paceChangeKeepsManualStartAndHonoursMinimumDistance() {
        val plan=RhythmLyrics.create(List(8){ LyricsLine(null,"Слово и слово") },26_000)!!
        assertTrue(plan.anchor(1,1000))
        assertFalse(plan.detected(2,1179))
        assertTrue(plan.detected(2,1180))
        assertTrue(plan.detected(3,3500))
        assertTrue(plan.detected(4,7200))
        val times=plan.timeline().map { it.position!! }
        assertEquals(1000L,times[1])
        assertEquals(7200L,times[4])
        assertTrue(times.zipWithNext().all { (a,b)->b>a })
    }

    @Test fun publicationOperationIsBoundToOwnerEditionTextAndVersion() {
        val op=LyricJournal.operation("user:123:456",1,"sample")
        assertTrue(op.matches(Regex("[0-9a-f]{64}")))
        assertEquals(op,LyricJournal.operation("user:123:456",1,"sample"))
        assertNotEquals(op,LyricJournal.operation("other:123:456",1,"sample"))
        assertNotEquals(op,LyricJournal.operation("user:123:456",2,"sample"))
        assertNotEquals(op,LyricJournal.operation("user:123:456",1,"another"))
        assertEquals(2L,LyricJournal.confirmed(Community.Edition(2,"sample"),"sample",1))
        assertNull(LyricJournal.confirmed(null,"sample",1))
        assertNull(LyricJournal.confirmed(Community.Edition(3,"other"),"sample",1))
    }
}
