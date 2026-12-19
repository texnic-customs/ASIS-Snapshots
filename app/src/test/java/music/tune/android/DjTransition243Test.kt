package music.tune.android

import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

class DjTransition243Test {
    private val a = Track("a","One",duration = 180000)
    private val b = Track("b","Two",duration = 180000)
    private val profile = AudioProfile(.75f,.6f,.6f,120f,.8f,AudioMood.ACTIVE,.05f)
    private fun edge(period: Double, voice: Float = .05f) =
        DjEdge(profile.copy(vocal=voice),0,.9f,-14f,180000,DjGrid(period,100.0,.8))

    @Test fun liveBeatInMiddleOfSongAndDoubleTimeUseOneSpeed() {
        val live = DjGrid(500.0,100.0,.9)
        val q = quickDjCues(a,b,90000,null,edge(250.0),live,profile)
        assertEquals(1f,requireNotNull(q.timing).speed,0f)
        assertEquals(1000L,q.spanMs)
        assertEquals(DjEffect.BASS_SWAP,q.effect)
        assertNull(quickDjCues(a,b,90000,null,edge(250.0),live.copy(confidence=.05)).timing)
        assertNull(quickDjCues(a,b,90000,null,edge(425.0),live).timing)
        assertNull(quickDjCues(a,b,90000,null,null,live).timing)
    }

    @Test fun closeTemposMatchOnShortMixWithoutStretchingVocals() {
        val base = FadeWindow(170000,179000,0,9000)
        val match = timeDjMix(base,edge(500.0),edge(510.0),true)
        val plan = requireNotNull(match.mixPlan)
        assertEquals(500f/510,plan.speed,.0001f)
        assertEquals(0.0,plan.phaseError(match.start,match.incomingStart),.51)
        assertNull(timeDjMix(base,edge(500.0,.9f),edge(510.0),true).mixPlan)
        assertEquals(DjEffect.CLEAN,quickDjCues(a,b,0,edge(500.0,.9f),edge(510.0,.95f)).effect)
    }

    @Test fun unreliableAutomaticGridsStayAtOriginalSpeed() {
        val window = FadeWindow(140000,180000,0,40000)
        val a = edge(500.0)
        val b = edge(508.0)
        assertNull(timeDjMix(window,a,b.copy(grid=DjGrid(508.0,0.0,.2)),true).mixPlan)
        assertNull(timeDjMix(window,a.copy(activeRatio=.25f),b,true).mixPlan)
    }

    @Test fun bassSwitchIsLockedToTheNearestIncomingKick() {
        val plan = DjPlan(500.0,500.0,0.0,100.0,1f,1f,false)
        val window = FadeWindow(178000,179000,0,1000,mixPlan=plan,effect=DjEffect.BASS_SWAP)
        val swap = requireNotNull(window.bassTransfer())
        assertEquals(.6f,swap.centre,.001f)
        assertEquals(0f,swap.at(.35f),0f)
        assertEquals(.5f,swap.at(.6f),.001f)
        assertEquals(1f,swap.at(.85f),0f)
        assertNull(window.copy(mixPlan=null).bassTransfer())
        assertNull(window.copy(effect=DjEffect.CLEAN).bassTransfer())
    }

    @Test fun bassIsHandedOverWithoutLeakingAcrossChannels() {
        fun energy(incoming: Boolean, transfer: Float): Double {
            val filter = DjSweep(48000,2,incoming)
            filter.tune(.5f,transfer)
            var sum = 0.0
            repeat(12000) {
                val y = filter.sample(0,sin(it*2*PI*50/48000).toFloat())
                assertEquals(0f,filter.sample(1,0f),0f)
                sum += y*y
            }
            return sum
        }
        assertTrue(energy(true,0f) < .15*energy(true,1f))
        assertTrue(energy(false,1f) < .15*energy(false,0f))
    }
}
