package music.tune.android

import org.junit.Assert.*
import org.junit.Test

class WatchBezelTest {
    @Test fun eachDetentBuildsOnThePreviewUntilTheFinalSeekIsSent() {
        val first = WatchScrub.turn(null,false,"one",10_000,180_000,1f)
        val second = WatchScrub.turn(first,false,"one",10_080,180_000,1f)
        val third = WatchScrub.turn(second,false,"one",10_180,180_000,-1f)
        assertEquals(13_000L,first!!.positionMs)
        assertEquals(16_000L,second!!.positionMs)
        assertEquals(13_000L,third!!.positionMs)
        assertEquals(19_000L,WatchScrub.turn(third,false,"one",10_200,180_000,2f)!!.positionMs)
    }

    @Test fun trackOrPlayerChangeCannotApplyTheStalePosition() {
        val old = WatchScrub(true,"one",150_000L)
        assertTrue(old.matches(true,"one"))
        assertFalse(old.matches(true,"two"))
        assertFalse(old.matches(false,"one"))
        assertFalse(old.matches(true,null))
        assertEquals(5_000L,WatchScrub.turn(old,true,"two",2_000,180_000,1f)!!.positionMs)
        assertEquals(6_000L,WatchScrub.turn(old,false,"one",9_000,180_000,-1f)!!.positionMs)
    }

    @Test fun noisyOrInactiveEventsCannotStartASeek() {
        for (delta in listOf(Float.NaN,Float.POSITIVE_INFINITY,Float.NEGATIVE_INFINITY,0f,-.0001f))
            assertNull(WatchScrub.turn(null,false,"song",7_000,120_000,delta))
        for (duration in listOf(Long.MIN_VALUE,-1L,0L))
            assertNull(WatchScrub.turn(null,true,"song",7_000,duration,1f))
        for (id in listOf(null,""," "))
            assertNull(WatchScrub.turn(null,true,id,7_000,120_000,1f))
    }

    @Test fun aFastTurnStaysWithinThisTrackAndCapsSingleEventDistance() {
        assertEquals(0L,WatchScrub.turn(null,false,"track",200,180_000,-1f)!!.positionMs)
        assertEquals(179_999L,WatchScrub.turn(null,false,"track",179_000,180_000,3f)!!.positionMs)
        assertEquals(0L,WatchScrub.turn(null,true,"track",0,1,1f)!!.positionMs)
        assertEquals(12_000L,WatchScrub.turn(null,true,"track",0,180_000,Float.MAX_VALUE)!!.positionMs)
        assertEquals(Long.MAX_VALUE-1,WatchScrub.turn(null,true,"track",Long.MAX_VALUE,Long.MAX_VALUE,1f)!!.positionMs)
    }

    @Test fun ribbonByDefaultAndSavedStylesSurviveUpgrades() {
        assertEquals(WatchSkin.RIBBON,WatchSkin.read(null))
        assertEquals(WatchSkin.RIBBON,WatchSkin.read("missing"))
        assertEquals(WatchSkin.COMET,WatchSkin.read("COMET"))
        assertEquals(WatchSkin.CONTOUR,WatchSkin.read("CONTOUR"))
        assertEquals(WatchSkin.PULSE,WatchSkin.read("PULSE"))
        for (skin in WatchSkin.entries) assertEquals(skin,WatchSkin.read(skin.name))
    }
}
