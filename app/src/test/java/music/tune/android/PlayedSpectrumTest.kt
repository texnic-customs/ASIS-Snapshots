package music.tune.android

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

class PlayedSpectrumTest {
    @Test fun decayTracksTimeOnSlowDisplays() {
        assertEquals(.8f, spectrumDecay(40), .001f)
        assertEquals(.64f, spectrumDecay(80), .001f)
        assertTrue(spectrumDecay(320) < .17f)
        assertEquals(0f, spectrumDecay(700), .001f)
    }

    @Test fun streamOffsetCapturedWithPcmSurvivesAStaleRendererAndAnAlreadyChangedGaplessOffset() {
        val offset = 1_000_000_000_000L
        val now = 5_000_000_000L
        val capture = SpectrumCapture()
        val out = FloatArray(SpectrumCapture.BANDS)
        // A genuine low transient followed by decoded treble still in the queue.
        repeat(30) { i ->
            val songUs = 12_000_000L + i * 1024_000_000L / 48_000
            capture.accept(tone(if (i == 0) 94 else 9000), 48_000, 1, offset + songUs, now, songUs)
        }
        assertEquals(SpectrumSignal.NONE, capture.readPlayback(0, 11_995, out, now))
        assertEquals(SpectrumSignal.CLOCK, capture.readPlayback(0, 12_015, out, now))
        assertTrue(out.take(5).max() > .8f)
        assertTrue(out.takeLast(8).max() < .05f)
        assertEquals(SpectrumSignal.CLOCK, capture.readPlayback((offset/1000)+400_000, 12_480, out, now))
        assertTrue(out.takeLast(8).max() > .8f)
    }

    @Test fun noTimestampStillShowsRealPcmAndRecoversToPreciseClock() {
        val now = 5_000_000_000L
        val capture = SpectrumCapture()
        val out = FloatArray(SpectrumCapture.BANDS)
        capture.accept(tone(1500), 48_000, 1, -1L, now)
        assertEquals(SpectrumSignal.BUFFER, capture.readPlayback(400, 400, out, now))
        assertTrue(out.max() > .8f)
        assertEquals(SpectrumSignal.NONE, capture.readPlayback(400, 400, out, now + 600_000_000L))
        capture.accept(tone(0), 48_000, 1, 200_000L, now + 700_000_000L)
        assertEquals(SpectrumSignal.CLOCK, capture.readPlayback(215, 215, out, now + 700_000_000L))
        assertTrue(out.all { it == 0f })
    }

    @Test fun fallbackUsesMeasuredQueueDepthAndIgnoresInactiveDeck() {
        val now = 11_000_000_000L
        val offset = 1_000_000_000_000L
        val token = Any()
        val capture = PlayedSpectrum.request(token, false)
        try {
            val bus = DjBus()
            PlayedSpectrum.sampleDeck(tone(500), 48_000, 1, bus)
            assertNull(capture.format)
            val out = FloatArray(SpectrumCapture.BANDS)
            repeat(32) { i ->
                val songUs = i * 1024_000_000L / 48_000
                capture.accept(tone(if (i < 9) 94 else 9000), 48_000, 1, offset + songUs, now)
            }
            assertEquals(SpectrumSignal.CLOCK, capture.readPlayback(offset/1000 + 60, 60, out, now))
            assertEquals(SpectrumSignal.BUFFER, capture.readPlayback(9400, 9400, out, now + 20_000_000L))
            assertTrue(out.take(5).max() > .8f)
            assertTrue(out.takeLast(8).max() < .05f)
        } finally { PlayedSpectrum.release(token) }
    }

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

    @Test fun flacBlocksWithTimestampJitterSurviveEightHundredMsOfDecoderLead() {
        val offsetUs = 1_000_000_000_000L
        for (rate in listOf(44_100, 48_000)) for (saving in listOf(false, true)) {
            val capture = SpectrumCapture().apply { this.saving = saving }
            val frames = 4096
            val block = ByteBuffer.allocate(frames * 4).order(ByteOrder.LITTLE_ENDIAN)
            repeat(4) { block.put(tone(1500, rate, stereo = true)) }
            block.flip()
            val values = FloatArray(SpectrumCapture.BANDS)
            repeat(49) { i ->
                val pcmUs = i * frames * 1_000_000L / rate
                val pts = pcmUs + if (i % 2 == 0) 0L else 62_000L
                val nowNs = 10_000_000_000L + pcmUs * 1000
                capture.accept(block, rate, 2, offsetUs + pts, nowNs)
                if (i > 12) {
                    val playing = pcmUs / 1000 - 800
                    assertEquals(SpectrumSignal.CLOCK, capture.readPlayback(offsetUs / 1000 + playing, playing, values, nowNs))
                    assertTrue(values.max() > .70f)
                    assertEquals(SpectrumFormat(rate, 2), capture.format)
                }
            }
        }
    }

    @Test fun onlyFreshPcmMaySupplyTheFallbackWhenRendererClockIsInAnotherTimebase() {
        for (rate in listOf(44_100, 48_000)) {
            val capture = SpectrumCapture()
            val values = FloatArray(SpectrumCapture.BANDS)
            val offset = 1_000_000_000_000L
            val now = 23_000_000_000L
            val block = tone(750, rate, stereo = true)
            repeat(94) { i ->
                val elapsed = i * PcmFft.SIZE * 1_000_000L / rate
                capture.accept(block, rate, 2, offset + elapsed, now + 1000L * elapsed)
            }
            val end = now + 94 * PcmFft.SIZE * 1_000_000_000L / rate
            assertEquals(SpectrumSignal.BUFFER, capture.readPlayback(999, 999, values, end))
            assertTrue(values.max() > .70f)
            assertEquals(SpectrumSignal.NONE, capture.readPlayback(999, 999, values, end + 1_000_000_000L))
            capture.reset()
            assertEquals(SpectrumSignal.NONE, capture.readPlayback(999, 999, values, end))
            capture.accept(tone(0, rate, true), rate, 2, 0, end)
            assertEquals(SpectrumSignal.CLOCK, capture.readPlayback(offset / 1000 + 15, 15, values, end))
            assertTrue(values.all { it == 0f })
        }
    }

    @Test fun decoderFromOldSongCannotPublishAfterSeekOrDeckHandoff() {
        val token = Any()
        try {
            val previous = PlayedSpectrum.request(token, false)
            PlayedSpectrum.sample(tone(94, 44_100), 44_100, 1) { 0L }
            assertTrue(previous.at(17).max() > .7f)
            PlayedSpectrum.flush()
            val next = PlayedSpectrum.request(token, false)
            assertNotSame(previous, next)
            previous.accept(tone(250), 48_000, 1, 0)
            assertNull(previous.format)
            PlayedSpectrum.sample(tone(94, 44_100), 44_100, 1, { false }) { fail("old deck"); 0L }
            assertNull(next.format)
            PlayedSpectrum.sample(tone(9_000, 48_000, true), 48_000, 2) { 0L }
            assertEquals(SpectrumFormat(48_000, 2), next.format)
            assertTrue(next.at(17).takeLast(8).max() > .7f)
            assertTrue(next.at(17).take(5).all { it < .05f })
        } finally {
            PlayedSpectrum.release(token)
        }
    }
}
