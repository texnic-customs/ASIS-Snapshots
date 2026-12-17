package music.tune.android

import org.junit.Assert.*
import org.junit.Test

class WatchWordSyncTest {
    @Test fun optionalRecognizerRespectsNetworkAndAvailableStorage() {
        val free = 192L * 1024 * 1024
        assertTrue(WatchWordSync.permitsDownload(false, true, false, free))
        assertFalse(WatchWordSync.permitsDownload(true, false, false, free))
        assertFalse(WatchWordSync.permitsDownload(false, true, true, free))
        assertTrue(WatchWordSync.permitsDownload(false, false, true, free))
        assertFalse(WatchWordSync.permitsDownload(false, false, false, free - 1))
    }
}
