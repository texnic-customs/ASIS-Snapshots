package music.tune.android

import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

class DjEdgesTest {
    private val source = Track("21","Source",duration=180_000)
    private val next = Track("22","Next",duration=170_000)
    private val full = FadeWindow(165_000L,180_000L,0L,15_000L)

    @Test fun realPcmWindowFindsMusicDespiteSilenceAndAnIsolatedClick() {
        val rate = 16000
        val decoder = StreamingAudioAnalyzer(2,rate)
        repeat(22*rate) { i ->
            val t = i.toDouble()/rate
            val sample = when {
                i == 100 -> .95f
                t < 2.0 || t >= 19.0 -> 0f
                else -> (.34 * sin(2 * PI * t * 170.0)).toFloat()
            }
            decoder.pushSample(sample)
            decoder.pushSample(sample)
        }
        val head = decoder.edge(true,170_000)!!
        val tail = decoder.edge(false,180_000)!!
        assertTrue(head.trimMs in 1_850..2_025)
        assertTrue(tail.trimMs in 2_850..3_025)
        assertTrue(head.activeRatio > .97f)
        assertTrue(head.rmsDb in -16f..-9f)
        assertNotNull(head.profile)
        val window = djCues(full,tail,head)!!
        assertEquals(180_000L-tail.trimMs, window.end)
        assertEquals(head.trimMs, window.incomingStart)
        assertEquals(15_000L, window.end-window.start)
        assertEquals(15_000L, window.incomingEnd-window.incomingStart)
    }

    @Test fun absenceOfEvidenceAndEvidenceOfSilenceAreDifferent() {
        assertNull(measureDjEdge(FloatArray(10),true,180_000,null))
        val silent = measureDjEdge(FloatArray(880),true,180_000,null)!!
        assertNull(djCues(full,null,silent))
        assertNull(djCues(full,silent,null))
        assertEquals(full,djCues(full,null,null))
        val sparse = silent.copy(activeRatio=.42f)
        val safe = djCues(full,null,sparse)!!
        assertEquals(5000L,safe.end-safe.start)
    }

    @Test fun unknownTracksUseFullOverlapWhileShortSongsAndConflictsUseLess() {
        assertEquals(full,smartDjWindow(source,next,full,null,null))
        val conflict = smartDjWindow(source.copy(waveBpm=80f),next.copy(waveBpm=120f),full,null,null)
        assertTrue(conflict.end-conflict.start in 4500L..6500L)
        val short = fadeWindow(source,next.copy(duration=24_000L),180_000,15,false)!!
        assertEquals(8_000L,short.end-short.start)
        assertNull(fadeWindow(source,next.copy(duration=9000L),180_000,15,false))
    }

    @Test fun edgeProfilesOutweighGlobalHintsForPairScore() {
        assertNull(djMatch(source,next,null,null))
        val left = AudioProfile(.9f,.8f,.3f,120f,.8f,AudioMood.ACTIVE)
        val right = left.copy(tempo=87f, energy=.1f, bass=.1f)
        val global = next.copy(waveBpm=120f,waveEnergy=.9f)
        assertTrue(djMatch(source,global,left,left)!! > djMatch(source,global,left,right)!!)
    }
}
