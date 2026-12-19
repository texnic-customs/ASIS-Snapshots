package music.tune.android

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.*

class WatchRingSpaceTest {
    @Test fun allFourQuadrantsKeepTheSameActionAcrossTheWholeRim() {
        for (dpi in listOf(160,220,240,320,400)) for (side in listOf(320,396,438,480)) {
            val px = (side * 160.0 / dpi).roundToInt() * dpi / 160
            val space = RingSpace(px,px,17,29)
            for (start in listOf(-150,-30,30,150)) for (dir in listOf(-1,1)) {
                for (radius in listOf(.75,.90,.98)) {
                    fun x(a:Int,r:Double) = space.x((17 + px/2.0*(1+r*cos(Math.toRadians(a.toDouble())))).toFloat())
                    fun y(a:Int,r:Double) = space.y((29 + px/2.0*(1+r*sin(Math.toRadians(a.toDouble())))).toFloat())
                    val ring = WatchTouchRing()
                    ring.begin(x(start,radius),y(start,radius),100)
                    assertEquals(0,ring.move(x(start,.75),y(start,.75),110))
                    val target = start + dir*23
                    assertEquals(dir,ring.move(x(target,.90),y(target,.90),190))
                    assertEquals(if (start<0) BezelRole.VOLUME else BezelRole.SEEK,ring.role)
                    assertNull(ring.rotaryRole(200))
                    assertTrue(ring.blocksFallback(200))
                }
            }
        }
    }

    @Test fun systemTakesOverAtOuterEdgeWithoutFallingBackToTheWrongRole() {
        for (side in listOf(-1,1)) {
            val ring = WatchTouchRing()
            val selected = if (side < 0) BezelRole.VOLUME else BezelRole.SEEK
            ring.begin(0.0,side*.98,50)
            ring.finish(75,cancelled=true)
            assertNull(ring.role)
            for (time in listOf(90L,220L,370L,550L)) assertEquals(selected,ring.rotaryRole(time))
            assertNull(ring.rotaryRole(800))
            assertFalse(ring.blocksFallback(800))
            ring.begin(.0,side*.90,850)
            ring.finish(860,true)
            ring.begin(.0,-side*.90,870)
            assertNotEquals(selected,requireNotNull(ring.rotaryRole(880)))
            ring.finish(900,false)
            assertNull(ring.rotaryRole(930))
            assertTrue(ring.blocksFallback(930))
            assertFalse(ring.blocksFallback(1200))
        }
    }

    @Test fun duplicateTicksCancellationAndIdlePhysicalBezel() {
        val ring = WatchTouchRing()
        assertNull(ring.rotaryRole(10))
        assertFalse(ring.blocksFallback(10))
        ring.begin(.0,-.96,50)
        assertEquals(1,ring.move(.42,-.84,100))
        ring.finish(110,true)
        assertNull(ring.rotaryRole(125))
        assertTrue(ring.blocksFallback(125))
        assertEquals(BezelRole.VOLUME,ring.rotaryRole(220))
        ring.reset()
        assertNull(ring.rotaryRole(250))
        assertFalse(ring.blocksFallback(250))
        ring.begin(.0,.9,260)
        ring.cancelSelection()
        ring.finish(290,true)
        assertNull(ring.rotaryRole(320))
        assertTrue(ring.blocksFallback(320))
        ring.begin(.0,-.96,460)
        ring.finish(470,false)
        assertNull(ring.rotaryRole(490))
        assertFalse(ring.blocksFallback(490))
    }

    @Test fun realPixelArcsAcrossDifferentDensitiesAndInsets() {
        for (side in listOf(320,384,396,432,438,454,480,544)) for (dpi in listOf(160,220,240,320,400)) {
            // Converting a measured dial to dp and rounding its layout can lose a pixel.
            val ppd = dpi / 160.0
            val w = ((side/ppd).roundToInt()*ppd).roundToInt()
            val h = w + 16
            val space = RingSpace(w,h)
            fun x(deg:Int) = space.x((w/2.0 + .85 * w/2 * cos(Math.toRadians(deg.toDouble()))).roundToInt().toFloat())
            fun y(deg:Int) = space.y((h/2.0 + .85 * w/2 * sin(Math.toRadians(deg.toDouble()))).roundToInt().toFloat())
            val ring = WatchTouchRing()
            for (start in listOf(-162,-90,-25,25,90,162)) for (dir in listOf(-1,1)) {
                ring.begin(x(start),y(start),0)
                val total = (1..30).sumOf { ring.move(x(start+it*dir),y(start+it*dir),10L*it) }
                assertEquals("$side px $dpi dpi $start / $dir",if(start<0) dir else dir*2,total)
                assertEquals(if(start<0) BezelRole.VOLUME else BezelRole.SEEK,ring.role)
            }
        }
    }

    @Test fun repeatedSmallDriftAndCrossingMidlineDoNotSwitchMode() {
        val r=WatchTouchRing()
        for (side in listOf(-1,1)) {
            r.begin(.63,.2*side,1)
            val total=(1..90).sumOf { i ->
                val radius=.66+.12*sin(i/15.0)
                val a=Math.toRadians((17.6-i)*side)
                r.move(radius*cos(a),radius*sin(a),i*9L)
            }
            assertTrue(r.captured)
            assertEquals(-side,total.sign)
            assertEquals(if(side<0) BezelRole.VOLUME else BezelRole.SEEK,r.role)
        }
    }

    @Test fun nativeAndFingerStreamsCannotDoubleCount() {
        val r=WatchTouchRing()
        r.begin(0.0,-.9,10)
        assertTrue(r.claimRotary())
        assertTrue(r.claimRotary())
        assertEquals(0,r.move(.6,-.65,101))
        assertEquals(BezelRole.VOLUME,r.role)
        r.reset()
        assertFalse(r.claimRotary())
        r.begin(.0,.87,150)
        assertEquals(-1,r.move(.28,.82,180))
        assertFalse(r.claimRotary())
        r.cancelSelection()
        assertFalse(r.claimRotary())
        assertEquals(0,r.move(-.48,.72,200))
    }

    @Test fun interruptedNativeStreamHandsOffOnceWithoutChangingUpperOrLowerRole() {
        for(side in listOf(-1,1)) for(direction in listOf(-1,1)) {
            val ring=WatchTouchRing()
            ring.begin(0.0,side*.86,1)
            assertTrue(ring.claimRotary(50))
            assertTrue(ring.claimRotary(180))
            assertEquals(0,ring.move(.86,0.0,330))
            assertEquals(0,ring.move(.86,0.0,420))
            val a=Math.toRadians(direction*23.0)
            assertEquals(direction,ring.move(.86*cos(a),.86*sin(a),470))
            assertEquals(if(side<0)BezelRole.VOLUME else BezelRole.SEEK,ring.role)
            assertFalse(ring.claimRotary(475))
            assertFalse(ring.claimRotary(50))
            ring.reset()
            assertFalse(ring.claimRotary(480))
        }
    }

    @Test fun movementOnTheLowerArcUpdatesTheRightTrackForWatchAndPhone() {
        val space = RingSpace(438,438)
        for (phone in listOf(false,true)) for (direction in listOf(1,-1)) {
            val r = WatchTouchRing()
            val y = space.y(395f)
            r.begin(space.x(219f-70*direction),y,0L)
            var preview:WatchScrub? = null
            val track = "test-track"
            for (i in 1..14) {
                val ticks = r.move(space.x(219f+(10*i-70)*direction),y,i*22L)
                if (ticks == 0) continue
                assertEquals(BezelRole.SEEK,r.role)
                preview = WatchScrub.turn(preview,phone,track,45_000L,150_000L,ticks.toFloat())
            }
            val action = requireNotNull(preview)
            assertEquals(45_000L - direction * 9_000L, action.positionMs)
            assertTrue(action.matches(phone,track))
            assertFalse(action.matches(!phone,track))
            assertFalse(action.matches(phone,"new-track"))
        }
    }

    @Test fun sensitivityChangesFirstStepWithoutHijackingTapsOrBack() {
        for (s in RingSensitivity.entries) {
            val r=WatchTouchRing()
            r.sensitivity=s
            r.begin(-.98,.12,0)
            assertFalse(r.contentGesture)
            r.begin(.1,-.3,1)
            assertFalse(r.contentGesture)
            r.begin(0.0,-.81,10)
            assertEquals(0,r.move(.04,-.8,20))
            assertFalse(r.captured)
            assertEquals(if(s==RingSensitivity.HIGH) 1 else 0, r.move(.14,-.8,55))
            r.reset()
            r.begin(.0,.78,100)
            assertEquals(0,r.move(.025,.51,110))
            assertNull(r.role)
        }
        assertEquals(RingSensitivity.NORMAL, RingSensitivity.read("unknown"))
    }
}
