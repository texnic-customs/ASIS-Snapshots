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
