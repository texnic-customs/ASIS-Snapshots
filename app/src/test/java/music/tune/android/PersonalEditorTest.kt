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

    @Test fun leadSelectionKeepsLocalGuestLinksAndAnExplicitTagSeparator() {
        val tags = LocalAudioTags.parse(null, "Track", "Север feat. AC/DC\u0000Tyler, The Creator", null, null, 80000, null)
        val parsed = localArtists(tags.artist)
        assertEquals(listOf("Север", "AC/DC", "Tyler, The Creator"), parsed.map { it.title })
        draft.credit = parsed.joinToString("; ") { it.title }
        val index = LocalArtistIndex().apply { note(Card(Kind.ARTIST, "71", "AC/DC")) }
        val saved = index.assign(draft.prepared(), artist)
        assertEquals(listOf("54", "71"), saved.artists.take(2).map { it.id })
        assertTrue(PersonalSongs.privateArtist(saved.artists.last().id))
        val changed = saved.withLeadArtist(artist.copy(id = "72"))
        assertEquals(saved.artists.drop(1), changed.artists.drop(1))
        assertEquals(changed.artists.map { it.id }, Track.parse(changed.stored())?.artists?.map { it.id })
        assertEquals(changed.id, PersonalSongs.search(listOf(changed), "Creator").single().id)
    }

    @Test fun explicitGuestIdsAreRetainedEvenForArtistsWithSameName() {
        val artists = (1..8).map { artist.copy(id = it.toString()) }
        val track = LocalArtistIndex().assign(draft.prepared().copy(artists = artists))
        assertEquals(artists, PlayerCredits.from(track.artists).destinations)
        val guest = PersonalSongs.artistPage("8", listOf(track, track))
        assertEquals(artists.last(), guest?.card)
        assertEquals(listOf(track), guest?.tracks)
        assertNull(PersonalSongs.artistPage("9", listOf(track)))
        assertNull(PersonalSongs.artistPage("", listOf(track)))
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
