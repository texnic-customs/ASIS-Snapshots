package music.tune.android

import org.junit.Assert.*
import org.junit.Test

class PersonalBatchTest {
    private fun sample(name: String, title: String = "Сейчас", album: String = "Notes", id: String = "823000000000015") =
        Track(id, title, listOf(Card(Kind.ARTIST, "", name)), duration = 122000L,
            album = Card(Kind.ALBUM, "", album), originalAvailable = false, alternate = true)

    @Test fun metadataTakesPriorityAndPreservesForeignScripts() {
        val t = LocalAudioTags.parse("old name - old song.mp3", "  夜に駆ける\n", "YOASOBI", "THE BOOK", null, 119000, "2021-01")
        assertEquals("夜に駆ける", t.title)
        assertEquals("YOASOBI", t.artist)
        assertEquals("THE BOOK", t.album)
        assertEquals(2021, t.year)
    }

    @Test fun untaggedFilesUseTheirNameAndNeverIncludeDirectory() {
        val t = LocalAudioTags.parse("/tmp/private/50 Cent - Song.m4a", null, null, null, null, 70000, null)
        assertEquals("50 Cent", t.artist)
        assertEquals("Song", t.title)
        val album = LocalAudioTags.parse("01 - Intro.wav", null, null, "Title", "Artist", 1100, null)
        assertEquals("Intro", album.title)
        assertEquals("Artist", album.artist)
    }

    @Test fun ambiguityDoesNotBindToArbitraryYandexArtist() {
        val credits = LocalArtistIndex()
        credits.note(Card(Kind.ARTIST, "314", "P!nk"))
        assertEquals("314", credits.resolve("p!NK"))
        assertEquals("", credits.resolve("Pink"))
        credits.note(Card(Kind.ARTIST, "326", "P!NK"))
        credits.note(Card(Kind.ARTIST, "314", "P!nk"))
        val unknown = credits.assign(sample("P!nk"))
        assertTrue(PersonalSongs.privateArtist(unknown.artists.single().id))
        credits.include(PersonalSongs.london)
        assertEquals("4841426", credits.assign(sample("t-fest")).artists.single().id)
    }

    @Test fun albumAndArtistStayLocalAndSurviveMetadataRoundTrip() {
        val index = LocalArtistIndex()
        val song = index.assign(sample("Europe"))
        val same = index.assign(sample("EUROPE", title = "Tomorrow"))
        val other = index.assign(sample("Asia"))
        assertEquals(song.album?.id, same.album?.id)
        assertNotEquals(song.album?.id, other.album?.id)
        val stored = requireNotNull(Track.parse(song.stored()))
        assertEquals("Notes", stored.album?.title)
        assertTrue(PersonalSongs.imported(stored.id))
        assertTrue(AlternateVersions.isSyntheticTrackId(stored.id))
        assertTrue(AlternateVersions.isSyntheticAlbumId(stored.album?.id))
        assertTrue(AlternateVersions.isSyntheticArtistId(stored.artists.first().id))
        assertEquals(stored.id, PersonalSongs.search(listOf(stored), "Europe Notes").first().id)
    }

    @Test fun repeatedArtistAndTitleAreDuplicatesButHomonymsAreNot() {
        assertEquals(PersonalSongs.now.personalKey(), sample(" newlightchild  ", "сЕйЧаС").personalKey())
        assertNotEquals(PersonalSongs.now.personalKey(), sample("Other").personalKey())
        assertNotEquals(PersonalSongs.now.personalKey(), sample("NEWLIGHTCHILD", "Сейчас (live)").personalKey())
        assertEquals(sample("Beyoncé").personalKey(), sample("Beyonce\u0301").personalKey())
    }

    @Test fun limitsIncludeUnknownFileLengthAndDiskReserve() {
        val reserve = ImportLimits.reserve
        assertFalse(ImportLimits.canCopy(Long.MAX_VALUE, 0))
        assertFalse(ImportLimits.canCopy(Long.MAX_VALUE, ImportLimits.maxBytes + 1))
        assertTrue(ImportLimits.canCopy(reserve + ImportLimits.maxBytes, -1L))
        assertFalse(ImportLimits.canCopy(reserve + ImportLimits.maxBytes - 1, -1L))
        assertFalse(ImportLimits.canCopy(reserve, 1))
        assertTrue(ImportLimits.canCopy(reserve + 1, 1))
    }
}
