package music.tune.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PersonalWaveTest {
    private val source = PlayContext("radio", "user:onyourwave", "Моя волна", "session")
    private val song = Track("910000000001", "СЕЙЧАС")
    private val songs = listOf(song, Track("910000000002", "Второй"))
    private val incoming = (1..200).map { Track(it.toString(), "Трек $it") }

    @Test fun firstBatchPreservesServerOrderAndStartsAtSevenToTwelve() {
        repeat(60) { i ->
            val batch = incoming.take(15)
            val mixed = PersonalWave.mix(source.copy(wave = "wave-$i"), batch, emptyList(), listOf(song), emptySet())
            assertTrue(mixed.indexOf(song) + 1 in 7..12)
            assertEquals(batch, mixed.filterNot { it == song })
            assertEquals(1, mixed.count { it == song })
        }
    }

    @Test fun shortBatchesAndTrimmingKeepSpacingWithoutDroppingSongs() {
        val result = mutableListOf<Track>()
        for (batch in incoming.chunked(3)) {
            result += PersonalWave.mix(source, batch, result.takeLast(30), songs, emptySet())
        }
        val positions = result.indices.filter { result[it] in songs }
        assertTrue(positions.size >= 4)
        assertTrue(positions.first() + 1 in 7..12)
        assertTrue(positions.zipWithNext().all { (a, b) -> b - a in 31..45 })
        assertEquals(incoming, result.filterNot { it in songs })
    }

    @Test fun multipleChoicesRotateWhilePreviousSongIsKnown() {
        val mixed = PersonalWave.mix(source, incoming, emptyList(), songs, emptySet())
        val personal = mixed.filter { it in songs }
        assertTrue(personal.size >= 4)
        assertTrue(personal.zipWithNext().all { (a, b) -> a != b })
    }

    @Test fun unrelatedStationsOfflineAndDislikedTracksAreUntouched() {
        listOf(source.copy(item = "artist:42"), source.copy(item = "track:1"),
            source.copy(item = "user:onyourwave,artist:42"), source.copy(kind = "playlist"),
            source.copy(wave = null)).forEach {
            assertSame(incoming, PersonalWave.mix(it, incoming, emptyList(), songs, emptySet()))
        }
        assertSame(incoming, PersonalWave.mix(source, incoming, emptyList(), listOf(song), setOf(song.id)))
        assertSame(incoming, PersonalWave.mix(source, incoming, emptyList(), listOf(song.copy(unavailable = true)), emptySet()))
    }

    @Test fun localSongsNeverBecomeRemoteQueueIdsOrContextSeeds() {
        val mixed = PersonalWave.mix(source, incoming, emptyList(), songs, emptySet())
        assertEquals(incoming.takeLast(30).map { it.id }, PersonalWave.remoteQueue(mixed + song))
        assertNull(PersonalWave.remoteContext("track:" + song.id))
        assertNull(PersonalWave.remoteContext("user:onyourwave,track:" + song.id))
        assertNull(PersonalWave.remoteContext("album:8000000023"))
        assertNull(PersonalWave.remoteContext("settingMoodEnergy:sad,artist:800000035"))
        assertNull(PersonalWave.remoteContext("800000035"))
        assertEquals("artist:4841426", PersonalWave.remoteContext("artist:4841426"))
        assertEquals("track:42", PersonalWave.remoteContext("track:42"))
    }
}
