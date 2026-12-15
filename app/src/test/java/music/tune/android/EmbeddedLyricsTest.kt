package music.tune.android

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File

class EmbeddedLyricsTest {
    private val assets = listOf(File("src/main/assets"), File("app/src/main/assets")).first { it.isDirectory }

    @Test fun bundledFilesHavePlainLyricsOnlyWhereExpected() {
        val packaged = legacyRecordings.keys.filter { File(assets, it).isFile }
        if (packaged.isEmpty()) {
            // Public source checkouts intentionally do not contain personal recordings.
            assertTrue(assets.isDirectory)
            assertFalse(assets.listFiles().orEmpty().any { it.extension == "mp3" })
            return
        }
        assertEquals(legacyRecordings.keys, packaged.toSet())
        for (file in listOf("circus.mp3", "now.mp3")) {
            val result = requireNotNull(File(assets, file).inputStream().use(::embeddedLyrics))
            assertEquals(LyricsSource.EMBEDDED, result.source)
            assertTrue(result.lines.size >= 20)
            assertTrue(result.lines.all { row ->
                row.position == null && row.text.none { it in "\u0000\ufeff\ufffd" }
            })
        }
        assertNull(File(assets, "london.mp3").inputStream().use(::embeddedLyrics))
    }

    private fun size(value: Int, bits: Int = 7) = ByteArray(4) {
        ((value ushr (bits * (3 - it))) and ((1 shl bits) - 1)).toByte()
    }

    private fun tag(version: Int, payload: ByteArray, length: Int = payload.size): ByteArray {
        val frame = "USLT".toByteArray() + size(length, if (version == 4) 7 else 8) +
            byteArrayOf(0, 0) + payload
        return "ID3".toByteArray() + byteArrayOf(version.toByte(), 0, 0) + size(frame.size) + frame
    }

    private fun decode(tag: ByteArray) = embeddedLyrics(ByteArrayInputStream(tag))

    @Test fun bothFrameLengthFormatsAndUnicodeDescriptions() {
        val words = "A".repeat(150)
        for (version in 3..4) {
            val data = byteArrayOf(1) + "eng".toByteArray() +
                ("note\u0000\ufeff" + words + "\u0000").toByteArray(Charsets.UTF_16)
            assertEquals(words, decode(tag(version, data))?.lines?.single()?.text)
        }
        val utf8 = byteArrayOf(3) + "rus\u0000тест".toByteArray()
        assertEquals("тест", decode(tag(4, utf8))?.lines?.single()?.text)
    }

    @Test fun truncatedAndMalformedFramesAreIgnored() {
        val data = byteArrayOf(3) + "eng\u0000test".toByteArray()
        val valid = tag(4, data)
        for (n in valid.indices) assertNull(decode(valid.copyOf(n)))
        assertNull(decode(tag(3, data, Int.MAX_VALUE)))
        assertNull(decode(tag(4, data, 0)))
        assertNull(decode(tag(4, byteArrayOf(3) + "engmissing".toByteArray())))
        assertNull(decode(valid.copyOf().apply { this[14] = -1 }))
        assertNull(decode(valid.copyOf().apply { this[19] = 4 }))
        assertNull(decode(valid.copyOf().apply { this[5] = -128 }))
        assertNull(decode(valid.copyOf().apply { this[20] = 9 }))
    }

    @Test fun oversizedTagsStopAtHeaderAndFrameSizeIsBounded() {
        val data = byteArrayOf(3) + "eng\u0000test".toByteArray()
        val header = tag(4, data).copyOf(6)
        for (length in listOf(size(1_048_577), size(0), byteArrayOf(-1, 0, 0, 1))) {
            val stream = ByteArrayInputStream(header + length + data)
            assertNull(embeddedLyrics(stream))
            assertEquals(data.size, stream.available())
        }
        assertNull(decode(tag(3, data + ByteArray(256 * 1024))))
    }
}
