package music.tune.android

import org.junit.Assert.*
import org.junit.Test

class AdaptiveAudioTest {
    private val a = Track("111", "A", emptyList())
    private val b = Track("222", "B", emptyList())
    private val c = Track("333", "C", emptyList())
    private val profile = AudioProfile(.8f, .8f, .4f, 120f, .8f, AudioMood.ACTIVE, .85f)
    private val base = FadeWindow(116_000L,120_000L, 500L, 4_500L)
    private val lines = listOf("Открываю окно", "Город видит зарю", "Загораются лампы", "Просыпается дом")
        .map { LyricsLine(null, it) }
    private fun guide() = RhythmLyrics.create(lines, 32_000L)!!

    @Test fun smartWaveIsOptInAndStillHonorsExplicitDislikes() {
        val prefs = WavePreferences.read("{}")
        assertFalse(prefs.smart)
        val enabled = WavePreferences.read(prefs.copy(smart = true).encode())
        assertTrue(enabled.smart)
        val songs = listOf(a,b,c)
        assertEquals(songs, WaveTuning.rank(songs, emptyList(), prefs, acoustic = { error("Disabled") }))
        val result = WaveTuning.rank(songs, emptyList(), enabled, dislikes = setOf(b.id), acoustic = {
            if (it.id == a.id) Double.NaN else Double.MAX_VALUE
        })
        assertEquals(listOf(c, a), result)
    }

    @Test fun acousticSimilarityRewardsFavoritesAndAvoidsRecentSkips() {
        val opposite = profile.copy(energy = .1f, bass = .1f, tempo = 86f, pulse = .1f, brightness = .99f)
        fun scoring(w: Double) = SmartWave(emptyList(), emptyList(), emptySet(), emptySet(), listOf(a.id to w)) {
            if (it == c.id) opposite else profile
        }
        assertTrue(scoring(1.0).score(b) > scoring(1.0).score(c))
        assertTrue(scoring(-1.0).score(b) < 0)
        assertTrue(scoring(-1.0).score(c) <= 0)
        assertEquals(0.0, scoring(1.0).score(a), 0.0)
        assertEquals(0.0, scoring(1.0).score(b.copy(mediaType = "podcast_episode")), 0.0)
    }

    @Test fun tempoMetadataSurvivesQueueRoundTripAndRejectsBadHints() {
        val good = Track.parse(a.copy(waveBpm = 90f, waveEnergy = .7f).stored())!!
        assertEquals(.7f, good.waveEnergy)
        assertEquals(90f, good.waveBpm)
        assertNull(Track.parse(a.stored().put("waveBpm", 0))!!.waveBpm)
        assertNull(Track.parse(a.stored().put("waveEnergy", 19))!!.waveEnergy)
        assertEquals(0f, tempoDistance(72f,144f))
        assertNull(tempoDistance(Float.NaN,144f))
    }

    @Test fun djHonorsBoundariesAndAdaptsToTempoAndLeadVocals() {
        assertEquals(base, smartDjWindow(a,b,base,null,null))
        val instrumental = profile.copy(vocal = .1f)
        val aligned = smartDjWindow(a,b,base,instrumental, instrumental.copy(tempo = 60f))
        val mismatch = smartDjWindow(a,b,base,instrumental, instrumental.copy(tempo = 91f))
        val vocals = smartDjWindow(a,b,base,profile, profile)
        assertEquals(base, aligned)
        assertTrue(mismatch.start > aligned.start)
        assertTrue(vocals.start > aligned.start)
        for (window in listOf(aligned, mismatch, vocals)) {
            assertEquals(base.end, window.end)
            assertEquals(base.incomingStart, window.incomingStart)
            assertTrue(window.incomingEnd <= base.incomingEnd)
            assertEquals(window.end - window.start, window.incomingEnd - window.incomingStart)
        }
        assertNull(fadeWindow(a,b,120_000L,0,false))
    }

    @Test fun inspectorDoesNotConfuseOriginalWithReplacement() {
        val known = a.copy(loudness = -14.0, peak = -0.5, waveBpm = 100f)
        assertTrue(analysisLabel(known, null, false).isEmpty())
        assertTrue("LUFS" in analysisLabel(known, null, true))
        assertFalse("LUFS" in analysisLabel(known, profile, false))
        assertTrue("120 BPM" in analysisLabel(known, profile, false))
    }

    @Test fun djLearnsConservativelyAndRecoversAfterFullListens() {
        var feedback = DjFeedback()
        repeat(2) { feedback = feedback.update(WaveSignal.SKIPPED) }
        assertEquals(base, feedback.shorten(base, 120f))
        repeat(8) { feedback = feedback.update(WaveSignal.SKIPPED) }
        assertEquals(feedback, DjFeedback.read(feedback.packed()))
        val cut = feedback.shorten(base, 120f)
        assertTrue(cut.start > base.start)
        assertEquals(0L, (cut.start - base.start) % 500L)
        assertEquals(cut.end - cut.start, cut.incomingEnd - cut.incomingStart)
        assertTrue(cut.end - cut.start >= 2400L)
        assertEquals(base, feedback.shorten(base, Float.NaN))
        repeat(80) { feedback = feedback.update(WaveSignal.COMPLETED) }
        assertEquals(base, feedback.shorten(base, 120f))
        assertTrue(feedback.completed + feedback.skipped <= 32)
        assertNotEquals(djKey("u",0), djKey("v",0))
        assertNotEquals(djKey("u",0), djKey("u",1))
    }

    @Test fun cachedVocalsExcludePreviewManualMarksAndText() {
        val plan = guide()
        plan.preview(1, 2000L)
        assertEquals("", plan.confirmedVocals())
        assertTrue(plan.detected(0, 1000L))
        assertTrue(plan.detected(3, 25000L))
        val data = plan.confirmedVocals()
        assertEquals("0 1000\n3 25000", data)
        val fresh = guide()
        assertTrue(fresh.restoreVocals(data))
        assertEquals(1000L, fresh.timeline()[0].position)
        assertEquals(25000L, fresh.timeline()[3].position)
        assertTrue(fresh.anchor(1, 4000L))
        assertFalse(fresh.restoreVocals(data))
        assertEquals(data, fresh.confirmedVocals())
        assertFalse(guide().restoreVocals("0 -5\nbad\n100 12000\n3 32000"))
        assertNull(RhythmLyrics.create(lines.mapIndexed { i, line -> line.copy(position = i * 1000L) }, 32_000L))
    }

    @Test fun cacheIsBoundToUserEditionDurationAndLyrics() {
        val plan = guide()
        val key = vocalKey("u", "123", "original", plan)
        assertNotEquals(key, vocalKey("v", "123", "original", plan))
        assertNotEquals(key, vocalKey("u", "123", "alt", plan))
        assertNotEquals(key, vocalKey("u", "123", "original", RhythmLyrics.create(lines, 33_000L)!!))
        assertNotEquals(key, vocalKey("u", "123", "original", RhythmLyrics.create(lines.reversed(), 32_000L)!!))
    }

    @Test fun offlineClockNeverInterceptsPlayerAudio() {
        val live = LocalWordClock(lines)
        val file = LocalWordClock(lines, detached = true)
        val pcm = java.nio.ByteBuffer.allocate(6400)
        try {
            live.start()
            file.start()
            file.fileSamples(pcm, 16000, 1, 200_000L)
            LocalWordClock.sample(pcm, 16000, 1) { 3_000_000L }
            assertEquals(200L, file.poll()?.positionMs)
            assertEquals(3000L, live.poll()?.positionMs)
            assertNull(file.poll())
            assertNull(live.poll())
        } finally {
            file.close()
            live.close()
        }
    }
}
