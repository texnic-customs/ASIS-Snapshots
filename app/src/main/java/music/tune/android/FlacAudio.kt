package music.tune.android

import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.Locale
import kotlin.math.roundToInt

internal const val FLAC_UNAVAILABLE = -417
internal fun flacUnavailable() = MusicError("Для этого трека нет подтверждённой версии FLAC", FLAC_UNAVAILABLE)

internal enum class FlacMode { ANY, PREFER, STRICT }

internal fun flacMode(wave: Boolean, mode: String?, pure: Boolean): FlacMode = when {
    pure || (wave && mode == "strict") -> FlacMode.STRICT
    wave && mode == "prefer" -> FlacMode.PREFER
    else -> FlacMode.ANY
}

internal data class AudioDetails(
    val codec: String,
    val bitDepth: Int? = null,
    val sampleRate: Int? = null,
    val kbps: Int? = null
) {
    val flac get() = codec == "FLAC" && bitDepth != null && sampleRate != null
    val label get() = listOfNotNull(
        codec, bitDepth?.let { "$it бит" },
        sampleRate?.let { "${String.format(Locale.ROOT, "%.3f", it / 1000.0).trimEnd('0').trimEnd('.')} кГц" },
        kbps?.let { "$it кбит/с" }
    ).joinToString(" · ")
}

/** Probe actual bytes, never a file suffix or an API quality tier. For FLAC we
 * require STREAMINFO and a compatible first frame with a valid header CRC. */
internal fun inspectAudio(file: File): AudioDetails? = try {
    RandomAccessFile(file, "r").use { source ->
        val head = ByteArray(12)
        source.readFully(head)
        when (val type = audioExtension(head)) {
            "flac", "m4a" -> FlacReader(source).read(type == "m4a")
            "wav" -> inspectWave(source)
            else -> type?.let { AudioDetails(it.uppercase(Locale.ROOT)) }
        }
    }
} catch (_: IOException) {
    null
} catch (_: IllegalArgumentException) {
    null
}

// Read RIFF chunks instead of assuming a fixed 44-byte header. Some competition
// tracks include cue points or metadata before the first block of samples.
private fun inspectWave(input: RandomAccessFile): AudioDetails? {
    fun le32() = Integer.reverseBytes(input.readInt()).toLong() and 0xffffffffL
    fun le16() = java.lang.Short.reverseBytes(input.readShort()).toInt() and 65535
    input.seek(4)
    val end = le32() + 8
    if (end > input.length()) return null
    var cursor = 12L
    var info: AudioDetails? = null
    var blocks = 0
    while (cursor + 8 <= end && ++blocks <= 4096) {
        input.seek(cursor)
        val type = input.readInt()
        val size = le32()
        if (cursor + 8 + size > end) return null
        when (type) {
            0x666d7420 -> { // fmt
                if (size < 16) return null
                val encoding = le16()
                val channels = le16()
                val hz = le32()
                val bytesPerSecond = le32()
                val align = le16()
                val bits = le16()
                if (channels !in 1..32 || hz !in 1L..768000L || align == 0) return null
                info = if (encoding in listOf(1,3) && bits in 1..64 && align == (bits+7)/8*channels &&
                    bytesPerSecond == hz*align) {
                    AudioDetails("WAV",bits,hz.toInt(),(bytesPerSecond * 8 / 1000).toInt())
                } else AudioDetails("WAV", sampleRate = hz.toInt())
            }
            0x64617461 -> if (size > 0) return info // data
        }
        cursor += 8 + size + size % 2
    }
    return null
}

/** Copy an unprotected source. For MP4, copy encoded FLAC frames, not
 * container bytes, and reconstruct a single native STREAMINFO block. */
internal fun writeFlac(file: File, out: OutputStream, check: () -> Unit = {}) {
    RandomAccessFile(file, "r").use { source ->
        val head = ByteArray(12)
        source.readFully(head)
        val type = audioExtension(head)
        if (type != "flac" && type != "m4a") throw flacUnavailable()
        try {
            val details = FlacReader(source).read(type == "m4a", out, check)
            if (details?.flac != true) throw flacUnavailable()
        } catch (_: IllegalArgumentException) {
            throw flacUnavailable()
        }
    }
}

private class FlacReader(private val input: RandomAccessFile) {
    private data class Box(val tag: String, val start: Long, val end: Long)
    private val length = input.length()
    private fun bytes(pos: Long, size: Int): ByteArray {
        require(pos >= 0 && size >= 0 && pos <= length - size)
        input.seek(pos)
        return ByteArray(size).also { input.readFully(it) }
    }
    private fun uint() = input.readInt().toLong() and 0xffff_ffffL

    private fun boxes(parent: Box, skip: Int = 0): List<Box> {
        val result = ArrayList<Box>()
        var pos = parent.start + skip
        while (pos < parent.end) {
            require(result.size < 2048 && pos <= parent.end - 8)
            input.seek(pos)
            val size = uint()
            val tag = String(ByteArray(4).also { input.readFully(it) }, Charsets.ISO_8859_1)
            val span = when (size) {
                1L -> input.readLong()
                0L -> parent.end - pos
                else -> size
            }
            require(span >= input.filePointer - pos && span <= parent.end - pos)
            result.add(Box(tag, input.filePointer, pos + span))
            pos += span
        }
        return result
    }

    private fun child(box: Box, tag: String) = boxes(box).singleOrNull { it.tag == tag } ?: throw flacUnavailable()

    fun read(mp4: Boolean, out: OutputStream? = null, check: () -> Unit = {}): AudioDetails? {
        if (!mp4) {
            val first = bytes(4, 4)
            require((first[0].toInt() and 127) == 0 && first[1].toInt() == 0 && first[2].toInt() == 0 && first[3].toInt() == 34)
            val info = bytes(8, 34)
            var offset = 42L
            var last = first[0] < 0
            var blocks = 0
            while (!last) {
                require(++blocks < 2048)
                input.seek(offset)
                val block = input.readInt()
                last = block < 0
                require((block ushr 24 and 127) in 1..126)
                offset += 4 + (block and 0xff_ffff)
                require(offset <= length)
            }
            val details = details(info, length - offset)
            require(validFrame(offset, length - offset, details))
            if (out != null) copy(0, length, out, check)
            return details
        }

        val root = boxes(Box("", 0, length))
        // Do not treat a file with another audio track as a FLAC-only file.
        if (root.any { it.tag == "moof" }) return null
        val moov = root.singleOrNull { it.tag == "moov" } ?: return null
        val audios = boxes(moov).filter { it.tag == "trak" }.map { child(it, "mdia") }.filter {
            val handler = child(it, "hdlr")
            handler.end - handler.start >= 12 && String(bytes(handler.start + 8, 4), Charsets.US_ASCII) == "soun"
        }
        val audio = audios.singleOrNull() ?: return null
        val table = child(child(audio, "minf"), "stbl")
        val desc = child(table, "stsd")
        val entry = boxes(desc, 8).singleOrNull() ?: return null
        if (entry.tag != "fLaC") return when (entry.tag) {
            "alac" -> AudioDetails("ALAC")
            "mp4a" -> AudioDetails("M4A")
            else -> null
        }
        val config = boxes(entry, 28).singleOrNull { it.tag == "dfLa" } ?: return null
        require(config.end - config.start >= 42)
        val head = bytes(config.start, 8)
        require(head[0].toInt() == 0 && (head[4].toInt() and 127) == 0 && head[5].toInt() == 0 &&
            head[6].toInt() == 0 && head[7].toInt() == 34)
        val info = bytes(config.start + 8, 34)
        val media = root.filter { it.tag == "mdat" }
        val chunks = boxes(table).singleOrNull { it.tag == "stco" || it.tag == "co64" } ?: return null
        val offsets = entries(chunks, if (chunks.tag == "co64") 8 else 4)
        fun nextOffset(): Long = if (chunks.tag == "co64") offsets.long else offsets.int.toLong() and 0xffff_ffffL
        val sizes = child(table, "stsz")
        require(sizes.end - sizes.start >= 12)
        input.seek(sizes.start + 4)
        val fixed = input.readInt()
        val count = input.readInt()
        require(fixed >= 0 && count in 1..500_000)
        val sizeTable = if (fixed > 0) null else {
            require(sizes.end - sizes.start >= 12 + 4L * count)
            ByteBuffer.wrap(bytes(sizes.start + 12, count * 4))
        }
        fun nextSize() = (sizeTable?.int ?: fixed).also { require(it in 6..0xff_ffff) }
        val map = entries(child(table, "stsc"), 12)
        var nextChunk = map.int
        require(nextChunk == 1)
        var perChunk = 0
        var total = 0L
        var samples = 0
        var chunkIndex = 0
        var lastEnd = 0L
        val format = details(info, 0)
        while (offsets.hasRemaining()) {
            val offset = nextOffset()
            require(offset >= lastEnd)
            if (++chunkIndex == nextChunk) {
                perChunk = map.int
                require(perChunk in 1..count && map.int == 1)
                nextChunk = if (map.hasRemaining()) map.int else Int.MAX_VALUE
                require(nextChunk > chunkIndex)
            }
            require(samples + perChunk <= count)
            var chunkSize = 0L
            repeat(perChunk) {
                val size = nextSize()
                if (samples++ == 0 || out != null) require(validFrame(offset + chunkSize, size.toLong(), format))
                chunkSize += size
            }
            require(media.any { offset >= it.start && offset <= it.end - chunkSize })
            if (out != null) {
                if (chunkIndex == 1) {
                    out.write(byteArrayOf(102, 76, 97, 67, 0x80.toByte(), 0, 0, 34))
                    out.write(info)
                }
                copy(offset, chunkSize, out, check)
            }
            total += chunkSize
            lastEnd = offset + chunkSize
        }
        require(samples == count && nextChunk == Int.MAX_VALUE)
        return details(info, total)
    }

    private fun entries(box: Box, entrySize: Int): ByteBuffer {
        require(box.end - box.start >= 8)
        input.seek(box.start + 4)
        val count = input.readInt()
        require(count in 1..500_000 && box.end - box.start >= 8L + count * entrySize)
        return ByteBuffer.wrap(bytes(box.start + 8, count * entrySize))
    }

    private fun details(info: ByteArray, audioBytes: Long): AudioDetails {
        val raw = ByteBuffer.wrap(info).getLong(10)
        val rate = (raw ushr 44).toInt()
        val depth = ((raw ushr 36) and 31).toInt() + 1
        val samples = raw and 0xf_ffff_ffffL
        require(rate in 1..655350 && depth in 4..32)
        val bitrate = if (samples > 0 && audioBytes > 0)
            (audioBytes * 0.008 * rate / samples).roundToInt().takeIf { it > 0 } else null
        return AudioDetails("FLAC", depth, rate, bitrate)
    }

    private fun validFrame(pos: Long, size: Long, format: AudioDetails): Boolean {
        if (size < 8) return false
        val head = bytes(pos, minOf(16L, size).toInt())
        fun byte(index: Int) = head[index].toInt() and 255
        if (byte(0) != 255 || byte(1) and 254 != 248 || byte(3) and 1 != 0 || byte(3) ushr 4 > 10) return false
        val block = byte(2) ushr 4
        val rate = byte(2) and 15
        val depth = intArrayOf(0, 8, 12, -1, 16, 20, 24, 32)[byte(3) ushr 1 and 7]
        if (block == 0 || rate == 15 || depth != 0 && depth != format.bitDepth) return false
        val first = byte(4)
        val digits = if (first < 128) 1 else Integer.numberOfLeadingZeros((first xor 255) shl 24)
        if (digits !in 1..7 || first >= 128 && digits == 1) return false
        val end = 4 + digits + (if (block == 6) 1 else if (block == 7) 2 else 0) +
            (if (rate == 12) 1 else if (rate == 13 || rate == 14) 2 else 0)
        if (end >= head.size || end + 3 >= size) return false
        for (i in 5 until 4 + digits) if (byte(i) and 192 != 128) return false
        var crc = 0
        for (i in 0 until end) {
            crc = crc xor byte(i)
            repeat(8) { crc = ((crc shl 1) xor if (crc and 128 != 0) 7 else 0) and 255 }
        }
        return crc == byte(end)
    }

    private val buffer by lazy { ByteArray(64 * 1024) }
    private fun copy(start: Long, amount: Long, out: OutputStream, check: () -> Unit) {
        input.seek(start)
        var remaining = amount
        while (remaining > 0) {
            check()
            val size = minOf(remaining, buffer.size.toLong()).toInt()
            input.readFully(buffer, 0, size)
            out.write(buffer, 0, size)
            remaining -= size
        }
    }
}
