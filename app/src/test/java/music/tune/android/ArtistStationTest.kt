package music.tune.android

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ArtistStationTest {
    // Fixture IDs only. Neither the parser nor the player knows an artist by name.
    private val whywe = Card(Kind.ARTIST, "71", "Whywe")
    private val other = Card(Kind.ARTIST, "72", "SABU")
    private val background = Track("1", "обои", listOf(other), batch = "batch-1")
    private val duet = Track("2", "Дуэт", listOf(other, whywe), batch = "batch-1")
    private val solo = Track("3", "Соло", listOf(whywe))

    @Test fun artistIdWinsOverGenericContextAndFeedbackId() {
        val card = requireNotNull(Card.wave(JSONObject("""
            {"id":"999","title":"Whywe","seeds":["user:onyourwave"],
             "agent":{"type":"ARTIST","id":"71"}}
        """)))
        assertEquals("artist:71", card.id)
        assertEquals(listOf("artist:71"), card.stationSeeds())
        assertEquals(card, Card.fromCache(card.cached()))
        assertFalse(card.lookupArtist)
        val nested = Card.wave(JSONObject("""
            {"title":"Whywe","seeds":["user:onyourwave","settingMoodEnergy:calm"],
             "wave":{"seeds":[{"type":"artist","tag":71}]}}
        """))
        assertEquals(listOf("artist:71", "settingMoodEnergy:calm"), nested?.stationSeeds())
        assertEquals("artist:71", Card.wave(JSONObject("""{"name":"Whywe","id":71}"""), artistCard = true)?.id)
    }

    @Test fun unverifiedArtistNeverFallsBackToPersonalRadioOrTheFirstSearchHit() {
        val card = requireNotNull(Card.wave(JSONObject("""
            {"title":"Whywe","seeds":["user:onyourwave"],"agent":{"type":"artist"}}
        """)))
        assertTrue(card.lookupArtist)
        assertTrue(card.stationSeeds().isEmpty())
        assertEquals(card, Card.fromCache(card.cached()))
        assertEquals("71", ArtistStation.exactArtist(" WHYWE ", listOf(other, whywe, whywe)))
        assertNull(ArtistStation.exactArtist("Whywe", listOf(other, whywe.copy(title = "Whywe remix"))))
        assertNull(ArtistStation.exactArtist("Whywe", listOf(whywe, whywe.copy(id = "74"))))
        val conflict = Card.wave(JSONObject("""{"title":"Whywe","artist":{"id":71},"seeds":["artist:72"]}"""))
        assertTrue(requireNotNull(conflict).lookupArtist)
        assertEquals(listOf("mood:night"), Card.wave(JSONObject("""
            {"title":"Ночь","seeds":["mood:night"],"agent":{"id":"73","type":"mood"}}
        """))?.stationSeeds())
    }

    @Test fun firstPlayableCollaborationIsFollowedByTheSameSessionInOriginalOrder() = runBlocking {
        val unavailable = solo.copy(unavailable = true)
        val selected = requireNotNull(ArtistStation.load(
            listOf(HOME_SEED, "artist:71"), "Whywe", { true },
            search = { error("Artist ID is known") },
            start = {
                assertEquals(listOf("artist:71"), it)
                Wave("whywe-radio", listOf(background, unavailable, duet, background, solo))
            },
            tracks = { error("Radio already contains a matching credit") },
            allowed = { !it.unavailable },
        ))
        assertEquals("artist:71", selected.item)
        assertEquals("whywe-radio", selected.wave.session)
        assertEquals(listOf(duet, background, solo), selected.wave.tracks)
        assertEquals("batch-1", selected.wave.tracks.first().batch)
    }

    @Test fun usesExactSearchAndVerifiedCatalogueRecordingWhenRadioHasNoArtistSong() = runBlocking {
        val selected = requireNotNull(ArtistStation.load(
            emptyList(), "Whywe", { true },
            search = { listOf(other, whywe) },
            start = {
                assertEquals(listOf("artist:71"), it)
                Wave("new-session", listOf(background))
            },
            tracks = { id ->
                assertEquals(whywe.id, id)
                listOf(background, duet.copy(mediaType = "podcast_episode"), solo)
            },
            allowed = { true },
        ))
        assertEquals(listOf(solo, background), selected.wave.tracks)
        assertEquals("new-session", selected.wave.session)
    }

    @Test fun missingOrAmbiguousArtistNeverStartsAnUnrelatedQueue() {
        assertThrows(MusicError::class.java) {
            runBlocking {
                ArtistStation.load(emptyList(), "Whywe", { true }, { listOf(other) },
                    { error("Do not start radio") }, { error("Do not fetch tracks") }, { true })
            }
        }
        assertThrows(MusicError::class.java) {
            runBlocking {
                ArtistStation.queue("71", listOf(background), { !it.unavailable }) {
                    listOf(background.copy(artists = listOf(other.copy(title = whywe.title))), solo.copy(unavailable = true))
                }
            }
        }
    }

    @Test fun obsoleteRepliesCannotReplaceANewerArtistOrTheReturnedWave() = runBlocking {
        for (stage in listOf("search", "radio", "catalogue")) {
            var serial = 1
            val obsolete = ArtistStation.load(emptyList(), "Whywe", { serial == 1 },
                search = { if (stage == "search") serial++; listOf(whywe) },
                start = { assertEquals(1, serial); if (stage == "radio") serial++; Wave("late", listOf(background)) },
                tracks = { assertEquals(1, serial); serial++; listOf(solo) }, allowed = { true })
            assertNull(obsolete)
        }
        val card = Card(Kind.WAVE, "artist:71", "Whywe")
        val active = PlayContext("radio", "artist:71", "Whywe", "first")
        val returned = PlayContext("radio", HOME_SEED, HOME_LABEL, "second")
        assertTrue(card.matchesStation(active))
        assertTrue(active.isArtistStation())
        assertFalse(card.matchesStation(active.copy(item = "artist:72")))
        assertFalse(card.matchesStation(returned))
        assertFalse(returned.isArtistStation())
        assertFalse(returned.homeStation().canReturn)
        assertTrue(PersonalWave.accepts(returned))
        assertFalse(PersonalWave.accepts(active))
    }
}
