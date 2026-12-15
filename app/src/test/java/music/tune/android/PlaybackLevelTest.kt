package music.tune.android

import android.content.SharedPreferences
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.util.UnstableApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sin

@OptIn(UnstableApi::class)
class PlaybackLevelTest {
    private val master = Track("42", "Tone", loudness = -8.0, peak = -2.0)

    private fun preferences(vararg values: Pair<String, Boolean>): SharedPreferences {
        val stored = values.toMap()
        return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
            when (method.name) {
                "getBoolean" -> stored[args[0] as String] ?: args[1]
                "getString", "getInt", "getFloat" -> args[1]
                else -> error("Unexpected preferences access: " + method.name)
            }
        } as SharedPreferences
    }

    @Test
    fun defaultIsUnityAndExplicitChoicesSurviveUpdates() {
        assertFalse(SoundSettings.normalizationEnabled(preferences()))
        assertFalse(SoundSettings.normalizationEnabled(preferences("normalize" to false)))
        assertTrue(SoundSettings.normalizationEnabled(preferences("normalize" to true)))
        assertFalse(SoundSettings.normalizeRecording(preferences("normalize" to true, "pureAudio" to true), AudioEdition.ORIGINAL))
    }

    @Test
    fun sameIdDifferentRecordingCannotInheritCatalogAttenuation() {
        val enabled = preferences("normalize" to true)
        fun gain(edition: AudioEdition?) =
            SoundSettings.gain(master.takeIf { SoundSettings.normalizeRecording(enabled, edition) })
        assertEquals(1f, gain(null), 0f)
        assertEquals(1f, gain(AudioEdition.LOCAL), 0f)
        assertEquals(1f, gain(AudioEdition.ALTERNATE), 0f)
        assertEquals(.5011872f, gain(AudioEdition.ORIGINAL), .000001f)
    }

    @Test
    fun invalidOrMissingLoudnessNeverProducesInvalidOrAmplifiedOutput() {
        for (i in listOf(null, Double.NaN, Double.NEGATIVE_INFINITY, -80.0, -8.0, 5.0)) {
            val gain = SoundSettings.gain(master.copy(loudness = i, peak = Double.NaN))
            assertTrue(gain in .25f..1f)
            if (i?.isFinite() != true) assertEquals(1f, gain, 0f)
        }
    }

    @Test
    fun defaultPcmPathPreservesStereoSamplesAndLevel() {
        val prefs = preferences()
        val tuning = SoundSettings.tuning(prefs)
        val processor = SoundProcessor { tuning }
        processor.configure(AudioFormat(48000, 2, C.ENCODING_PCM_16BIT))
        processor.flush()
        val input = ByteBuffer.allocateDirect(4800 * 4).order(ByteOrder.nativeOrder())
        repeat(4800) { n ->
            val sample = (32767 * sin(2.0 * PI * 1000 * n / 48000)).roundToInt()
            input.putShort(sample.toShort()).putShort((-sample).toShort())
        }
        input.flip()
        val original = input.duplicate().order(ByteOrder.nativeOrder())
        processor.queueInput(input)
        val dry = processor.output
        assertEquals(original.remaining(), dry.remaining())
        val gain = SoundSettings.gain(master.takeIf { SoundSettings.normalizeRecording(prefs, AudioEdition.ORIGINAL) })
        var before = 0.0
        var after = 0.0
        while (original.hasRemaining()) {
            val expected = original.short.toDouble()
            val actual = dry.short.toDouble() * gain
            assertEquals(expected, actual, 0.0)
            before += expected * expected
            after += actual * actual
        }
        assertEquals(0.0, 10 * log10(after / before), 1e-6)
        assertEquals(-6.0, 20 * log10(SoundSettings.gain(master).toDouble()), 1e-5)
    }

    @Test
    fun overlappingFullScaleTracksHaveHeadroomEvenWithDifferentFadeLengths() {
        for (a in 0..100) for (b in 0..100) {
            val out = a / 100f
            val incoming = b / 100f
            val scale = crossfadeScale(out, incoming)
            assertTrue(scale in .5f..1f)
            val mix = out * scale + incoming * scale
            assertEquals(minOf(1f, out + incoming), mix, 1e-6f)
        }
    }
}
