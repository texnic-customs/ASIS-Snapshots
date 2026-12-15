package music.tune.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WaveLearningTest {
    private val day = 86_400_000L
    private val now = 30L * day
    private fun song(id: String, vararg artists: String) = Track(
        id, "Private title", artists.map { Card(Kind.ARTIST, it, "Private artist") },
        cover = "https://example.org/art", duration = 100_000L
    )
    private val played = song("10", "lead", "guest").copy(
        similarArtists = listOf("neighbor"), genres = listOf(" Hip Hop ")
    )

    @Test fun countsPlayingIntervalsAtActualSpeedButNeverPauseOrBufferTime() {
        val progress = WaveProgress(100_000L)
        progress.start(0, 1f)
        progress.pause(20_000)
        progress.start(400_000, 1f)
        progress.changeSpeed(405_000, 2f)
        progress.pause(434_999)
        assertNull(progress.result(true))
        progress.start(500_000, 2f)
        progress.pause(500_001)
        assertEquals(WaveSignal.COMPLETED, progress.result(true))
        assertNull(progress.result(false))
    }

    @Test fun completedSelectionUsesActualDurationOfTheReplacement() {
        val progress = WaveProgress(50_000)
        progress.start(0, 1f, actualDurationMs = 100_000)
        assertNull(progress.result(false, progress.next(50_000)))
        assertEquals(WaveSignal.COMPLETED, progress.result(false, progress.next(85_000)))
    }

    @Test fun skipsRequireExplicitForwardForTheSameTrackWithinFirstQuarterAndThirtySeconds() {
        val progress = WaveProgress(100_000)
        progress.start(0, 1f)
        val tap = progress.next(24_999)
        progress.pause(50_000)
        assertNull(progress.result(false))
        assertNull(progress.result(true))
        assertNull(progress.result(false, WaveProgress(100_000).next(1)))
        assertEquals(WaveSignal.SKIPPED, progress.result(false, tap))
        val long = WaveProgress(300_000)
        long.start(0, 1f)
        assertEquals(WaveSignal.SKIPPED, long.result(false, long.next(29_999)))
        assertNull(long.result(false, long.next(30_000)))
        val short = WaveProgress(16_000)
        short.start(0, 1f)
        assertNull(short.result(false, short.next(4_000)))
    }

    @Test fun ignoresErrorsSeeksRestorationAndUnknownDuration() {
        listOf(WaveProgress(100_000).apply { invalidate() }, WaveProgress(100_000, 30_000),
            WaveProgress(0)).forEach { progress ->
            progress.start(0, 1f)
            assertNull(progress.result(false, progress.next(2_000)))
            progress.pause(100_000)
            assertNull(progress.result(true))
        }
    }

    @Test fun ranksLeadGuestsRelatedArtistsAndGenresInBothDirections() {
        val completed = WaveLearning().append(played, WaveSignal.COMPLETED, now)
        val skipped = WaveLearning().append(played, WaveSignal.SKIPPED, now)
        val other = song("20", "other")
        val candidates = listOf(song("21", "lead"), song("22", "guest"),
            song("23", "neighbor"), other.copy(genres = listOf("hip hop")), other)
        val positive = candidates.map(completed::score)
        val negative = candidates.map(skipped::score)
        assertTrue(positive.zipWithNext().all { (a, b) -> a > b })
        assertTrue(negative.zipWithNext().all { (a, b) -> a < b })
        assertEquals(0.0, positive.last(), 0.0)
        assertEquals(positive[2], completed.score(other.copy(similarArtists = listOf("lead"))), 0.0)
        val repeated = completed.append(played, WaveSignal.COMPLETED, now)
        assertEquals(positive.first(), repeated.score(candidates.first()), 0.0)
    }

    @Test fun historyExpiresAndLatestCompletionClearsTheSkip() {
        val history = WaveLearning().append(played, WaveSignal.SKIPPED, now)
        assertEquals(setOf(played.id), history.skipped)
        val later = WaveLearning.read(history.encode(), now + 3 * day)
        assertTrue(later.skipped.isEmpty())
        assertTrue(later.score(song("20", "lead")) > history.score(song("20", "lead")))
        assertEquals(0, WaveLearning.read(history.encode(), now + 14 * day + 1).count)
        assertEquals(0, WaveLearning.read(history.encode(), now - 1).count)
        val replayed = history.append(played, WaveSignal.COMPLETED, now + 1)
        assertTrue(replayed.skipped.isEmpty())
        assertTrue(replayed.score(played) > 0.0)
    }

    @Test fun boundsAndSanitizesLocalStorageAndRejectsInvalidData() {
        var history = WaveLearning()
        repeat(205) { n -> history = history.append(played.copy(id = n.toString()), WaveSignal.SKIPPED, now + n) }
        val raw = history.encode()
        assertFalse(raw.contains("Private"))
        assertFalse(raw.contains("https"))
        val restored = WaveLearning.read(raw, now + 205)
        assertEquals(200, restored.count)
        assertFalse("4" in restored.skipped)
        assertTrue("5" in restored.skipped)
        assertTrue(restored.score(played) in -6.0..6.0)
        assertEquals(0, WaveLearning.read("invalid", now).count)
        assertEquals(0, WaveLearning().append(played.copy(id = "file:///private"), WaveSignal.COMPLETED, now).count)
        assertEquals(0, WaveLearning().append(played.copy(mediaType = "podcast_episode"), WaveSignal.COMPLETED, now).count)
    }
}
