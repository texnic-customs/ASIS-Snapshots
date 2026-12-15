package music.tune.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PersonalWaveTest {
    private val source = PlayContext("radio", "user:onyourwave", "Моя волна", "session")
    private val song = PersonalSongs.now
    private val songs = listOf(song, Track("910000000002", "Второй"))
    private val incoming = (1..200).map { Track(it.toString(), "Трек $it") }

    @Test fun singleSongWaitsForAtLeastTwentyAndNeverLoopsWithinTheBatch() {
        repeat(60) { i ->
            val wave = source.copy(wave = "wave-$i")
            val batch = incoming.take(19)
            assertSame(batch, PersonalWave.mix(wave, batch, emptyList(), listOf(song), emptySet()))
            val mixed = PersonalWave.mix(wave, incoming, emptyList(), listOf(song), emptySet())
            assertTrue(mixed.indexOf(song) in 20..30)
            assertEquals(incoming, mixed.filterNot { it == song })
            assertEquals(1, mixed.count { it == song })
        }
    }

    @Test fun shortBatchesAndTrimmingKeepSpacingWithoutDroppingSongs() {
        val result = mutableListOf<Track>()
        var saved = "{}"
        for (batch in incoming.chunked(3)) {
            val rotation = PersonalRotation(saved)
            result += PersonalWave.mix(source, batch, result.takeLast(30), songs, emptySet(), rotation)
            saved = rotation.encode()
        }
        val positions = result.indices.filter { result[it] in songs }
        assertEquals(2, positions.size)
        assertEquals(songs.toSet(), positions.map { result[it] }.toSet())
        assertTrue(positions.first() in 20..30)
        assertTrue(positions.zipWithNext().all { (a, b) -> b - a in 31..45 })
        assertEquals(incoming, result.filterNot { it in songs })
    }

    @Test fun restartingOrSkippingDoesNotResetTheWeekAndOtherAccountsAreIndependent() {
        val now = 1_800_000_000L
        val rotation = PersonalRotation(now = now)
        val first = PersonalWave.mix(source, incoming, emptyList(), listOf(song), emptySet(), rotation)
        assertEquals(1, first.count { it == song })
        val saved = rotation.encode()
        assertTrue(!saved.contains(song.artistText) && !saved.contains(song.title))
        fun restart(seconds: Long, raw: String = saved) = PersonalWave.mix(
            source.copy(wave = "next-$seconds"), incoming, emptyList(), listOf(song), emptySet(),
            PersonalRotation(raw, now + seconds))
        for (elapsed in listOf(0L, 1L, 86_400L, 604_799L)) assertSame(incoming, restart(elapsed))
        assertTrue(song in restart(1, "{}"))
        assertTrue(song in restart(604_800))
        assertTrue(song in restart(0, "corrupt"))
        assertTrue(song in restart(-1))
    }

    @Test fun matchingRecordingCannotReenterUnderAnotherIdOrThroughTheRecentQueue() {
        val copy = song.copy(id = "820000000000001", title = "  сейчас ",
            artists = listOf(Card(Kind.ARTIST, "002", "NewLightChild")))
        val other = copy.copy(id = "820000000000002", artists = listOf(Card(Kind.ARTIST, "003", "Другой")))
        val rotation = PersonalRotation()
        val mixed = PersonalWave.mix(source, incoming, emptyList(), listOf(song, copy, other), emptySet(), rotation)
        assertEquals(1, mixed.count { it == song || it == copy })
        assertTrue(other in mixed)
        assertSame(incoming, PersonalWave.mix(source, incoming, emptyList(), listOf(copy), emptySet(), rotation))
        assertSame(incoming, PersonalWave.mix(source, incoming, listOf(song), listOf(copy), emptySet()))
        assertSame(incoming, PersonalWave.mix(source, incoming, emptyList(), listOf(copy, song), setOf(song.id)))
        val server = incoming + copy.copy(id = "194")
        assertSame(server, PersonalWave.mix(source, server, emptyList(), listOf(song), emptySet()))
    }

    @Test fun previousVersionStartsAndOfflinePlaybackShareTheSameCutoff() {
        val now = 1_800_000_000L
        val rotation = PersonalRotation(now = now)
        assertTrue(now in rotation.window && now - 604_799 in rotation.window)
        assertTrue(now - 604_800 !in rotation.window && now + 1 !in rotation.window)
        val started = setOf(song.id)
        assertSame(incoming, PersonalWave.mix(source, incoming, emptyList(), listOf(song), started, rotation))
        assertEquals(incoming, rotation.offline(incoming + song, true, started))
        assertEquals(listOf(song), rotation.offline(listOf(song), true, started))
        assertTrue(rotation.offline(listOf(song), false, started).isEmpty())
        assertEquals(incoming + song, rotation.offline(incoming + song, true, emptySet()))
        rotation.reserve(song)
        assertEquals(incoming, rotation.offline(incoming + song, true, emptySet()))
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
