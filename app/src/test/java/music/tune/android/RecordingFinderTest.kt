package music.tune.android

import org.junit.Assert.*
import org.junit.Test

class RecordingFinderTest {
    private val artist = Card(Kind.ARTIST, "47", "Исполнитель")
    private val missing = Track("223", "Ещё", listOf(artist), duration = 180000, unavailable = true, explicit = true)
    private val other = missing.copy(id = "224", title = " еще ", duration = 179000, unavailable = false)

    @Test fun rejectsDifferentArtistsRemixesEpisodesAndUnplayableTracks() {
        val choices = listOf(missing.copy(unavailable = false), other.copy(id = "11", title = "Ещё (Remix)"),
            other.copy(id = "12", artists = listOf(artist.copy(id = "70", title = "Другой"))),
            other.copy(id = "13", mediaType = "podcast_episode"), other.copy(id = "14", unavailable = true),
            other.copy(id = "15", artists = emptyList()), other, other)
        assertEquals(listOf(other), RecordingFinder.matches(missing, choices) { !it.unavailable })
        assertNull(RecordingFinder.query(missing.copy(artists = emptyList())))
        assertTrue(RecordingFinder.matches(missing.copy(artists = emptyList()), choices) { true }.isEmpty())
    }

    @Test fun explicitAndClosestDurationFirstWithoutHidingOtherEditions() {
        val clean = other.copy(id = "7", explicit = false, duration = missing.duration)
        val unknown = other.copy(id = "8", duration = 0)
        val longer = other.copy(id = "9", duration = 200000, artists = listOf(artist.copy(id = "99", title = " ИСПОЛНИТЕЛЬ ")))
        assertEquals(listOf(other, longer, unknown, clean),
            RecordingFinder.matches(missing, listOf(clean, unknown, longer, other)) { true })
    }

    @Test fun privateFilesAreNeverOnlineQueriesAndOnlyChosenRowsArePlayable() {
        assertTrue(RecordingFinder.canAskYandex(missing))
        assertFalse(RecordingFinder.canAskYandex(missing.copy(uploaded = true)))
        assertFalse(RecordingFinder.canAskYandex(PersonalSongs.now))
        assertFalse(RecordingFinder.canAskYandex(other.copy(id = "820000000000022")))
        assertTrue(RecordingFinder.matches(missing, listOf(other)) { false }.isEmpty())
    }
}
