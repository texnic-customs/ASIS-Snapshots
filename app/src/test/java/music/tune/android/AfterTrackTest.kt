package music.tune.android

import org.junit.Assert.*
import org.junit.Test

class AfterTrackTest {
    @Test fun readyKeepsLivePositionAndPauseState() {
        val request = AfterTrack("1")
        assertEquals(AfterTrack.Action.KEEP, request.finish(true))
        assertFalse(request.requestNext())
    }

    @Test fun explicitSkipWaitsForOneRecommendation() {
        val request = AfterTrack("1")
        assertTrue(request.requestNext())
        assertTrue(request.requestNext())
        assertEquals(AfterTrack.Action.NEXT, request.finish(true))
        assertEquals(AfterTrack.Action.KEEP, request.finish(true))
    }

    @Test fun lateAnswerAdvancesExactlyOnce() {
        val request = AfterTrack("1")
        request.ended()
        assertEquals(AfterTrack.Action.PLAY_NEXT, request.finish(true))
        assertEquals(AfterTrack.Action.KEEP, request.finish(true))
    }

    @Test fun rollbackOnlyResumesIfPlaybackReachedEnd() {
        val request = AfterTrack("1")
        request.ended()
        assertEquals(AfterTrack.Action.RESUME, request.finish(false))
        assertEquals(AfterTrack.Action.KEEP, AfterTrack("1").finish(false))
    }

    @Test fun manualSeekCancelsPendingJump() {
        val request = AfterTrack("1")
        request.requestNext()
        request.ended()
        request.repositioned()
        assertEquals(AfterTrack.Action.KEEP, request.finish(true))
    }

    @Test fun noSeedOrDuplicateAtBoundary() {
        val request = AfterTrack("1")
        val tracks = listOf("1", "2", "1", "2", "3").map { Track(it, "Same", emptyList()) }
        assertEquals(listOf("2", "3"), request.recommendations(tracks).map { it.id })
        assertTrue(request.recommendations(tracks.take(1)).isEmpty())
    }
}
