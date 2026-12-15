package music.tune.android

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class FlacAudioTest {
    private fun bytes(hex: String) = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    // Two 192-sample silent stereo frames with real CRC8 and CRC16 values.
    private val first = bytes("fff8191800ed0000000000009bba")
    private val second = bytes("fff8191801ea0000000000000ccf")
    private val info = ByteBuffer.allocate(34).putShort(192).putShort(192).apply {
        putLong(10, (44_100L shl 44) or (1L shl 41) or (15L shl 36) or 384L)
    }.array()
    private val native = "fLaC".toByteArray() + bytes("80000022") + info + first + second
    private fun ints(vararg n: Int): ByteArray {
        val result = ByteBuffer.allocate(4 * n.size)
        for (x in n) result.putInt(x)
        return result.array()
    }
    private fun box(name: String, body: ByteArray) = ints(body.size + 8) + name.toByteArray() + body
    private fun mp4(tag: String = "fLaC", offset: Int = 0, wide: Boolean = false): ByteArray {
        val ftyp = box("ftyp", "isom".toByteArray())
        val media = box("mdat", first + bytes("01020304") + second)
        val start = ftyp.size + 8 + offset
        val next = start + 4 + first.size
        val codec = box("dfLa", ints(0) + bytes("80000022") + info)
        val entry = box(tag, ByteArray(28) + codec)
        val offsets = if (wide) box("co64", ints(0, 2, 0, start, 0, next)) else box("stco", ints(0, 2, start, next))
        val table = box("stsd", ints(0, 1) + entry) + offsets +
            box("stsc", ints(0, 1, 1, 1, 1)) + box("stsz", ints(0, 0, 2, first.size, second.size))
        val mdia = box("hdlr", ints(0, 0) + "soun".toByteArray()) + box("minf", box("stbl", table))
        return ftyp + media + box("moov", box("trak", box("mdia", mdia)))
    }

    private fun withAudio(data: ByteArray, block: (File) -> Unit) {
        val file = File.createTempFile("probe-", ".flac")
        try {
            file.writeBytes(data)
            block(file)
        } finally {
            file.delete()
        }
    }

    @Test fun nativeFlacHasStreamInfoAndIsByteForByteIdenticalAfterExport() {
        withAudio(native) {
            val result = requireNotNull(inspectAudio(it))
            assertTrue(result.flac)
            assertEquals(44_100, result.sampleRate)
            assertEquals(16, result.bitDepth)
            assertTrue(result.label.contains("44.1 кГц"))
            val out = ByteArrayOutputStream()
            writeFlac(it, out)
            assertArrayEquals(native, out.toByteArray())
        }
    }

    @Test fun unpacksOnlyFlacFramesWithoutInterleavedDataOrLossyReencoding() {
        for (wide in listOf(false, true)) withAudio(mp4(wide = wide)) {
            assertTrue(inspectAudio(it)?.flac == true)
            val out = ByteArrayOutputStream()
            writeFlac(it, out)
            assertArrayEquals(native, out.toByteArray())
        }
    }

    @Test fun rejectsSpoofedExtensionsWrongCodecInvalidFrameAndOutOfBoundsOffsets() {
        val wrongCrc = native.copyOf().also { it[47] = 0 }
        val fake = "ID3 ".toByteArray() + native
        for (bad in listOf(wrongCrc, fake, mp4("mp4a"), mp4("enca"), mp4(offset = -8), mp4(offset = 1000),
            native.copyOf(44), mp4().copyOf(65))) withAudio(bad) {
            assertFalse(inspectAudio(it)?.flac == true)
            assertThrows(java.io.IOException::class.java) { writeFlac(it, ByteArrayOutputStream()) }
        }
        assertFalse(AudioDetails("FLAC").flac)
        assertNull(streamLabel("unknown"))
    }

    @Test fun strictWaveNeverLeaksToManualPlaybackAndPureCoversEverySource() {
        assertEquals(FlacMode.ANY, flacMode(true, "any", false))
        assertEquals(FlacMode.ANY, flacMode(false, "strict", false))
        assertEquals(FlacMode.PREFER, flacMode(true, "prefer", false))
        assertEquals(FlacMode.STRICT, flacMode(true, "strict", false))
        assertEquals(FlacMode.STRICT, flacMode(false, "any", true))
        assertEquals(FlacMode.STRICT, flacMode(true, "prefer", true))
    }
}
