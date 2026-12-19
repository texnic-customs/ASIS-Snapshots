package music.tune.android

import org.junit.Assert.*
import org.junit.Test

class PreviousPressTest {
    @Test fun timingAndTriples() {
        for (gap in listOf(599L,600L,601L)) {
            val p = PreviousPress()
            assertTrue(p.restart(true,0,"a"))
            assertEquals(gap > 600,p.restart(true,gap,"a"))
            assertEquals(gap <= 600,p.restart(true,gap+25,"a"))
        }
    }

    @Test fun resetSourceAndDisable() {
        val p = PreviousPress()
        assertTrue(p.restart(true,1,"a"))
        assertTrue(p.restart(true,2,"b"))
        p.reset()
        assertTrue(p.restart(true,3,"b"))
        assertFalse(p.restart(false,4,"b"))
        assertTrue(p.restart(true,5,"b"))
    }
}
