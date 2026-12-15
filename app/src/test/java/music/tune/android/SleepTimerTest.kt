package music.tune.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SleepTimerTest {
    @Test fun exactMinuteEntryDoesNotClampOrAcceptTheOldNegativeCommands() {
        for (invalid in listOf("", "0", "-1", "-2", "1.5", "181", "1200")) {
            assertNull(SleepTimer.parse(invalid))
        }
        for (minute in 1..SleepTimer.MAX_MINUTES) {
            assertEquals(minute, SleepTimer.parse(minute.toString()))
        }
    }

    @Test fun allDialValuesRoundTripAcrossTheAngleSeam() {
        for (minute in 1..SleepTimer.MAX_MINUTES) {
            val angle = SleepTimer.angle(minute)
            assertEquals(minute, SleepTimer.minutesAt(angle, 1))
            assertEquals(minute, SleepTimer.minutesAt(angle - 360f, 1))
        }
        assertEquals(1, SleepTimer.minutesAt(112f, 2))
        assertEquals(SleepTimer.MAX_MINUTES, SleepTimer.minutesAt(68f, 179))
        assertEquals(90, SleepTimer.minutesAt(-90f, 50))
    }

    @Test fun anUncheckedTimerStopsAtTheDeadline() {
        val state = SleepTimer.start(1, false, now = 1_000L)
        assertEquals(60_000L, SleepTimer.remaining(state, 1_000L))
        assertEquals(SleepTimer.Action.NONE, SleepTimer.action(state, 60_999L, playing = true))
        assertEquals(SleepTimer.Action.STOP, SleepTimer.action(state, 61_000L, playing = true))
        assertEquals(SleepTimer.Action.STOP, SleepTimer.action(state, 65_321L, playing = false))
        assertFalse(SleepTimer.blockFade(state, 59_400L, 10_000L, 100_000L, 1f))
    }

    @Test fun finishItemOnlyArmsAtExpiryAndNeverRestartsAPausedTrack() {
        val state = SleepTimer.start(3, true, now = 0L)
        assertEquals(SleepTimer.Action.NONE, SleepTimer.action(state, 179_999L, playing = true))
        assertEquals(SleepTimer.Action.STOP, SleepTimer.action(state, 180_000L, playing = false))
        assertEquals(SleepTimer.Action.FINISH_ITEM, SleepTimer.action(state, 180_000L, playing = true))
        val armed = state.copy(stopAtMs = null)
        assertTrue(armed.active)
        assertNull(SleepTimer.remaining(armed, 245_000L))
        assertEquals(SleepTimer.Action.NONE, SleepTimer.action(armed, 245_000L, playing = true))
        assertTrue(SleepTimer.blockFade(armed, 245_000L, 0L, -1L, 1f))
        val cancelled = SleepState()
        assertFalse(cancelled.active)
        assertFalse(SleepTimer.blockFade(cancelled, 245_000L, 0L, 300_000L, 1f))
    }

    @Test fun crossfadeIsBlockedOnlyWhenTheDeadlineFallsWithinThisItemAtItsCurrentSpeed() {
        val state = SleepTimer.start(2, true, now = 0L)
        // There are four seconds on the timer and five seconds of media remaining.
        assertTrue(SleepTimer.blockFade(state, 116_000L, 75_000L, 80_000L, 1f))
        assertFalse(SleepTimer.blockFade(state, 116_000L, 75_000L, 80_000L, 2f))
        assertTrue(SleepTimer.blockFade(state, 110_000L, 75_000L, 80_000L, .5f))
        assertFalse(SleepTimer.blockFade(state, 90_000L, 75_000L, 80_000L, 1f))
        assertFalse(SleepTimer.blockFade(state, 90_000L, 0L, -1L, 1f))
        assertTrue(SleepTimer.blockFade(state, 120_000L, 0L, -1L, 1f))
    }

    @Test fun countdownNeverShowsZeroBeforeExpiry() {
        assertEquals("00:00", SleepTimer.countdown(-1))
        assertEquals("00:01", SleepTimer.countdown(1L))
        assertEquals("01:00", SleepTimer.countdown(59_978L))
        assertEquals("59:59", SleepTimer.countdown(3_599_000L))
        assertEquals("1:00:00", SleepTimer.countdown(3_600_000L))
        assertEquals("3:00:00", SleepTimer.countdown(10_800_000L))
    }
}
