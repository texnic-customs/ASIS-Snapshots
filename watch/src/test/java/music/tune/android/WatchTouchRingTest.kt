package music.tune.android

import kotlin.math.*
import org.junit.Assert.*
import org.junit.Test

class WatchTouchRingTest {
    private val ring = WatchTouchRing()
    private fun begin(deg:Int) = ring.begin(.86*cos(Math.toRadians(deg.toDouble())),.86*sin(Math.toRadians(deg.toDouble())),1)
    private fun drag(deg:Int) = ring.move(.86*cos(Math.toRadians(deg.toDouble())),.86*sin(Math.toRadians(deg.toDouble())),41)

    @Test fun independentRolePreferences() {
        assertNotEquals(BezelRole.TILE,BezelRole.PLAYER)
        assertEquals(BezelRole.SEEK,BezelRole.read(null,false))
        assertEquals(BezelRole.VOLUME,BezelRole.read("old",true))
        assertEquals(BezelRole.SEEK,BezelRole.read("SEEK",true))
        assertEquals(BezelRole.VOLUME,BezelRole.read("VOLUME",false))
    }
    @Test fun upperArcKeepsVolumeAfterCrossingTheEquator() {
        begin(-25)
        assertEquals(1,drag(-4))
        assertEquals(1,drag(17))
        assertEquals(BezelRole.VOLUME,ring.role)
        assertEquals(-1,drag(-8))
    }
    @Test fun lowerArcScrubsBothWaysThroughTheAngleBoundary() {
        begin(160)
        assertEquals(1,drag(178))
        assertEquals(1,drag(-166))
        assertEquals(BezelRole.SEEK,ring.role)
        assertEquals(-2,drag(155))
        assertTrue(ring.captured)
    }
    @Test fun controlsAndBackGestureCannotArmTheRing() {
        ring.begin(.3,-.4,1)
        assertNull(ring.role)
        ring.begin(-.89,.1,1)
        assertNull(ring.role)
        assertEquals(0,drag(160))
        begin(90)
        assertEquals(0,ring.move(.08,.1,12))
        assertEquals(0,drag(120))
        assertFalse(ring.captured)
    }
    @Test fun upperLeftIsVolumeAndRotatingBackReducesIt() {
        begin(-153)
        assertEquals(-1,drag(-174))
        assertEquals(-1,drag(164))
        assertEquals(BezelRole.VOLUME,ring.role)
        assertEquals(1,drag(-172))
    }
    @Test fun smallMovementsDoNotStealTapsAndCancelledGesturesCannotResume() {
        begin(-90)
        for(i in -95..-85) assertEquals(0,drag(i))
        assertFalse(ring.captured)
        assertEquals(1,drag(-68))
        ring.reset()
        assertFalse(ring.captured)
        assertNull(ring.role)
        assertEquals(0,drag(-38))
    }
    @Test fun jumpsAndStalledTouchesAreIgnored() {
        begin(70)
        assertEquals(0,drag(-70))
        assertNull(ring.role)
        begin(90)
        assertEquals(0,ring.move(-.61,.61,770))
        assertNull(ring.role)
    }
}
