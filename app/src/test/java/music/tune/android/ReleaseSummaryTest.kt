package music.tune.android

import org.junit.Assert.*
import org.junit.Test

class ReleaseSummaryTest {
    @Test fun currentBuildHasPlatformSummariesAndNoVersionGaps() {
        val current = releaseHistory.first()
        assertEquals(BuildConfig.VERSION_NAME, current.version)
        assertTrue(current.phone.isNotEmpty() && current.watch.isNotEmpty())
        val patch = current.version.substringAfterLast('.').toInt()
        assertEquals((patch downTo 3).map { "1.1.$it" }, releaseHistory.map { it.version })
        releaseHistory.forEach {
            assertTrue(it.phone.isNotEmpty())
            assertTrue((it.phone + it.watch).all { line -> line.isNotBlank() })
        }
    }

    @Test fun visibleWindowHandlesVariableWidthsGapsAndReversedLayout() {
        val edges = intArrayOf(15,35,51,100)
        for (x in -20..120) {
            assertEquals(edges.count { it <= x }, firstVisibleIndex(edges.size,x) { edges[it] })
            assertEquals(edges.count { -it <= -x }, firstVisibleIndex(edges.size, -x) { -edges[edges.lastIndex-it] })
        }
        assertEquals(0, firstVisibleIndex(0,10) { error("empty") })
        var reads = 0
        assertEquals(8192,firstVisibleIndex(20_000,8192) { reads++; it+1 })
        assertTrue(reads <= 15)
    }

    @Test fun sharedSmartSwitchPreservesOtherCalibrationOptions() {
        val base = WavePreferences(enabled=false,learn=false,spacing=false,freshReleases=true)
        val on = base.withSmart(true)
        assertTrue(on.smart && on.enabled)
        assertEquals(on, WavePreferences.read(on.encode()))
        assertEquals(base.copy(enabled=true),on.withSmart(false))
    }
}
