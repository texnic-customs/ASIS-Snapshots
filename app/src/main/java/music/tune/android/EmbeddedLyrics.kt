package music.tune.android

import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream

private const val MAX_TAG_BYTES = 1024 * 1024
private const val MAX_USLT_BYTES = 256 * 1024

private fun ByteArray.tagSize(at: Int, syncSafe: Boolean): Int {
    var size = 0
    for (i in at until at + 4) {
        val b = this[i].toInt() and 255
        if (syncSafe && b > 127) return -1
        size = (size shl (if (syncSafe) 7 else 8)) or b
    }
    return size
}

/** Read one bounded, plain ID3v2.3/2.4 tag. The caller owns the stream.
 * Skip unsupported ID3 features rather than interpreting encoded data as lyrics. */
internal fun embeddedLyrics(input: InputStream): LyricsText? {
    val stream = DataInputStream(input)
    val version: Int
    val tag: ByteArray
    try {
        val header = ByteArray(10)
        stream.readFully(header)
        if (String(header, 0, 3, Charsets.US_ASCII) != "ID3") return null
        version = header[3].toInt()
        if (version !in 3..4 || header[4].toInt() != 0 || header[5].toInt() != 0) return null
        val length = header.tagSize(6, syncSafe = true)
        if (length !in 10..MAX_TAG_BYTES) return null
        tag = ByteArray(length)
        stream.readFully(tag)
    } catch (_: IOException) {
        return null
    }

    var pos = 0
    repeat(512) {
        if (tag.size - pos < 10) return null
        val name = String(tag, pos, 4, Charsets.US_ASCII)
        if (name.any { it !in 'A'..'Z' && it !in '0'..'9' }) return null
        val size = tag.tagSize(pos + 4, syncSafe = version == 4)
        val plain = tag[pos + 9].toInt() == 0
        pos += 10
        if (size !in 1..(tag.size - pos)) return null
        if (name == "USLT" && plain && size in 6..MAX_USLT_BYTES) {
            parseUslt(tag, pos, size)?.let { return it }
        }
        pos += size
    }
    return null
}

private fun parseUslt(bytes: ByteArray, start: Int, size: Int): LyricsText? {
    val charset = when (bytes[start].toInt()) {
        0 -> Charsets.ISO_8859_1
        1 -> Charsets.UTF_16
        2 -> Charsets.UTF_16BE
        3 -> Charsets.UTF_8
        else -> return null
    }
    // Encoding byte, three language bytes, then descriptor + NUL + text.
    // Split only after decoding: a UTF-16 separator must be code-unit aligned.
    val content = String(bytes, start + 4, size - 4, charset)
    val text = content.substringAfter('\u0000', "").trimEnd('\u0000').removePrefix("\ufeff")
    return try {
        privateLyrics(text).copy(source = LyricsSource.EMBEDDED)
    } catch (_: MusicError) {
        null
    }
}
