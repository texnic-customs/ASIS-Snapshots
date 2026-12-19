package music.tune.android

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class Lyrics230Test {
    private val raw = "[00:00.500]Ветер в поле\n[00:02.500]Утро над рекой"

    @Test fun revisionNeedsExactBytesAndPositiveNumber() {
        val reply = JSONObject().put("text", raw).put("version", 4L).put("digest", digest(raw))
        val edition = requireNotNull(Community.verified(reply))
        assertEquals(4L, edition.version)
        assertEquals(raw, edition.raw)
        assertNull(Community.verified(reply.put("text", "Другой текст")))
        assertNull(Community.verified(reply.put("text", raw).put("version", 0)))
        assertNull(Community.verified(reply.put("version", "4")))
    }

    @Test fun lostResponseAndConcurrentEditRequireVerifiedPublicRead() {
        val next = Community.Edition(7L, raw)
        assertEquals(7L, LyricJournal.confirmed(next, raw, 6L))
        assertEquals(7L, LyricJournal.confirmed(next, raw, 6L, 7L))
        assertNull(LyricJournal.confirmed(null, raw, 6L, 7L))
        assertNull(LyricJournal.confirmed(next, raw, 6L, 8L))
        assertNull(LyricJournal.confirmed(next, raw, 8L))
        assertNull(LyricJournal.confirmed(next, "Другой текст", 6L))
    }

    @Test fun networkErrorRetainsCheckedRevisionButExplicitRemovalFallsBack() {
        val current = Community.sharedText(raw, 60_000L).copy(version = 7L)
        val fallback = current.copy(source = LyricsSource.YANDEX, version = 0L)
        val old = current.copy(version = 6L)
        val stored = current.toCache("abc", "recording-a", 60_000L)
        assertEquals(current, LyricsText.fromCache(stored, "abc", false, "recording-a", 60_000L))
        assertEquals(LyricsTiming.PLAIN, LyricsText.fromCache(stored, "abc", false, "recording-b", 60_000L)?.timing)
        assertEquals(LyricsTiming.PLAIN, LyricsText.fromCache(stored, "abc", false, "recording-a", 63_000L)?.timing)
        assertEquals(current, sharedOrFallback(null,current,fallback))
        assertEquals(current, sharedOrFallback(old,current,fallback))
        assertEquals(fallback, sharedOrFallback(LyricsText(),current,old,fallback))
    }

    @Test fun backgroundLookupBoundToAccountEditionAudioAndOfflineState() {
        val key = PlayingLyricsKey("1","24","40",97_000L,"original",97_000L,false,"abc",true)
        assertTrue(key.matches(key.copy(length=97_005L)))
        assertFalse(key.matches(key.copy(length=101_000L)))
        assertFalse(key.matches(key.copy(recording="another-file")))
        assertFalse(key.matches(key.copy(album="50")))
        assertFalse(key.matches(key.copy(uid="someone-else")))
        assertFalse(key.matches(key.copy(offline=true)))
        assertFalse(key.matches(key.copy(external=false)))
        assertFalse(key.matches(null))
    }

    @Test fun leadStaysInsideGapAndDoesNotAnticipateAnUnfinishedWord() {
        val lines = listOf(LyricsLine(0L,"Свет"),LyricsLine(2_000L,"Утро"))
        assertEquals(0,lines.visualLine(1_799L,0,2f))
        assertEquals(1,lines.visualLine(1_800L,0,2f))
        assertEquals(0,lines.visualLine(1_899L,0,.5f))
        assertEquals(1,lines.visualLine(1_900L,0,.5f))
        assertEquals(0,lines.visualLine(1_999L,0,Float.NaN))
        val unfinished = listOf(LyricsLine(0L,"Свет",listOf(LyricsWord(1_905L,0,4,null))), lines[1])
        assertEquals(0,unfinished.visualLine(1_975L,0))
        assertEquals(0,lines.lineAt(1_975L))
    }

    @Test fun omittedFirstWordNeedsUniqueConsecutiveTripleAndStableLocalPace() {
        val verses = listOf("Светит солнце на траву", "Тихо светит яркая звезда", "Снова светит в окна день")
        val clock = LocalWordClock(verses.map { LyricsLine(null,it) })
        val heard = listOf("светит" to 15_320L, "яркая" to 15_640L, "звезда" to 15_960L)
        assertEquals(1 to 15_000L,clock.match(heard,0))
        assertNull(clock.match(heard.take(1) + ("яркая" to 15_380L) + heard.takeLast(1),0))
        val ambiguous = LocalWordClock((verses + "Громко светит яркая звезда").map { LyricsLine(null,it) })
        assertNull(ambiguous.match(heard,0))
    }
}
