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

    @Test fun inspectorUsesRendererTimeAndProjectsSongPositionWhenClockIsStale() {
        val offsetUs = 1_000_000_000_000L
        val capture = SpectrumCapture()
        val pcm = tone(750)
        capture.accept(pcm,48_000,1,offsetUs + 26_100_000L)
        val values = FloatArray(SpectrumCapture.BANDS)
        // The old inspector used media position directly and could never see this frame.
        assertFalse(capture.read(26_120L,values))
        assertTrue(capture.at(spectrumClockMs(26_100L,offsetUs + 26_120_000L,offsetUs)).max() > .8f)
        assertTrue(capture.at(spectrumClockMs(26_120L,null,offsetUs)).max() > .8f)
        assertEquals(SpectrumFormat(48_000,1),capture.format)
        capture.reset()
        assertNull(capture.format)
        val nextOffset = offsetUs + 150_000_000L
        capture.accept(tone(1500,96_000,true),96_000,2,nextOffset + 250_000L)
        assertFalse(capture.read(spectrumClockMs(270,null,offsetUs),values))
        assertTrue(capture.at(spectrumClockMs(270,null,nextOffset)).max() > .8f)
        assertEquals(SpectrumFormat(96_000,2),capture.format)
        assertEquals(270L,spectrumClockMs(270,null,null))
        assertEquals(0L,spectrumClockMs(10,null,-25_000))
    }

    @Test fun closingEqualizerDoesNotResetTheInspectorOrConversely() {
        val panel = Any()
        val bar = Any()
        try {
            val capture = PlayedSpectrum.request(panel,false)
            assertSame(capture,PlayedSpectrum.request(bar,false))
            val data = tone(1000)
            PlayedSpectrum.sample(data,48_000,1) { 0L }
            PlayedSpectrum.release(bar)
            assertSame(capture,PlayedSpectrum.request(panel,true))
            assertTrue(capture.at(20).max() > .8f)
            PlayedSpectrum.request(bar,false)
            PlayedSpectrum.request(panel,false)
            PlayedSpectrum.release(panel)
            assertSame(capture,PlayedSpectrum.request(bar,false))
            assertTrue(capture.at(20).max() > .8f)
        } finally {
            PlayedSpectrum.release(panel)
            PlayedSpectrum.release(bar)
        }
        PlayedSpectrum.sample(tone(200),48_000,1) { fail("hidden capture"); 0L }
    }

    @Test fun longBluetoothOrSpeedBufferKeepsFramesUntilTheyAreAudible() {
        val capture = SpectrumCapture()
        capture.accept(tone(1500),48_000,1,0L)
        capture.accept(ByteBuffer.allocate(48_000*2*3),48_000,1,21_333L)
        assertTrue(capture.at(20).max() > .8f)
        assertTrue(capture.at(2990).all { it == 0f })
    }

    @Test fun displaySeparatesDecoderMetadataFromPcmAndBoundsWaitingTime() {
        assertEquals("FLAC · 96000 Гц · 2 кан.",decoderLabel("audio/flac",96_000,2,-1))
        assertEquals("MP3 · 44100 Гц · 2 кан. · 320 кбит/с",decoderLabel("audio/mpeg",44_100,2,320_000))
        assertEquals("AAC",decoderLabel("audio/mp4a-latm",-1,-1,-1))
        assertNull(decoderLabel(null,-1,-1,0))
        assertNull(spectrumPcmLabel(null))
        assertEquals("На анализе · PCM 16 бит · 48000 Гц · стерео",spectrumPcmLabel(SpectrumFormat(48_000,2)))
        assertEquals("Ожидаем сигнал",missingSignalLabel(2200,false))
        assertEquals("Нет доступа к PCM в этом режиме",missingSignalLabel(2500,false))
        assertEquals("Не удалось синхронизировать звук",missingSignalLabel(2500,true))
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
