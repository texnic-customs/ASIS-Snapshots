package music.tune.android

import org.junit.Assert.*
import org.junit.Test

class WatchUpdatePolicyTest {
    @Test fun startupIntervalAndClockCorrections() {
        val now = 1_800_000_000_000L
        assertTrue(WatchUpdatePolicy.due(now,0))
        assertFalse(WatchUpdatePolicy.due(now,now))
        assertFalse(WatchUpdatePolicy.due(now,now - 6 * 3600000 + 1))
        assertTrue(WatchUpdatePolicy.due(now,now - 6 * 3600000))
        assertTrue(WatchUpdatePolicy.due(now,now + 1))
    }

    @Test fun noUnattendedInstallsWithMeteringPlaybackOptOutOrMissingPermission() {
        for (i in 0..15) {
            val enabled = i and 1 != 0
            val allowed = i and 2 != 0
            val metered = i and 4 != 0
            val idle = i and 8 != 0
            assertEquals(i == 11, WatchUpdatePolicy.automatic(enabled, allowed, metered, idle))
        }
    }
}
