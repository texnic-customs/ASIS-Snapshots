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
    @Test fun quickSwipeNearRimCannotBecomeWindowDismissal() {
        for (height in listOf(45.0,395.0)) {
            val y = (height-219)/219
            ring.begin((150.0-219)/219,y,0)
            assertTrue(ring.contentGesture)
            val ticks=(1..30).sumOf { ring.move((150.0+it*5-219)/219,y,it*10L) }
            assertEquals(if(height<219) 2 else -3, ticks)
            assertTrue(ring.captured && ring.contentGesture)
            ring.reset()
            assertFalse(ring.contentGesture)
        }
        // A radial motion is a normal scroll, never half a window gesture.
        ring.begin(0.0,-.8,1)
        ring.move(.05,-.2,12)
        assertTrue(ring.contentGesture)
        assertFalse(ring.captured)
        ring.cancelSelection()
        assertTrue(ring.contentGesture && ring.captured)
        assertNull(ring.role)
        for (x in listOf(-.95, -.30, .30)) {
            ring.begin(x,.06,1)
            assertFalse(ring.contentGesture)
        }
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
        assertEquals(BezelRole.SEEK, ring.role)
        assertEquals(1, ring.move(-.78,.4,820))
    }

    @Test fun ambiguousStartNeverStealsButtonOrScroll() {
        for (y in listOf(0.0, .02, -.02, Double.NaN)) {
            ring.begin(.88,y,10)
            assertNull(ring.role)
        }
    }

    @Test fun repeatedSlowArcsKeepInitialRoleAndDirection() {
        for (start in listOf(-90,90)) for (sign in listOf(-1,1)) repeat(10) {
            begin(start)
            val ticks=(1..115).sumOf { drag(start+it*sign) }
            assertEquals(if(start<0) BezelRole.VOLUME else BezelRole.SEEK,ring.role)
            assertEquals(sign * (if(start<0) 6 else 8), ticks)
            ring.reset()
        }
    }

    @Test fun shortContinuousFirstStrokeAtBothEdgesAndDensities() {
        for (size in listOf(396,438,480)) for (dpi in listOf(220,320)) {
            val px = (size * 160.0 / dpi).roundToInt() * dpi / 160
            val bounds = RingSpace(px,px)
            for (side in listOf(-1,1)) for (direction in listOf(-1,1)) repeat(20) { i ->
                val a = side * (30.0 + 6.0*i)
                val radius = listOf(.75,.90,.98)[i%3]
                fun x(degrees:Double) = bounds.x((px*.5*(1+radius*cos(Math.toRadians(degrees)))).roundToInt().toFloat())
                fun y(degrees:Double) = bounds.y((px*.5*(1+radius*sin(Math.toRadians(degrees)))).roundToInt().toFloat())
                ring.begin(x(a),y(a),0)
                val total = (1..5).sumOf { j ->
                    val b = a + j*direction*(if(side<0) 2.1 else 1.65)
                    ring.move(x(b),y(b),j*16L)
                }
                assertEquals(direction,total)
                assertEquals(if (side<0) BezelRole.VOLUME else BezelRole.SEEK,ring.role)
                assertNull(ring.rotaryRole(82))
                assertTrue(ring.blocksFallback(82))
                ring.finish(84,false)
            }
        }
    }

    @Test fun isolatedJitterDoesNotBecomeACommandAndHeldStartIsNotLost() {
        begin(-90)
        assertEquals(0,drag(-80))
        begin(-90)
        assertEquals(1,ring.move(.27,-.82,900))
        assertEquals(BezelRole.VOLUME,ring.role)
    }
}
