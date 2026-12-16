package music.tune.android

import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.PI
import org.junit.Assert.*
import org.junit.Test

class DjTimingTest {
    private val base = FadeWindow(140_000,180_000,0,40_000)
    private val synth = AudioProfile(.7f,.55f,.6f,120f,.7f,AudioMood.ACTIVE,.1f)
    private fun edge(bpm: Double, phase: Double = 0.0, voice: Float = .1f) =
        DjEdge(synth.copy(tempo=bpm.toFloat(),vocal=voice),0L,1f,-13f,180_000L,
            DjGrid(60_000.0/bpm,phase,.84),.56f)
    private fun grid(bpm: Double, offset: Double, origin: Double, step: Double = 25.0): DjGrid {
        val period = 60000.0 / bpm
        val rms = FloatArray(1800) { i ->
            val tick = (origin + i * step - offset + period) % period
            if (tick < step) .9f else if (tick < step*2) .5f else .1f
        }
        return requireNotNull(detectDjGrid(rms,null,step,origin))
    }

    @Test fun fractionalPulseNotRoundedToNearestFrame() {
        for (bpm in listOf(87.6, 95.0, 119.0, 120.0, 127.5, 152.0)) {
            val g = grid(bpm,175.0,135_000.0,1102 * 1000.0/44100)
            assertEquals(bpm,g.bpm.toDouble(),.1)
            // The outgoing grid is local to the last 45 s, not the song's first beat.
            val period = 60_000.0/bpm
            for (at in listOf(136_000, 157_000, 179_000)) {
                val beat = 175.0 + kotlin.math.round((at-175.0)/period) * period
                val cycles = (beat-g.phaseMs)/g.beatMs
                val errorMs = abs(cycles - kotlin.math.round(cycles)) * g.beatMs
                assertTrue("At $bpm BPM and $at ms off by $errorMs ms",errorMs < 32)
            }
        }
        assertNull(detectDjGrid(FloatArray(1800){ .3f },null,25.0,0.0))
        assertNull(detectDjGrid(FloatArray(1800){ if (it%20==0 && it<800) .8f else .02f },null,25.0,0.0))
    }

    @Test fun compatibleMaterialBlendsInFourBarPhrasesAndMatchesTheBeat() {
        val same = timeDjMix(base,edge(120.0),edge(120.0))
        assertEquals(32_000,same.end-same.start)
        val slow = timeDjMix(base,edge(96.0),edge(96.0))
        assertEquals(40_000,slow.end-slow.start)
        val mixed = timeDjMix(base,edge(120.0,100.0),edge(119.0,235.0))
        val plan = requireNotNull(mixed.mixPlan)
        assertTrue(plan.tailEffect)
        assertEquals(119f/120,plan.speed,.0001f)
        assertTrue(mixed.end-mixed.start in 31_750L..32_250L)
        assertTrue(abs(plan.phaseError(mixed.start,mixed.incomingStart)) <= 1)
        assertTrue(abs(plan.phaseError(mixed.end,mixed.incomingEnd)) <= 1)
        assertTrue(plan.rateAt(mixed.start+100,0,.1f) < plan.speed)
        assertEquals(plan.speed,plan.rateAt(mixed.start+100,0,.7f),0f)
    }

    @Test fun jitterDoesNotAbruptlyChangeTempo() {
        var rate = 1f
        for (next in listOf(.982f,1.018f,.982f,1.018f,.9915f)) {
            val result = slewDjRate(rate,next)
            assertTrue(abs(rate-result) <= .00501f)
            rate = result
        }
        repeat(8) { rate = slewDjRate(rate,1f) }
        assertEquals(1f,rate,.00001f)
    }

    @Test fun insufficientRunwayLeavesTheOriginalPlaying() {
        assertTrue(readyForMix(35_000,12_000,4_000,1f))
        assertFalse(readyForMix(35_000,12_000,200,1f))
        assertFalse(readyForMix(35_000,100,4_000,1f))
        assertFalse(readyForMix(80,80,4_000,1f))
        assertTrue(readyForMix(450,450,4_000,1f))
        assertFalse(readyForMix(450,450,4_000,2f))
    }

    @Test fun noFadeUntilNewAudioMovesAndNoDipAtTheEnd() {
        for (dj in listOf(false, true)) {
            assertEquals(0f, mixProgress(0, 900, 500, 1f, 0f, true, dj), .0001f)
            assertEquals(.3f, mixProgress(400, 200, 500, 1f, .3f, false, dj), .0001f)
            assertEquals(1f, mixProgress(400, 0, 1500, 1f, .3f, true, dj), .0001f)
            assertEquals(.8f, mixProgress(100, 800, 1500, 1f, .8f, true, dj), .0001f)
        }
    }

    @Test fun stalledDecoderDoesNotDrainTheOtherFaderOnTheWallClock() {
        val midway = djProgress(16_000,16_000,1f,0f,true)
        assertEquals(.5f,midway,.0001f)
        assertEquals(midway,djProgress(16_000,10_000,1f,midway,false),0f)
        assertEquals(midway,djProgress(15_900,16_100,1f,midway,true),0f)
        assertEquals(1f,djProgress(20_000,0,1f,midway,true),0f)
    }

    @Test fun weakOrClashingPassagesDoNotReceiveLongEffects() {
        val steady = edge(120.0)
        val vocal = edge(120.0,voice=.82f)
        for (w in listOf(timeDjMix(base,null,null), timeDjMix(base,vocal,vocal),
                timeDjMix(base,steady,edge(88.0)),timeDjMix(base,steady,edge(117.0)))) {
            assertTrue(w.end-w.start <= 12_000)
            assertNull(w.mixPlan)
        }
        assertFalse(timeDjMix(base,vocal,steady).mixPlan?.tailEffect == true)
        val manual = base.copy(start=165_000L, incomingEnd=15_000L)
        assertEquals(manual,timeDjMix(manual,steady,steady))
        assertEquals(1f,requireNotNull(timeDjMix(base,steady,steady).mixPlan).mixScale(.707f,.707f),0f)
        val hot = steady.copy(peak=1f)
        val guard = requireNotNull(timeDjMix(base,hot,hot).mixPlan)
        assertTrue(guard.mixScale(.707f,.707f) * 1.414f <= 1.00001f)
    }

    @Test fun differentTemposCanShareAMiddleBeatAtNormalSpeed() {
        val base = FadeWindow(172_821,179_500,165,6844)
        val out = edge(180.0,90.0)
        val incoming = edge(168.1,20.0)
        val result = timeDjMix(base,out,incoming,true)
        assertNull(result.mixPlan)
        assertTrue(result.start > base.start && result.end == base.end)
        val span = result.end-result.start
        assertEquals(span,result.incomingEnd-result.incomingStart)
        val a = requireNotNull(out.grid)
        val b = requireNotNull(incoming.grid)
        val hits = (0..50).map { it*b.beatMs+b.phaseMs-result.incomingStart }
        assertTrue(hits.any { hit ->
            val elapsed = result.start + hit - a.phaseMs
            hit/span in .39..0.61 && abs(elapsed - kotlin.math.round(elapsed/a.beatMs)*a.beatMs) < .51
        })
    }

    @Test fun shorterAutomaticMixRespectsTheGridAndBothCutPoints() {
        val short = FadeWindow(171_100,179_500,380,8_780)
        for ((bpm,target) in listOf(120.0 to 119.0,120.0 to 121.0,90.0 to 180.0)) {
            val a=edge(bpm,110.0)
            val b=edge(target,230.0)
            val aligned=timeDjMix(short,a,b,true)
            assertTrue(aligned.start >= short.start && aligned.end == short.end)
            assertTrue(aligned.incomingStart == short.incomingStart && aligned.incomingEnd <= short.incomingEnd)
            val plan=requireNotNull(aligned.mixPlan)
            assertFalse(plan.tailEffect)
            assertTrue(abs(plan.phaseError(aligned.start,aligned.incomingStart)) <= .51)
            assertEquals(short,timeDjMix(short,a,b))
        }
        val stable = edge(120.0)
        val vocal = timeDjMix(short,stable,edge(120.0,voice=.85f),true)
        assertNull(vocal.mixPlan)
        assertEquals(short.incomingStart,vocal.incomingStart)
        assertTrue(vocal.start >= short.start && vocal.incomingEnd <= short.incomingEnd)
        for (unsafe in listOf(edge(90.0),stable.copy(grid=null),
            stable.copy(activeRatio=.40f),stable.copy(audibleMs=1_200))) {
            assertEquals(short,timeDjMix(short,stable,unsafe,true))
        }
    }

    @Test fun limitsHoldForDifferentTemposDurationsAndTrimPoints() {
        for (length in listOf(16_000L,32_000L,46_000L,78_000L,90_000L,160_000L)) {
            val song = Track("101","Test",duration=length)
            val budget = fadeWindow(song,song.copy(id="201"),length,DJ_AUTO_SECONDS,false)!!
            for (tempo in 85..175 step 5) for (delta in -4..4) {
                val a = edge(tempo.toDouble(),125.0).copy(durationMs=length,trimMs=450)
                val b = edge(tempo.toDouble()+delta,375.0).copy(durationMs=length,trimMs=600)
                val cues = djCues(budget,a,b)!!
                val plan = timeDjMix(cues,a,b)
                assertTrue(plan.start >= cues.start && plan.end <= cues.end)
                assertTrue(plan.incomingStart >= cues.incomingStart && plan.incomingEnd <= cues.incomingEnd)
                assertTrue(plan.end-plan.start in 1L..minOf(length/3L,40000L))
            }
        }
    }

    @Test fun tailProcessorHasNoCrosstalkOrAttackAndSlowsOnlyAtExit() {
        val rate = 8000
        val tail = DjTail(rate,2,500.0,16_000L)
        var prev = 0f
        var hits = 0
        for (i in 0 until rate * 16) {
            val x = sin(2*PI*200*i/rate).toFloat()
            if (i%32 == 0) tail.tune(i / (16f * rate))
            val y = tail.sample(0,x)
            assertEquals(0f,tail.sample(1,0f),0f)
            if (i<rate*10) assertEquals(x,y,1e-6f)
            if (i>=rate*15 && prev <= 0f && y>0f) hits++
            assertTrue(y.isFinite() && abs(y) <= 1.00001f)
            prev=y
        }
        assertTrue("Expected a slight slowdown, got $hits cycles",hits in 191..198)
    }
}
