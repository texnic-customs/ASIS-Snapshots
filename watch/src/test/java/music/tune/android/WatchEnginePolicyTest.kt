package music.tune.android

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class WatchEnginePolicyTest {
    private val policy = WatchEnginePolicy
    private fun song(id: Int) = Track(id.toString(), "Запись $id")
    private fun playlist(id: String, owner: String? = "user") = Card(Kind.PLAYLIST,id,"Плейлист $id",owner=owner)

    @Test fun streamRequestsUseTheTwoOrdinaryQualityOptions() {
        assertTrue(WatchEngineState().economy)
        assertEquals("lq",policy.quality(true))
        assertEquals("nq",policy.quality(false))
        assertEquals("user:onyourwave",policy.STATION)
    }

    @Test fun listKeepsFirstPlayableCopyAndSkipsMissingIds() {
        val first = song(3)
        val rows = listOf(song(1).copy(id="  "), song(3).copy(unavailable=true),first,
            song(5),song(3).copy(title="Другое издание"),song(8))
        val playable = policy.playable(rows) {
            assertTrue(it.id.isNotBlank())
            !it.unavailable
        }
        assertEquals(listOf(first,song(5),song(8)), playable)
    }

    @Test fun listStopsCheckingAfterOnePage() {
        var checked = 0
        val rows = List(1_000,::song)
        val first = policy.playable(rows) { checked++; true }
        assertEquals(40,first.size)
        assertEquals(40,checked)
        assertEquals(rows.take(40),first)
    }

    @Test fun playlistKeysIncludeTheOwnerAndRejectIncompleteCards() {
        val own = playlist("12")
        val friend = playlist("12","friend")
        val invalid = listOf(playlist(""),playlist("1",null),playlist("4"," "),own.copy(kind=Kind.ALBUM))
        assertEquals(listOf(own,friend),policy.playlists(listOf(own)+invalid,listOf(friend,own,friend)))
    }

    @Test fun aLongPersonalCollectionCannotHideSavedPlaylists() {
        val mine = List(50) { playlist(it.toString()) }
        val saved = List(50) { playlist(it.toString(), "friend") }
        val result = policy.playlists(mine,saved)
        assertEquals(32,result.size)
        assertEquals(mine.take(16),result.filter { it.owner == "user" })
        assertEquals(saved.take(16),result.filter { it.owner == "friend" })
        assertEquals(listOf(saved.first()),policy.playlists(emptyList(),saved.take(1)))
    }

    @Test fun queueNeverStartsAtAFilteredNeighbour() {
        val rows = listOf(song(0).copy(id=""),song(1),song(2).copy(unavailable=true),song(3),song(4),song(5).copy(id=" "))
        val (queue,index) = policy.queue(rows,3) { !it.unavailable }!!
        assertEquals(listOf(song(1),song(3),song(4)),queue)
        assertEquals(1,index)
        assertSame(rows[3],queue[index])
        for (requested in listOf(-1,0,2,5,6,Int.MAX_VALUE)) {
            assertNull(policy.queue(rows,requested) { !it.unavailable })
        }
        assertNull(policy.queue(emptyList(),0) { true })
    }

    @Test fun longQueueAlwaysContainsTheSelectedOccurrence() {
        val rows = List(103) { song(it%9).copy(title="Версия $it") }
        for (requested in rows.indices) {
            var checks = 0
            val (queue,index) = policy.queue(rows,requested) { checks++; true }!!
            assertEquals(40, queue.size)
            assertEquals(40, checks)
            assertSame(rows[requested],queue[index])
        }
    }

    @Test fun unknownDurationAndSeekBoundsDoNotLeakMediaSentinels() {
        val unset = Long.MIN_VALUE + 1
        assertEquals(0L,policy.duration(unset,unset))
        assertEquals(190_000L,policy.duration(unset,190_000))
        assertEquals(180_000L,policy.duration(180_000,190_000))
        assertEquals(0L,policy.position(unset,190_000))
        assertEquals(180_000L,policy.position(Long.MAX_VALUE,180_000))
        assertEquals(20_000L,policy.position(20_000,0))
    }

    @Test fun accountAndNetworkErrorsAreDistinctAndDoNotExposeFailureDetails() {
        val results = listOf(
            MusicError("private",401),MusicError("private",403),MusicError("private",404),
            MusicError("private",429),MusicError("private",503),IOException("private"),
            IllegalArgumentException("private")
        ).map(policy::error)
        assertEquals(results.size,results.distinct().size)
        assertTrue(results.none { it.isBlank() || "private" in it })
    }
}
