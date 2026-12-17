package music.tune.android

import org.junit.Assert.*
import org.junit.Test

class WatchWaveReturnTest {
    private val source = PlayContext("radio", WatchEnginePolicy.STATION, WatchEnginePolicy.WAVE, "session")
    private val key = WaveReturn.Key("account", setOf("rock"), "tuning", null,
        false, emptySet(), true, false, false, "catalog")
    private fun song(id: Int) = Track(id.toString(), "Песня $id")
    private fun saved() = WaveReturn().apply {
        started(source.wave!!, key)
        leaveWatchQueue(source, 1_000L, sequenceOf(song(1),song(2),song(3),song(2),song(4)))
    }

    @Test fun resumeOnceInOriginalOrderSkippingPlayedDislikedAndDuplicateTracks() {
        val history = saved()
        history.played("1")
        history.leaveWatchQueue(PlayContext("search"), 4_000L, emptySequence())
        val result = history.take(key, 5_000L, null) { it.id != "3" }!!
        assertEquals(source.wave, result.session)
        assertEquals(listOf(song(2),song(4)), result.tracks)
        assertNull(history.take(key, 5_001L, null) { true })
    }

    @Test fun expiredChangedOrRejectedBatchRequiresNewWave() {
        assertNull(saved().take(key, 1_001L + WaveReturn.MAX_AGE, null) { true })
        assertNull(saved().take(key, 999L, null) { true })
        assertNotNull(saved().take(key, 999L + WaveReturn.MAX_AGE, null) { true })
        assertNull(saved().take(key, 4_000L, null) { false })
        for (different in listOf(key.copy(uid="other"), key.copy(seeds=emptySet()),
            key.copy(tuning="new"), key.copy(personal=false), key.copy(catalog="other"))) {
            val history = saved()
            assertNull(history.take(different, 2_000L, null) { true })
            assertNull(history.take(key, 2_001L, null) { true })
        }
    }

    @Test fun stopOtherStationsAndMismatchedSessionsDiscardHistory() {
        val history = saved()
        history.clear()
        assertNull(history.take(key, 1_001L, null) { true })
        for (other in listOf(source.copy(item="artist:9"),source.copy(wave="changed"),source.copy(kind="album"))) {
            val pending = WaveReturn().apply { started(source.wave!!, key) }
            pending.leaveWatchQueue(other, 1_001L, sequenceOf(song(1)))
            assertNull(pending.take(key, 1_002L, null) { true })
        }
    }

    @Test fun queueReadIsLazyAndBounded() {
        val history = WaveReturn()
        history.started(source.wave!!, key)
        var read = 0
        history.leaveWatchQueue(source, 10L, generateSequence { song(++read) })
        assertEquals(WaveReturn.LIMIT, read)
        assertEquals(WaveReturn.LIMIT, history.take(key, 20L, null) { true }!!.tracks.size)
    }
}
