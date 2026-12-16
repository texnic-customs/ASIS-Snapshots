package music.tune.android

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

class PlayedSpectrumTest {
    private fun tone(hz: Int, rate: Int = 48_000, stereo: Boolean = false): ByteBuffer {
        val pcm = ByteBuffer.allocate(6 + PcmFft.SIZE * if (stereo) 4 else 2).order(ByteOrder.LITTLE_ENDIAN)
        pcm.position(6)
        repeat(PcmFft.SIZE) { i ->
            val v = (24000 * sin(2 * PI * i * hz / rate)).toInt()
            pcm.putShort(v.toShort())
            if (stereo) pcm.putShort((-v).toShort())
        }
        pcm.flip()
        pcm.position(6)
        return pcm
    }

    private fun SpectrumCapture.at(ms: Long): FloatArray = FloatArray(SpectrumCapture.BANDS).also {
        assertTrue("missing frame at $ms", read(ms, it))
        assertTrue(it.all { level -> level in 0f..1f })
    }

    @Test fun trueFrequencyMovesFromBassToTrebleEvenForOppositeStereoPhases() {
        for (rate in listOf(44_100, 48_000, 96_000)) {
            val capture = SpectrumCapture()
            val bass = tone(94, rate, stereo = true)
            val saved = bass.array().copyOf()
            capture.accept(bass, rate, 2, 0)
            assertEquals(6, bass.position())
            assertEquals(ByteOrder.LITTLE_ENDIAN, bass.order())
            assertArrayEquals(saved, bass.array())
            val low = capture.at(15)
            assertTrue(low.take(5).max() > .8f)
            assertTrue(low.takeLast(8).max() < .05f)
            capture.accept(tone(9_000, rate), rate, 1, 1_000_000)
            val high = capture.at(1_015)
            assertTrue(high.takeLast(8).max() > .8f)
            assertTrue(high.take(5).max() < .05f)
        }
    }

    @Test fun arbitraryBuffersFollowMediaTimeAndNeverShowTheFutureOrOldAudioAfterSeek() {
        val capture = SpectrumCapture()
        val pcm = tone(1_500)
        val levels = FloatArray(SpectrumCapture.BANDS)
        capture.accept(pcm, 48_000, 1, -1)
        assertFalse(capture.read(12_250, levels))
        pcm.limit(6 + 512)
        capture.accept(pcm, 48_000, 1, 12_200_000)
        assertFalse(capture.read(12_250, levels))
        pcm.position(pcm.limit())
        pcm.limit(pcm.capacity())
        capture.accept(pcm, 48_000, 1, -1)
        assertFalse(capture.read(12_209, levels))
        assertTrue(capture.at(12_210).max() > .8f)
        assertFalse(capture.read(12_500, levels))
        capture.accept(tone(0), 48_000, 1, 51_000_000)
        assertFalse(capture.read(12_210, levels))
        assertTrue(capture.at(51_010).all { it == 0f })
        capture.reset()
        assertFalse(capture.read(51_010, levels))
    }

    @Test fun saverReducesTheCaptureRateAndSilenceCreatesNoBars() {
        for (saverOn in listOf(false, true)) {
            val capture = SpectrumCapture().apply { saving = saverOn }
            capture.accept(tone(750), 48_000, 1, 0)
            capture.accept(ByteBuffer.allocate(4_800 * 2), 48_000, 1, 21_333)
            assertTrue(capture.at(20).max() > .8f)
            assertEquals(saverOn, capture.at(60).max() > .8f)
            assertEquals(0f, capture.at(115).max(), 0f)
        }
    }

    @Test fun noTimestampReadWhileHiddenAndNoFramesSurviveRelease() {
        val token = Any()
        val pcm = tone(188)
        val active = PlayedSpectrum.request(token, saving = false)
        try {
            PlayedSpectrum.release(Any())
            PlayedSpectrum.sample(pcm, 48_000, 1) { 0 }
            assertTrue(active.at(20).max() > .8f)
            PlayedSpectrum.flush()
            assertFalse(active.read(20, FloatArray(SpectrumCapture.BANDS)))
        } finally {
            PlayedSpectrum.release(token)
        }
        PlayedSpectrum.sample(pcm, 48_000, 1) { fail("capture still enabled"); 0L }
    }

    @Test fun aShortPlayedIntervalStillShowsTheWholeRangeAndWideScreensInterpolate() {
        val values = floatArrayOf(.2f, .8f, .3f, .7f)
        assertEquals(.8f, spectrumBar(values, 0, 1), .0001f)
        assertEquals(.7f, spectrumBar(values, 1, 2), .0001f)
        assertEquals(.2f, spectrumBar(values, 0, 7), .0001f)
        assertEquals(.5f, spectrumBar(values, 1, 7), .0001f)
        assertEquals(.7f, spectrumBar(values, 6, 7), .0001f)
    }
}
