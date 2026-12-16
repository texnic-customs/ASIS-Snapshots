package music.tune.android

import org.junit.Assert.*
import org.junit.Test

class PersonalEditorTest {
    private val artist = Card(Kind.ARTIST, "54", "Север")
    private val draft = SongDraft("owner", artist).apply {
        name = "  Вечер  "
        sample = Track("821231234567890", "demo", duration = 82000, album = Card(Kind.ALBUM, "77", "EP"))
    }

    @Test fun explicitChoiceSurvivesTwoArtistsWithTheSameName() {
        val index = LocalArtistIndex()
        index.note(artist)
        index.note(artist.copy(id = "67"))
        val track = index.assign(draft.prepared(), artist)
        assertEquals(artist, track.artists.single())
        assertEquals("Вечер", track.title)
        assertEquals(82000L, track.duration)
        assertEquals(artist.title, draft.prepared().album?.subtitle)
        assertFalse(draft.cloud)
    }

    @Test fun manuallyEditingTheNameClearsTheOldArtistLink() {
        draft.credit = "Другой"
        assertEquals("", draft.prepared().artists.single().id)
        assertEquals("Другой", draft.prepared().artistText)
    }

    @Test(expected = MusicError::class) fun noFileNoSave() {
        draft.sample = null
        draft.prepared()
    }

    @Test(expected = MusicError::class) fun noBlankTitle() {
        draft.name = "   "
        draft.prepared()
    }

    @Test fun onlyExplicitSearchCanUseTheName() {
        assertNull(lyricsQuery(draft.prepared()))
        assertNotNull(personalTextQuery("Север", "Вечер"))
        for (unsafe in listOf("content://private/1", "C:\\Music\\track", "file:///audio", "line\nbreak", "")) {
            assertNull(personalTextQuery("Север", unsafe))
            assertNull(personalTextQuery(unsafe, "Вечер"))
        }
    }

    @Test fun localFrequencyMovesUsefulItemsUpButNeverDeletion() {
        val first = TrackAction.entries.sortedByDescending { it.score(emptyList()) }.take(6)
        assertEquals(listOf(TrackAction.RADIO, TrackAction.ALBUM, TrackAction.DOWNLOAD,
            TrackAction.NEXT, TrackAction.LAST, TrackAction.REPORT), first)
        var history = emptyList<String>()
        repeat(75) { history = TrackAction.REPORT.remember(history).split(',') }
        assertEquals(40, history.size)
        assertTrue(TrackAction.REPORT.score(history) > TrackAction.RADIO.score(history))
        assertTrue(TrackAction.REMOVE.score(List(40) { "REMOVE" }) < TrackAction.DEVICES.score(history))
    }
}
