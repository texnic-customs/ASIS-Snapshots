package music.tune.android

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SharedLyricsPlaybackTest {
    private val track = Track("253", "Песня", album = Card(Kind.ALBUM, "7", "Альбом"), duration = 123456L)

    @Test fun lookupUsesOnlyCatalogueMetadata() {
        assertEquals("track=253&album=7&duration=123456", Community.lyricsQuery(track))
        assertEquals("track=253&album=0&duration=123456", Community.lyricsQuery(track.copy(album = null)))
        assertNull(Community.lyricsQuery(track.copy(id = "2&uid=3")))
        assertNull(Community.lyricsQuery(track.copy(uploaded = true)))
        assertNull(Community.lyricsQuery(track.copy(artists = listOf(Card(Kind.ARTIST, "801000000", "Личный")))))
        assertNull(Community.lyricsQuery(track.copy(id = "810000000000022")))
        assertNull(Community.lyricsQuery(track.copy(duration = 0)))
        val file = LyricsRecording(AudioEdition.LOCAL, "private", durationMs = 140000)
        assertNull(communityCandidate(track, file))
        val bundled = requireNotNull(communityCandidate(PersonalSongs.now, file, 141000))
        assertEquals("track=9999211001&album=26642964&duration=99210", Community.lyricsQuery(bundled))
    }

    @Test fun approvedLyricsWinEvenWhenExternalCopyHasTimestamps() {
        val old = Community.sharedText("[00:01.00]Строка 1\n[00:02.30]Строка 2", track.duration)
        val current = Community.sharedText("Новая первая\nНовая вторая", track.duration)
        val other = old.copy(source = null)
        assertEquals(LyricsSource.COMMUNITY, old.source)
        assertEquals(2300L, old.lines.last().position)
        assertEquals(current, sharedOrFallback(current, old, other))
        assertEquals(old, sharedOrFallback(old, current, other))
        assertEquals(old, sharedOrFallback(null, old, other))
        assertEquals(other, sharedOrFallback(LyricsText(), old, old, other))
        assertTrue(sharedOrFallback(LyricsText(), old, old).lines.isEmpty())
    }

    @Test fun wrongRecordingKeepsWordsButRemovesOutOfBoundsTiming() {
        val text = Community.sharedText("[00:01.00]Первая\n[03:00.00]Последняя", track.duration)
        assertEquals(LyricsTiming.PLAIN, text.timing)
        assertEquals(listOf("Первая", "Последняя"), text.lines.map { it.text })
    }

    @Test fun watchTransfersOnlyRecognizedMarksOfExactPublicLyrics() {
        val rows = Community.sharedText("Первая фраза\nВторая фраза\nТретья фраза", track.duration).lines
        val personal = requireNotNull(RhythmLyrics.create(rows, track.duration))
        assertTrue(personal.detected(0, 1300))
        assertNull(WatchVocalMarks.create(personal, track.duration))
        val phone = requireNotNull(RhythmLyrics.create(rows, track.duration, shared = true))
        phone.preview(0, 1300)
        assertNull(WatchVocalMarks.create(phone, track.duration))
        assertTrue(phone.detected(1, 2000))
        assertNull(WatchVocalMarks.create(phone, track.duration + 2501L))
        val marks = requireNotNull(WatchVocalMarks.create(phone, track.duration))
        assertEquals("1 2000", marks.marks)
        val watch = requireNotNull(RhythmLyrics.create(rows, track.duration, shared = true))
        val changed = requireNotNull(RhythmLyrics.create(rows.reversed(), track.duration, shared = true))
        assertFalse(marks.restore(personal))
        assertFalse(marks.restore(changed))
        assertTrue(marks.restore(watch))
        assertEquals("1 2000", watch.confirmedVocals())
        assertFalse(marks.restore(watch))
        assertTrue(phone.anchor(0, 1200))
        assertNull(WatchVocalMarks.create(phone, track.duration))
    }

    @Test fun pairedWatchLinksOnlyPublicEditionOfCurrentSong() {
        val status = JSONObject().put("status","state").put("title","Song").put("artist","Artist")
            .put("playing",true).put("liked",false).put("position",1000L).put("duration",track.duration)
            .put("trackId",digest(track.id))
        assertNull(WatchWire.state(status).lyricTrack)
        WatchWire.withLyricEdition(status, track.copy(uploaded = true))
        assertFalse(status.has("lyricId"))
        val marks = WatchVocalMarks(digest("public"), "2 5000")
        WatchWire.withLyricEdition(status, track, marks)
        assertEquals(marks, WatchWire.state(status).vocalMarks)
        assertEquals(Community.lyricsQuery(track), WatchWire.state(status).lyricTrack?.let(Community::lyricsQuery))
        status.put("trackId",digest("254"))
        assertNull(WatchWire.state(status).lyricTrack)
        assertNull(WatchWire.state(status).vocalMarks)
        status.put("trackId",digest(PersonalSongs.NOW)).put("duration",PersonalSongs.now.duration)
        WatchWire.withLyricEdition(status, PersonalSongs.now)
        assertEquals(PersonalSongs.SHARED_NOW, WatchWire.state(status).lyricTrack?.id)
    }
}
