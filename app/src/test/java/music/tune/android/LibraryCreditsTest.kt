package music.tune.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LibraryCreditsTest {
    private val by=listOf(Card(Kind.ARTIST,"23","A, Б"),Card(Kind.ARTIST,"","C"))
    private val credits=LibraryCredits("Запись",by,2,1)
    private val album=Card(Kind.ALBUM,"125","Album")

    @Test fun creditNamesRemainSeparateEvenWithCommasAndUnknownIds() {
        val params=credits.params(album.id,album.title)
        assertEquals("23",params["artistId"])
        assertEquals("A, Б, C",params["artist"])
        val parsed=LibraryCredits.read(JSONObject().put("artists",JSONArray(params.getValue("artists"))))
        assertEquals(by,parsed)
        assertEquals("1",params["position"])
        assertEquals("2",params["disc"])
        assertNull(credits.check(album.id))
        val cleared=credits.copy(artists=by.takeLast(1),position=0,disc=0).params(album.id,album.title,true)
        assertEquals("0",cleared["disc"])
        assertEquals("0",cleared["position"])
        assertEquals("",cleared["artistId"])
    }

    @Test fun rejectsBadArtistIdentifiersDuplicateIdsInvalidLengthsAndWrongDisc() {
        assertNotNull(credits.check("0"))
        for(change in listOf(
            credits.copy(artists=listOf(by[0].copy(id="0002"))),
            credits.copy(artists=listOf(by[0],by[0].copy(title="Another"))),
            credits.copy(artists=listOf(by[0].copy(title="X".repeat(81)))),
            credits.copy(artists=listOf(by[0].copy(title="X".repeat(80))),song="Y".repeat(160)),
            credits.copy(artists=List(9) { by[0].copy(id=(it+1).toString()) }),
            credits.copy(disc=100),credits.copy(position=1000))) {
            assertNotNull(change.check(album.id))
            assertTrue(runCatching{change.params(album.id,album.title)}.isFailure)
        }
    }

    private fun entry(id:String)=SharedAudio.Entry(album.id,"",AudioPin(id,"a".repeat(64),10000),
        180_000L,artist=credits.by,title="Track $id",release=album.title,
        artists=by,disc=2,position=1)

    @Test fun structuredCreditsApplyOnlyToTheSameEditionAndKeepUnlinkedNames() {
        val track = Track("45", "Track", listOf(by[0]), album=album)
        val entry = entry("45").copy(artist="")
        assertEquals(by, entry.creditsFor(track))
        assertEquals(by, PersonalSongs.sharedTrack(track.id) { entry }?.artists)
        assertEquals(listOf(by[0]), PlayerCredits.from(entry.creditsFor(track)).destinations)
        assertEquals(track.artists, entry.creditsFor(track.copy(album=album.copy(id="126"))))
        assertEquals(track.artists, entry.creditsFor(track.copy(id="46")))
        assertEquals(track.artists, entry.copy(artists=emptyList()).creditsFor(track))
    }

    @Test fun warnForMatchingEditionButNotTheSameIdOrDifferentArtist() {
        val same = entry("45").copy(title="  ЗАПИСЬ  ")
        val catalog = mapOf("45" to same)
        assertEquals("45",credits.possibleDuplicate("46",catalog))
        assertNull(credits.possibleDuplicate("45",catalog))
        assertNull(credits.copy(song="Другой трек").possibleDuplicate("46",catalog))
        assertNull(credits.copy(artists=listOf(by[0].copy(id="24"))).possibleDuplicate("46",catalog))
        assertNull(credits.copy(artists=listOf(Card(Kind.ARTIST,"","Другой"))).possibleDuplicate("46",catalog))
        assertEquals("45",credits.possibleDuplicate("46",
            mapOf("45" to same.copy(artists=emptyList(),artist=by.first().title.lowercase()))))
    }

    @Test fun playbackStaysBeforeFilesAndAdminStaysAboveRemoval() {
        val order = TrackAction.entries.sortedBy { it.group }
        assertTrue(order.indexOf(TrackAction.NEXT)<order.indexOf(TrackAction.ALBUM))
        assertTrue(order.indexOf(TrackAction.ARTIST)<order.indexOf(TrackAction.FILE))
        assertEquals(listOf(TrackAction.ADMIN,TrackAction.REMOVE),order.takeLast(2))
    }

    @Test fun onlyKnownLegacySongGetsMappedToPublicEdition() {
        val now = PersonalSongs.now
        assertEquals(PersonalSongs.SHARED_NOW,now.publicEdition().id)
        assertTrue(RecordingFinder.sharedTarget(now.publicEdition(), LocalRole.ADMIN))
        val privateTrack=now.copy(id="820000000000033")
        assertSame(privateTrack,privateTrack.publicEdition())
        assertFalse(RecordingFinder.sharedTarget(privateTrack.publicEdition(), LocalRole.ADMIN))
        assertFalse(RecordingFinder.sharedTarget(now.publicEdition(), null))
    }

    @Test fun stableDiscPlacementOnlyInTheRightEditionWithoutDuplicatingOfficialTracks() {
        val catalog=mapOf("77" to entry("77"),"88" to entry("88"),
            "99" to entry("99").copy(disc=3,position=5))
        val items=catalog.keys.map { requireNotNull(PersonalSongs.sharedTrack(it,catalog::get)) }
        assertEquals(by,items.first().artists)
        val official=(1..4).map { Track(it.toString(),"original$it",album=album) }
        val page=MusicPage(album,official,disks=listOf(2,2))
        val result=page.withLibrarySongs(items.reversed(),catalog)
        assertEquals(listOf("1","2","77","88","3","4","99"),result.tracks.map { it.id })
        assertEquals(listOf(2,4,1),result.disks)
        assertEquals(result,result.withLibrarySongs(items,catalog))
        assertEquals(official,page.copy(card=album.copy(id="32")).withLibrarySongs(items,catalog).tracks)
    }
}
