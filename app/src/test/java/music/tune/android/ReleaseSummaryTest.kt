package music.tune.android

import org.junit.Assert.*
import org.junit.Test

class ReleaseSummaryTest {
    @Test fun currentBuildHasPlatformSummariesAndNoVersionGaps() {
        val current = releaseHistory.first()
        assertEquals(BuildConfig.VERSION_NAME, current.version)
        assertTrue(current.phone.isNotEmpty())
        assertTrue(releaseHistory.single { it.version == "2.0.0" }.watch.isNotEmpty())
        assertEquals((20 downTo 3).map { "1.1.$it" }, releaseHistory.takeLast(18).map { it.version })
        val versions = releaseHistory.map { it.version.split('.').map(String::toInt) }
        assertTrue(versions.all { it.size == 3 })
        assertTrue(versions.zipWithNext().all { (a,b) -> a.zip(b).firstOrNull { it.first != it.second }?.let { it.first > it.second } == true })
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
