package music.tune.android

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TrafficPolicyTest {
    @Test fun downloadsPrecedeOptionalStreamsButRespectEditionAndStrictQuality() {
        val original = AudioEdition.ORIGINAL
        val alternate = AudioEdition.ALTERNATE
        for (mode in listOf(FlacMode.ANY, FlacMode.PREFER)) {
            val policy = PlaybackPolicy.resolve("auto", null, mode, null)
            assertTrue(policy.useDownload(original, original) { error("Unexpected replacement lookup") })
            assertTrue(policy.useDownload(original, null) { false })
            assertTrue(policy.useDownload(alternate, alternate) { true })
            assertFalse(policy.useDownload(alternate, alternate) { false })
            assertFalse(policy.useDownload(alternate, original) { true })
            assertFalse(policy.useDownload(original, alternate) { true })
        }
        val strict = PlaybackPolicy.resolve("auto", null, FlacMode.STRICT, null)
        assertFalse(strict.useDownload(original, original) { true })
        assertTrue(strict.probeFlac(original))
    }

    private fun audio(kbps: Int?, codec: String = "mp3", quality: String = "nq") =
        Stream(listOf("https://cdn.example/$codec"), codec = codec, quality = quality, kbps = kbps)

    @Test fun remembersNumberWhenDisabledAndRejectsInvalidInput() {
        assertEquals(150, trafficSetting(" 150 ", true))
        assertEquals(-150, trafficSetting("150", false))
        assertEquals(320, trafficSetting("320", true))
        listOf("", "0", "-1", "1.5", "2147483648", "abc").forEach { assertNull(trafficSetting(it, true)) }
    }

    @Test fun serviceBitrateComesFromTheResponseAndNeverFromRequestedQuality() {
        val info = JSONObject("""{"url":"https://cdn.example/audio","codec":"flac-mp4","quality":"lossless"}""")
        assertNull(parseOriginalAudio(info).kbps)
        assertNull(parseOriginalAudio(info.put("bitrate", 0)).kbps)
        assertEquals(128, parseOriginalAudio(info.put("bitrate", "128")).kbps)
        assertEquals(151, reportedKbps(info.put("bitrateInBps", 150001)))
        assertEquals(155, reportedKbps(info.put("peakBitrateInKbps", 155)))
        assertEquals(161, reportedKbps(info.put("size", 20_001).put("durationMs", 1000)))
        assertEquals("MP3 · 128 кбит/с · по данным сервиса", audio(128).labelWithRate())
    }

    @Test fun selectsBestKnownRateWithoutAcceptingUnknownRatesOrPreviews() {
        val choices = listOf(audio(null, "flac"), audio(1000, "flac"), audio(128), audio(320), audio(64),
            audio(149, quality = "smart_preview"))
        assertEquals(128, bestUnderLimit(choices, 150)?.kbps)
        assertEquals(128, bestUnderLimit(choices.reversed(), 128)?.kbps)
        assertEquals(320, bestUnderLimit(choices, 320)?.kbps)
        assertEquals(1000, bestUnderLimit(choices, 1100)?.kbps)
        assertNull(bestUnderLimit(choices, 63))
    }

    @Test fun requestsMetadataForMp3WhenPreferredCodecDoesNotFit() {
        val probes = mutableListOf<String>()
        val selected = selectCappedAudio(150) { tier, transport, mp3 ->
            probes.add("$tier/$transport/$mp3")
            when {
                tier == "lossless" -> audio(1000, "flac")
                tier == "lq" && mp3 -> audio(128)
                tier == "lq" -> audio(64, "he-aac")
                tier == "nq" -> audio(192, "aac-mp4")
                else -> audio(320)
            }
        }
        assertEquals(128, selected.kbps)
        assertTrue("lq/raw/true" in probes)
        assertTrue("lossless/raw/false" in probes)
    }

    @Test fun exactMatchStopsProbingAndServerFailuresAreNotPermissionToExceed() {
        var calls = 0
        val selected = selectCappedAudio(128) { _, transport, _ ->
            calls++
            if (transport == "raw") throw MusicError("no raw", 403)
            audio(128)
        }
        assertEquals(128, selected.kbps)
        assertEquals(2, calls)
        for (status in listOf(401, 429, 500, 0)) {
            val error = assertThrows(MusicError::class.java) {
                selectCappedAudio(150) { _, _, _ -> throw MusicError("network", status) }
            }
            assertEquals(status, error.status)
        }
        val error = assertThrows(MusicError::class.java) {
            selectCappedAudio(150) { _, _, _ -> audio(null, "flac") }
        }
        assertEquals(NO_CAPPED_AUDIO, error.status)
        assertEquals("Нет версии до 150 кбит/с", error.message)
    }

    @Test fun pinnedReplacementUsesCeilingOfWholeFileRateBeforeOpeningAudio() {
        assertEquals(323, fileKbps(6_556_487, 162_743))
        assertEquals(150, fileKbps(18_750, 1000))
        assertEquals(151, fileKbps(18_751, 1000))
        assertNull(fileKbps(Long.MAX_VALUE, 1000))
        assertNull(fileKbps(10, 0))
        val sources = listOf("heavy", "light")
        val selected = cappedReplacement(sources, 150, 1000) { if (it == "heavy") 18_751 else 16_000 }
        assertEquals(listOf("light"), selected.urls)
        assertEquals(sources, cappedReplacement(sources, null, null) { null }.urls)
        for (duration in listOf(null, 162_743L)) {
            val error = assertThrows(MusicError::class.java) {
                cappedReplacement(listOf("105566237"), 150, duration) { 6_556_487L }
            }
            assertEquals(CAPPED_REPLACEMENT, error.status)
        }
    }

    @Test fun fullRecordingBeatsOriginalDownloadAndPreferredFlacButHonoursExplicitOriginal() {
        val policy = PlaybackPolicy.resolve("auto", null, FlacMode.PREFER, null)
        val replacement = policy.edition(false, true)
        assertEquals(AudioEdition.ALTERNATE, replacement)
        assertFalse(policy.probeFlac(replacement))
        assertFalse(matchingDownload(replacement, AudioEdition.ORIGINAL, automatic = true, offline = false))
        assertTrue(matchingDownload(replacement, AudioEdition.ALTERNATE, automatic = true, offline = false))
        assertEquals(AudioEdition.LOCAL, policy.edition(true, true))
        assertTrue(policy.probeFlac(policy.edition(false, false)))
        assertEquals(AudioEdition.ORIGINAL, policy.copy(preference = "original").edition(false, true))
    }

    @Test fun currentReplacementRequiresMatchingUrlRevisionAndDuration() {
        val row = JSONObject().put("audioEdition", "ALTERNATE").put("audioSourceUrl", "current")
            .put("audioRev", "r2").put("audioDurationMs", 162_743L)
        fun current() = currentReplacement(row, "current", "r2", 162_743L, 0L)
        assertTrue(current())
        assertFalse(currentReplacement(row, "old", "r2", 162_743L, 0L))
        assertFalse(currentReplacement(row, "current", "r1", 162_743L, 0L))
        assertFalse(currentReplacement(row, "current", "r2", 180_000L, 0L))
        row.remove("audioSourceUrl")
        assertFalse(current())
    }

    @Test fun capSupersedesStrictFlacAndOneTimeChoicesLeavePreferencesUnchanged() {
        fun policy(limit: Int?, choice: AudioChoice?) = PlaybackPolicy.resolve("auto", limit, FlacMode.STRICT, choice)
        assertTrue(policy(null, null).probeFlac(AudioEdition.ALTERNATE))
        assertFalse(policy(null, AudioChoice.ALLOW_ONCE).probeFlac(AudioEdition.ALTERNATE))
        val limited = policy(150, null)
        assertFalse(limited.probeFlac(AudioEdition.ORIGINAL))
        assertEquals(150, limited.limit)
        val original = policy(150, AudioChoice.ORIGINAL_ONCE)
        assertEquals(150, original.limit)
        assertEquals(AudioEdition.ORIGINAL, original.edition(false, true))
        assertNull(policy(150, AudioChoice.ALLOW_ONCE).limit)
        assertEquals(limited, policy(150, null))
        assertEquals(FlacMode.STRICT, policy(null, null).flac)
    }
}
