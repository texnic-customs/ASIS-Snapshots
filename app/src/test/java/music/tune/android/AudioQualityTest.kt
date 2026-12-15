package music.tune.android

import java.io.IOException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioQualityTest {
    private val aac = Stream(listOf("https://cdn.example/a"), codec = "aac-mp4", quality = "high")
    private val flac = Stream(listOf("https://cdn.example/f"), "ab".repeat(16), "flac-mp4", "lossless")

    @Test fun parsesOnlyUsableUrlsAndPreservesCodecAndQuality() {
        val info = JSONObject("""
            {"url":"https://cdn.example/f","codec":" FLAC-MP4 ","quality":"LOSSLESS",
             "urls":["http://cdn.example/a",null,"https://cdn.example/f","https://user@cdn.example/a"]}
        """).put("key", flac.key)
        assertEquals(flac, parseOriginalAudio(info))
        assertNull(parseOriginalAudio(JSONObject().put("url", "https://cdn.example/a")).codec)
        assertThrows(MusicError::class.java) { parseOriginalAudio(info.put("key", "oops")) }
        assertThrows(MusicError::class.java) { parseOriginalAudio(JSONObject()) }
    }

    @Test fun losslessProbesSecondTransportOnlyWhenHelpful() {
        val calls = mutableListOf<String>()
        val result = selectOriginalAudio("lossless") {
            calls.add(it)
            if (it == "raw") aac.copy(quality = "lossless") else flac
        }
        assertEquals(listOf("raw", "encraw"), calls)
        assertEquals(flac, result)
        calls.clear()
        assertEquals(flac, selectOriginalAudio("lossless") { calls.add(it); flac })
        assertEquals(aac, selectOriginalAudio("high") { calls.add(it); aac })
        assertEquals(listOf("raw", "raw"), calls)
    }

    @Test fun keepsValidFirstStreamWhenSecondIsLossyOrUnavailable() {
        assertEquals(aac, selectOriginalAudio("lossless") { if (it == "raw") aac else aac.copy(codec = "mp3") })
        assertEquals(aac, selectOriginalAudio("lossless") { if (it == "raw") aac else throw IOException() })
        assertThrows(MusicError::class.java) {
            selectOriginalAudio("lossless") { if (it == "raw") aac else throw MusicError("auth", 401) }
        }
    }

    @Test fun retriesBadFileResponseButNotAuthenticationNetworkOrRateLimits() {
        assertEquals(flac, selectOriginalAudio("lossless") {
            if (it == "raw") parseOriginalAudio(JSONObject()) else flac
        })
        listOf(401, 429, 0).forEach { status ->
            val calls = mutableListOf<String>()
            val error = assertThrows(MusicError::class.java) {
                selectOriginalAudio("lossless") { calls.add(it); throw MusicError("error", status) }
            }
            assertEquals(status, error.status)
            assertEquals(listOf("raw"), calls)
        }
    }

    @Test fun mp4ContainerKeepsActualCodecSeparateFromRequestWithoutStoringSecrets() {
        val row = JSONObject()
        assertNull(SavedAudioFormat.read(row))
        val original = AudioEdition.ORIGINAL
        val lossless = SavedAudioFormat.of("m4a", original, "lossless", flac)
        lossless.writeTo(row)
        assertEquals(SavedAudioFormat("m4a", "lossless", "flac-mp4", "lossless"), SavedAudioFormat.read(row))
        assertFalse(row.toString().contains("cdn.example"))
        assertFalse(row.toString().contains(requireNotNull(flac.key)))
        val fallback = SavedAudioFormat.of("m4a", original, "lossless", aac)
        assertEquals(SavedAudioFormat("m4a", "lossless", "aac-mp4", "high"), fallback)
        assertEquals(SavedAudioFormat("mp3", "lossless", "mp3"), SavedAudioFormat.of("mp3", original, "lossless", flac))
        SavedAudioFormat.of("m4a", AudioEdition.ALTERNATE, "lossless", flac).writeTo(row)
        assertEquals(SavedAudioFormat("m4a"), SavedAudioFormat.read(row))
        assertEquals(SavedAudioFormat("mp3", codec = "mp3"),
            SavedAudioFormat.of("mp3", AudioEdition.LOCAL, "lossless", null))
    }

    @Test fun exportHonorsExplicitVersionAndChecksExtensionBeforeSaving() {
        assertFalse(matchingExport("original", true, AudioEdition.LOCAL, true))
        assertTrue(matchingExport("original", true, AudioEdition.ORIGINAL, false))
        assertFalse(matchingExport("alternate", false, AudioEdition.ORIGINAL, true))
        assertFalse(matchingExport("auto", true, AudioEdition.ORIGINAL, false))
        assertTrue(matchingExport("auto", true, AudioEdition.ORIGINAL, true))
        assertTrue(matchingExport("auto", false, null, false))
        verifyExportExtension("m4a", "M4A")
        verifyExportExtension("mp3", null)
        assertThrows(MusicError::class.java) { verifyExportExtension("mp3", "m4a") }
    }
}
