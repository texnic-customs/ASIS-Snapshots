package music.tune.android

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.log10
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

@OptIn(UnstableApi::class)
class SqMixTest {
    @Test fun channelLevelsUseTenthsOfADecibelWithoutFoldingStereo() {
        for (left in -120..0) {
            val right = -120 - left
            val mix = SqMix(leftLevel = left, rightLevel = right)
            assertTrue(mix.active)
            assertFalse(mix.calibration)
            assertEquals(mix, SqMix.decode(mix.encode()))
            val mixer = SqMixer(48000, mix)
            val frame = floatArrayOf(.875f, -.5f)
            mixer.process(frame)
            assertEquals(left / 10f, 20f * log10(frame[0] / .875f), .0001f)
            assertEquals(right / 10f, 20f * log10(frame[1] / -.5f), .0001f)
            frame[0] = 0f
            mixer.process(frame)
            assertEquals(0f, frame[0], 0f)
        }
        assertEquals("L −0,1 дБ · R 0,0 дБ", SqMix(leftLevel = -1).levelsText())
    }

    @Test fun levelProfilePreservesPositionAndRejectsBadValues() {
        val mix = SqMix(delay = -69, invertRight = true, leftLevel = -1, rightLevel = -120)
        for (pos in listOf(null, 0, 1, 500, 846, 1000, 1500, 2000)) {
            val setting = mix.at(pos)
            assertEquals(setting, SqMix.decode(setting.encode()))
            assertEquals(mix, setting.at(null))
        }
        assertEquals(SqMix(SqPoint.LC, -12, true), SqMix.decode("v2:LC,-12,1"))
        assertEquals(SqMix(delay = 15).at(877), SqMix.decode("v3:877,15,0"))
        for (bad in listOf("v4:-,0,0,-1","v4:0,0,1,-121,0","v4:0,0,1,0,1",
                "v4:2001,0,0,0,0","v4:1,-1001,1,-1,-1","v4:-,0,0,,-1")) {
            assertNull(SqMix.decode(bad))
        }
    }

    @Test fun levelsFollowTheSceneAndPreserveDelayAndPolarity() {
        val stage = SqMix(delay = 500, invertRight = true).at(790)
        val mixer = SqMixer(48000, stage.copy(leftLevel = -60, rightLevel = -120))
        repeat(300) { i ->
            val frame = floatArrayOf(if (i == 0) 1f else 0f, 0f)
            mixer.process(frame)
            assertEquals(if (i == 0) .5f * stage.gainL * .5011872f else 0f, frame[0], .000001f)
            assertEquals(if (i == 240) -.5f * stage.gainR * .25118864f else 0f, frame[1], .000001f)
        }
    }

    @Test fun retargetingLevelsLeavesTheOtherChannelAndDelayRampIntact() {
        val mixer = SqMixer(48000)
        val reference = SqMixer(48000)
        val next = SqMix(delay = 500)
        var previous = 1f
        reference.configure(next)
        repeat(30) { k ->
            mixer.configure(next.copy(leftLevel = if (k % 2 == 0) -120 else 0))
            repeat(90) {
                val frame = floatArrayOf(1f, if (it % 2 == 0) 1f else -.5f)
                val expected = frame.copyOf()
                reference.process(expected)
                mixer.process(frame)
                assertEquals(expected[1], frame[1], 0f)
                assertTrue(abs(previous - frame[0]) < .001f)
                previous = frame[0]
            }
        }
    }

    @Test fun stereoLevelsKeepUserProcessingBeforeTheOutputTrim() {
        fun render(mix: SqMix): IntArray {
            SqScene.mix = mix
            val processor = SoundProcessor { PcmTuning(preamp = .5f, gains = listOf(2f)) }
            processor.configure(AudioFormat(48000, 2, C.ENCODING_PCM_16BIT))
            processor.flush()
            val input = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder())
            input.putShort(12000)
            input.putShort(-8000)
            input.flip()
            processor.queueInput(input)
            val output = processor.output
            val values = intArrayOf(output.short.toInt(), output.short.toInt())
            processor.reset()
            return values
        }
        try {
            val baseline = render(SqMix())
            val adjusted = render(SqMix(leftLevel = -60))
            assertTrue(baseline[0] in 1..5999)
            assertEquals(baseline[0] * .5011872f, adjusted[0].toFloat(), 1f)
            assertEquals(baseline[1], adjusted[1])
        } finally { SqScene.mix = SqMix() }
    }

    @Test fun rapidChangesDoNotJumpToAnUnreachedTarget() {
        val mixer=SqMixer(48000,SqMix(SqPoint.L))
        val frame=floatArrayOf(1f,1f)
        var previous=0f
        repeat(24) { k ->
            mixer.configure(SqMix().at(if(k%2==0) 2000 else 1))
            repeat(90) {
                frame.fill(1f)
                mixer.process(frame)
                assertTrue(abs(frame[1]-previous)<.001f)
                previous=frame[1]
            }
        }
    }

    @Test fun everyScenePositionIsContinuousAndRoundTrips() {
        val seed=SqMix(delay=-1,invertRight=true)
        var previous=seed.at(0)
        for(i in 0..2000) {
            val m=seed.at(i)
            assertEquals(i,m.position)
            assertEquals(m,SqMix.decode(m.encode()))
            assertEquals(1f,m.gainL*m.gainL+m.gainR*m.gainR,0.000005f)
            assertTrue(m.gainR>=previous.gainR && m.gainL<=previous.gainL)
            assertTrue(abs(m.gainR-previous.gainR)<.002f && abs(m.gainL-previous.gainL)<.002f)
            if(i%500==0)assertEquals(SqPoint.entries[i/500],m.point)
            previous=m
        }
        assertEquals(seed,previous.at(null))
        assertNull(SqMix.decode("v3:2001,1000,0"))
        assertNull(SqMix.decode("v3:-1,1,1"))
        val left=seed.at(999)
        val right=seed.at(1001)
        assertTrue(left.gainL>right.gainL)
        val frame=floatArrayOf(1f,1f)
        SqMixer(48000,SqMix().at(999)).process(frame)
        assertEquals(left.gainR,frame[1],0.000001f)
    }

    @Test fun persistentSceneSurvivesPreviewAndBypassesPure() {
        val mix=SqMix(delay=1,invertRight=true,leftLevel=-6,rightLevel=-38).at(1101)
        val device=SqDevice("id","car",1,true,false,SqMix.decode(mix.encode()))
        assertTrue(device.label().contains("L/R"))
        assertEquals("SQ L/R",device.copy(delay=0).label())
        assertEquals(mix,device.effective())
        assertEquals(mix.copy(delay=-1000),device.copy(delay=-1000).effective())
        assertEquals(SqMix(),device.copy(pure=true).effective())
        assertEquals(SqMix(),device.copy(enabled=false).effective())
        assertEquals(SqMix(delay=1),device.copy(scene=null).effective())
        try {
            SqScene.restore(device.effective(),true)
            val preview=SqPreview()
            preview.apply(SqMix(SqPoint.R))
            preview.clear()
            assertEquals(mix,SqScene.mix)
        } finally { SqScene.restore(SqMix(),true) }
    }

    @Test fun referencePositionsUseTheCompetitionChannelDifference() {
        for (point in SqPoint.entries) {
            val frame = floatArrayOf(.5f, .7f)
            SqMixer(44100, SqMix(point)).process(frame)
            val (l,r) = frame
            assertEquals(.36f, l*l + r*r, 1e-6f)
            when (point) {
                SqPoint.L -> assertEquals(0f, r, 0f)
                SqPoint.LC -> assertEquals(7.85f, 20f * log10(l/r), 1e-4f)
                SqPoint.C -> assertEquals(l, r, 0f)
                SqPoint.RC -> assertEquals(-7.85f, 20f * log10(l/r), 1e-4f)
                SqPoint.R -> assertEquals(0f, l, 0f)
            }
        }
    }

    @Test fun sceneChangesAreSmoothedAndExitRestoresStereo() {
        val mixer = SqMixer(48000)
        val frame = floatArrayOf(1f,.5f)
        var previous = .5f
        mixer.configure(SqMix(SqPoint.L))
        repeat(2000) {
            frame[0] = 1f
            frame[1] = .5f
            mixer.process(frame)
            assertTrue(abs(frame[1] - previous) < .001f)
            previous = frame[1]
        }
        assertEquals(.75f, frame[0], 0f)
        assertEquals(0f, frame[1], 0f)
        mixer.configure(SqMix())
        repeat(2000) {
            frame[0] = .4f
            frame[1] = -.7f
            mixer.process(frame)
        }
        assertFalse(mixer.active)
        assertArrayEquals(floatArrayOf(.4f,-.7f),frame,0f)
    }

    @Test fun calibrationDelayAndPolarityAffectOnlySelectedChannels() {
        for (direction in listOf(-1,1)) {
            val mixer = SqMixer(48000,SqMix(delay = direction*1000,invertRight = true))
            repeat(1000) { tick ->
                val frame = FloatArray(2) { if (tick == 0) .5f else 0f }
                mixer.process(frame)
                assertEquals(if (tick == (if (direction < 0) 480 else 0)) .5f else 0f,frame[0],0f)
                assertEquals(if (tick == (if (direction > 0) 480 else 0)) -.5f else 0f,frame[1],0f)
            }
        }
    }

    @Test fun calibrationPrecisionAndLegacy() {
        val old = SqMix.decode("L,-15,1")!!
        assertEquals(-150, old.delay)
        assertEquals(old, SqMix.decode(old.encode()))
        assertNull(SqMix.decode("v2:-,1001,0"))
        for (rate in listOf(44100,48000,96000)) for (direction in listOf(-1,1)) {
            val m = SqMixer(rate, SqMix(delay = direction))
            val f = floatArrayOf(1f,1f)
            m.process(f)
            assertEquals(1f-rate/100000f, f[if(direction>0) 1 else 0],1e-5f)
            assertEquals(1f, f[if(direction>0) 0 else 1],1e-5f)
        }
    }

    @Test fun profileCodecIsStrict() {
        val state = SqMix(SqPoint.RC,-15,true)
        assertEquals(state,SqMix.decode(state.encode()))
        assertEquals(SqMix(),SqMix.decode(SqMix().encode()))
        for (broken in listOf("LC,-101,1","RC,0,4","X,4,0","L,23,0,extra",null)) assertNull(SqMix.decode(broken))
    }

    @Test fun generatedSignalsAreBoundedAndStopAtSilence() {
        for (kind in SqSignal.entries) {
            val generator = SqGenerator(kind, 1000, Random(7))
            var max = 0f
            assertEquals(0f,generator.next(),0f)
            repeat(generator.frames - 2) { max = maxOf(max,abs(generator.next())) }
            assertTrue(max in .01f..0.05f)
            assertEquals(0f,generator.next(),0f)
            assertEquals(0f,generator.next(),0f)
        }
    }

    @Test fun rendererProcessesMonoAndStereoAndRestoresDryPath() {
        try {
            for (channels in 1..2) {
                val processor = SoundProcessor { PcmTuning() }
                val format = AudioFormat(44100,channels,C.ENCODING_PCM_16BIT)
                SqScene.mix = SqMix(SqPoint.L)
                assertEquals(2,processor.configure(format).channelCount)
                processor.flush()
                fun sample(): IntArray {
                    val data = ByteBuffer.allocateDirect(2*channels).order(ByteOrder.nativeOrder())
                    data.putShort(10000)
                    if (channels == 2) data.putShort(20000)
                    data.flip()
                    processor.queueInput(data)
                    val buf = processor.output
                    assertEquals(4,buf.remaining())
                    return intArrayOf(buf.short.toInt(),buf.short.toInt())
                }
                assertArrayEquals(intArrayOf(if(channels == 1) 10000 else 15000,0),sample())
                SqScene.mix = SqMix()
                processor.flush()
                assertArrayEquals(intArrayOf(10000,if(channels == 1) 10000 else 20000),sample())
                processor.reset()
            }
        } finally { SqScene.mix = SqMix() }
    }
}
