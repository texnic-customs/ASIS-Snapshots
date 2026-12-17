package music.tune.android

import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

class DjPhrasesTest {
    private val grid = DjGrid(500.0,0.0,.8)
    private val raw = FadeWindow(32_000L,40_000L,0L,8_000L,dj=true)
    private fun edge(incoming: Boolean, singing: Boolean = false, buildup: Boolean = true): DjEdge {
        val frames = 1600
        val rms = FloatArray(frames) {
            if (!incoming && buildup && it in 1500 until 1520) .02f else .25f
        }
        val low = FloatArray(frames) { if (incoming && it >= 240) .17f else .025f }
        val voice = FloatArray(frames) { if (singing) .22f else .01f }
        val phrase = DjPhrases(0.0,25.0,rms,low,voice, null)
        return DjEdge(null,0,1f,-12f,40_000L,grid,.65f,phrases=phrase)
    }

    @Test fun breakdownAndPickupSelectDropButVocalsDoNot() {
        val drop = phraseMix(raw,edge(false),edge(true),true)
        assertEquals(DjEffect.DROP,drop.effect)
        assertNotNull(drop.mixPlan)
        assertNotEquals(DjEffect.DROP,drop.withVariation(DjEffect.DROP).effect)
        assertEquals(DjEffect.CLEAN,phraseMix(raw,edge(false,true),edge(true,true),true).effect)
        assertNotEquals(DjEffect.DROP,phraseMix(raw,edge(false,buildup=false),edge(true),true).effect)
        val offGrid = phraseMix(raw,edge(false),edge(true).copy(grid=null),true)
        assertEquals(DjEffect.CLEAN,offGrid.effect)
        assertNull(offGrid.mixPlan)
    }

    @Test fun noVocalCutEvenOnIsolatedWord() {
        val signal = FloatArray(1600) { .3f }
        val bass = FloatArray(1600) { .08f }
        val voice = FloatArray(1600) { if (it in 29..42) .28f else 0f }
        val input = DjPhrases(0.0,25.0,signal,bass,voice,null)
        assertEquals(listOf(0L),input.cutPoints(0,grid,8000,true))
        val instrumental = DjPhrases(0.0,25.0,signal,bass,FloatArray(1600),null)
        assertTrue(instrumental.cutPoints(0,grid,8000,true).contains(2000L))
        assertTrue(instrumental.cutPoints(40_000,grid,8000,false).contains(38_000L))
    }

    @Test fun noteClassChangesAcrossSemitoneAndRepeatsAtOctave() {
        fun histogram(hz: Double): FloatArray {
            val pitch = DjPitch(44_100)
            repeat(44_100 * 5) { pitch.push((.35 * sin(2 * PI * it * hz/44_100)).toFloat()) }
            return requireNotNull(pitch.finish())
        }
        assertEquals(histogram(110.0).indexOfMax(),histogram(220.0).indexOfMax())
        assertNotEquals(histogram(110.0).indexOfMax(),histogram(116.54).indexOfMax())
        assertNull(DjPitch(48_000).finish())
    }
    private fun FloatArray.indexOfMax() = indices.maxBy { this[it] }

    @Test fun sampleFingerprintRecoversFractionalMillisecondOverlap() {
        val hz = 44_100
        val x = DjPolarity(hz)
        val y = DjPolarity(hz)
        val other = DjPolarity(hz)
        val rng = kotlin.random.Random(2)
        val overlap = 2*hz+37
        repeat(10*hz) { i ->
            val sample = rng.nextFloat()-.5f
            x.push(sample)
            if (i >= 10*hz-overlap) y.push(.72f*sample)
            other.push(rng.nextFloat()-.5f)
        }
        assertEquals(overlap,x.match(y,2000))
        assertNull(x.match(other,2000))
    }

    @Test fun authoredMixPreservesLengthAttackAndChannelsAndTransfersTail() {
        val seam = DjSeam(8000,2,40_000)
        val frames = 2000
        fun buffer() = ByteBuffer.allocate(4*frames)
        val old = buffer()
        repeat(frames) { old.putShort(if (it % 2 == 0) 20000 else -20000); old.putShort(0) }
        old.flip()
        val out = buffer()
        seam.process(39_750_000L,old,out)
        assertArrayEquals(old.array(),out.array())
        val fresh = buffer()
        fresh.putShort(0,31000)
        val next = buffer()
        seam.process(0,fresh,next)
        assertEquals(fresh.capacity(),next.position())
        assertTrue(abs(next.getShort(0)-31000) < 10)
        assertTrue((1..1000).any { abs(next.getShort(4*it).toInt())>25 })
        for (i in 0 until frames) {
            assertEquals(0,next.getShort(4*i+2).toInt())
            if (i >= 1280) assertEquals(0,next.getShort(4*i).toInt())
        }
    }

    @Test fun boundedGainsAndDistinctTransitions() {
        val match = DjLevelMatch(.5f,.5f,.85f,.42f)
        assertEquals(0f,match.balance(0f),0f)
        assertEquals(1f,match.balance(1f),0f)
        assertTrue(match.balance(.5f)>.5f)
        assertTrue(match.scale(.70f,.70f) < match.copy(correlation=0f).scale(.70f,.70f))
        for (style in DjEffect.entries) {
            var last = 0f
            for (step in 0..1000) {
                val p = djFaderPhase(step/1000f,true,style)
                assertTrue(p in last..1f)
                last = p
            }
            assertEquals(1f,last,.00001f)
        }
        for (style in TAIL_EFFECTS) {
            val tail = DjTail(44100,2,500.0,8000L,style)
            repeat(44100*8) { i ->
                if (i % 32 == 0) tail.tune(i / 352800f)
                assertTrue(abs(tail.sample(0,sin(i*.2).toFloat())) <= 1.00001f)
                assertEquals(0f,tail.sample(1,0f),0f)
            }
        }
    }
}
