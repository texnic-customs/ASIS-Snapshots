package music.tune.android

import org.junit.Assert.*
import org.junit.Test

class WatchTileTest {
    private val controls = TileButtons("frame","owner/watch","song",true,false)

    @Test fun emptyPlaybackStillOffersModeAndOnlyMode() {
        val empty = TileButtons("e","owner/phone","",false,false)
        assertEquals("mode",empty.command("e/mode","owner/phone")!!.action)
        assertNull(empty.command("e/mode","owner/watch"))
        assertNull(empty.command("e/next","owner/phone"))
    }
    @Test fun likesBindToTheVisibleTrackAndState() {
        val cmd = controls.command("frame/like","owner/watch")!!
        assertEquals("like",cmd.action)
        assertFalse(cmd.state)
        assertTrue(tileActionCurrent(cmd.action,cmd.track,"song",cmd.state,true,false))
        assertFalse(tileActionCurrent(cmd.action,cmd.track,"changed",cmd.state,true,false))
        assertFalse(tileActionCurrent(cmd.action,cmd.track,"song",cmd.state,true,true))
        assertTrue(tileActionCurrent("like","song","song",true,false,true))
    }
    @Test fun staleButtonsCannotSwitchPlayerOrAccount() {
        for (op in listOf("like","previous","next","toggle","mode")) {
            assertNull(controls.command("old/$op","owner/watch"))
            assertNull(controls.command("frame/$op","owner/phone"))
            assertNull(controls.command("frame/$op","other/watch"))
            assertNotNull(controls.command("frame/$op","owner/watch"))
        }
        assertNull(controls.command("frame/wave","owner/watch"))
        assertNull(controls.command("","owner/watch"))
    }
    @Test fun transportChecksTheRenderedTrackAndPlaybackState() {
        val cmd = controls.command("frame/toggle","owner/watch")!!
        assertTrue(cmd.state)
        assertFalse(tileActionCurrent("toggle","song","song",cmd.state,false,false))
        assertTrue(tileActionCurrent("toggle","song","song",cmd.state,true,false))
        for (op in listOf("next","previous")) {
            assertTrue(tileActionCurrent(op,"song","song",false,true,false))
            assertFalse(tileActionCurrent(op,"song","changed",true,true,false))
        }
        assertFalse(tileActionCurrent("like","","",true,true,true))
        assertFalse(tileActionCurrent("wave","song","song",true,true,true))
    }
}
