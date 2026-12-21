package music.tune.android

import org.junit.Assert.*
import org.junit.Test

class WaveReturnTest {
    @Test fun delayedHomeKeepsPlayingTheOldSongAndNeverOverwritesANewSelection() {
        val request = HomeReturnPhase.REQUESTING
        assertEquals(HomeReturnPhase.Event.WAIT, request.audioEvent(false, true, false))
        assertEquals(HomeReturnPhase.Event.SUPERSEDED, request.audioEvent(true, true, false))
        val next = HomeReturnPhase.BUFFERING
        assertEquals(HomeReturnPhase.Event.WAIT, next.audioEvent(true, false, false))
        assertEquals(HomeReturnPhase.Event.READY, next.audioEvent(false, true, false))
        assertEquals(HomeReturnPhase.Event.FAILED, next.audioEvent(false, false, true))
        assertEquals(HomeReturnPhase.Event.WAIT, HomeReturnPhase.IDLE.audioEvent(true, true, true))
    }

    private val source = PlayContext("radio", HOME_SEED, HOME_LABEL, "initial")
    private val key = WaveReturn.Key("account", setOf("mood:calm"), "profile", null, false,
        emptySet(), personal=true, restored=true, uploads=false, catalog="one")
    private fun song(id: String) = Track(id, "Song $id")
    private fun ready(options: WaveReturn.Key = key, tracks: List<Track> = listOf(song("1"))) =
        WaveReturn().apply {
            started("initial", options)
            leave(source, 1_000L) { tracks }
        }

    @Test fun detoursDoNotReplaceTheHomeQueueOrRepeatSongsHeardInSearch() {
        val state = ready(tracks=listOf("1","2","2","3","4","5","6").map(::song))
        state.played("2")
        state.played("2")
        state.leave(PlayContext("search"), 20_000L) { error("must retain the home queue") }
        state.played("4")
        state.leave(PlayContext("radio","artist:20","Исполнитель","other"), 25_000L) {
            error("a different station must not overwrite the home queue")
        }
        val wave = state.take(key, 119_000L, "1") { it.id != "5" }
        assertEquals("initial",wave?.session)
        assertEquals(listOf("3","6"),wave?.tracks?.map { it.id })
        assertNull(state.take(key, 120_000L, null) { true })
    }

    @Test fun ageStartsWhenLeavingAndExpiresAfterExactlyFiveMinutes() {
        assertNotNull(ready().take(key, 300_999L, null) { true })
        val expired = ready()
        expired.leave(PlayContext("search"), 300_999L) { error("no new snapshot") }
        assertNull(expired.take(key, 301_000L, null) { true })
        assertNull(ready().take(key, 999L, null) { true })
    }

    @Test fun differentAccountFiltersOrDeviceInvalidateEvenWhenSwitchingBack() {
        for (next in listOf(
            key.copy(uid="someone"), key.copy(seeds=setOf("mood:active")), key.copy(tuning="skipAI"),
            key.copy(route="headset"), key.copy(group=true), key.copy(hidden=setOf("2")),
            key.copy(personal=false), key.copy(restored=false), key.copy(uploads=true),
            key.copy(catalog="two"), key.copy(format="strict"), key.copy(pure=true), key.copy(dj=true)
        )) {
            val state = ready()
            assertNull(state.take(next, 1_200L, null) { error("invalid snapshot") })
            assertNull(state.take(key, 1_300L, null) { true })
        }
    }

    @Test fun privateItemsAndBlockedOrUnavailableSongsNeverEnterTheReturnedQueue() {
        val candidates = listOf(
            song(""), song(PersonalSongs.NOW), song("820000000000001"), song("830000000000001"),
            song("11").copy(uploaded=true), song("12").copy(unavailable=true),
            song("13").copy(mediaType="podcast_episode"), song("14").copy(album=Card(Kind.ALBUM,"8000000000","Личное")),
            song("15").copy(artists=listOf(Card(Kind.ARTIST,"800000000","Личный"))),
            song("16").copy(catalog=true), song(PersonalSongs.SHARED_NOW), song("17"), song("18")
        )
        val options = key.copy(hidden=setOf("17"),restored=false)
        val returned = ready(options,candidates).take(options,1_400L,null) { true }
        assertEquals(listOf(song("18")), returned?.tracks)
        val restored = ready(tracks=listOf(song(PersonalSongs.SHARED_NOW)))
        assertNotNull(restored.take(key,1_401L,null) { true })
    }

    @Test fun boundedTailAndExplicitResetOrRefresh() {
        val state = ready(tracks=(1..50).map { song("$it") })
        assertEquals((1..8).map { song("$it") },state.take(key, 1_002L,null) { true }?.tracks)
        val interrupted = ready()
        interrupted.clear()
        assertNull(interrupted.take(key, 1_002L,null) { true })
        val refreshed = ready()
        refreshed.started("fresh",key)
        assertNull(refreshed.take(key, 1_002L,null) { true })
        val heard = ready()
        heard.played("1")
        assertNull(heard.take(key, 1_002L,null) { true })
        assertNull(ready().take(key, 1_002L,null) { false })
    }

    @Test fun foreignSessionsAndManualInsertionsCannotSeedTheCache() {
        for (ctx in listOf(source.copy(item="artist:9"),source.copy(kind="search"),
            source.copy(wave="other"),PlayContext(name="Очередь"),source.copy(wave=null))) {
            val state = WaveReturn()
            state.started("initial",key)
            state.leave(ctx,1_000L) { error("unexpected queue read") }
            assertNull(state.take(key,1_001L,null) { true })
        }
    }
}
