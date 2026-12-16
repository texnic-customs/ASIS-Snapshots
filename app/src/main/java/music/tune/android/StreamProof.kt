package music.tune.android

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import java.nio.ByteBuffer
import kotlin.math.roundToInt

/** Evidence belongs to one resolution of a specific edition, never just a song id. */
internal class StreamProof {
    @Volatile var totalBytes = 0L
    @Volatile var header: FlacHeader? = null
    @Volatile var confirmed: ConfirmedStream? = null
}

internal data class ConfirmedStream(val label: String, val evidence: String)
internal data class FlacHeader(val rate: Int, val depth: Int, val channels: Int, val samples: Long)

/** Re-evaluate the *selected* format, even after a range request replaced
 * the proof object without a corresponding Media3 tracks-changed event. */
internal fun playingReport(declared: String?, selected: ConfirmedStream?): ConfirmedStream? {
    if (declared == null) return selected
    val provider = declared.endsWith("по данным сервиса")
    val localFlac = !provider && declared.startsWith("FLAC · ")
    if (selected != null) {
        if (!localFlac || !selected.label.startsWith("FLAC")) return selected
        val saved = declared.split(" · ")
        val current = selected.label.split(" · ")
        if (saved.any { value ->
                (value.endsWith("кГц") && selected.label.contains("кГц") ||
                    value.endsWith(" бит") && selected.label.contains(" бит")) && value !in current
            }) return selected
    }
    return ConfirmedStream(declared, when {
        provider -> "* Формат пока не подтверждён плеером"
        localFlac -> "Проверены заголовок и первый кадр FLAC"
        else -> ""
    })
}

// Native FLAC and Media3's FLAC-in-MP4 decoder configuration both start
// with fLaC, the STREAMINFO block header and 34 bytes of stream parameters.
internal fun flacHeader(data: ByteArray): FlacHeader? {
    if (data.size < 42) return null
    val b = ByteBuffer.wrap(data)
    if (b.int != 0x664c6143 || b.int and Int.MAX_VALUE != 34) return null
    val minBlock = b.short.toInt() and 65535
    val maxBlock = b.short.toInt() and 65535
    if (minBlock < 16 || maxBlock < minBlock) return null
    val fields = b.getLong(18)
    val rate = (fields ushr 44).toInt()
    val depth = ((fields ushr 36) and 31).toInt() + 1
    val channels = ((fields ushr 41) and 7).toInt() + 1
    if (rate !in 1..655350 || depth !in 4..32) return null
    return FlacHeader(rate, depth, channels, fields and 0xf_ffff_ffffL)
}

internal fun confirmStream(
    mime: String?, sampleRate: Int, channels: Int, averageBitrate: Int,
    header: FlacHeader?, totalBytes: Long, durationMs: Long,
): ConfirmedStream? {
    val flac = header?.takeIf { (sampleRate <= 0 || it.rate == sampleRate) &&
        (channels <= 0 || it.channels == channels) }
    // A selected compressed format wins over both the provider and a stale header.
    // Decoded PCM by itself says nothing about the encoding of the source.
    val codec = when (mime) {
        "audio/flac" -> "FLAC"
        "audio/raw" -> if (flac != null) "FLAC" else return null
        "audio/mpeg" -> "MP3"
        "audio/mp4a-latm", "audio/aac" -> "AAC"
        "audio/alac" -> "ALAC"
        "audio/vorbis" -> "Vorbis"
        "audio/opus" -> "Opus"
        else -> return null
    }
    val info = flac?.takeIf { codec == "FLAC" }
    val ms = if (info != null && info.samples > 0) 1000.0 * info.samples / info.rate else durationMs.toDouble()
    val estimate = if (totalBytes > 0 && ms > 0) (totalBytes * 8.0 / ms).roundToInt().takeIf { it in 1..100000 } else null
    val reported = (averageBitrate / 1000).takeIf { it > 0 }
    val label = AudioDetails(codec, info?.depth, info?.rate ?: sampleRate.takeIf { it > 0 },
        if (estimate == null) reported else null).label
    val proof = when {
        info != null && mime == "audio/flac" -> "Заголовок FLAC и декодер"
        info != null -> "Заголовок FLAC"
        else -> "Формат на входе декодера"
    }
    return ConfirmedStream(if (estimate != null) "$label · ≈ $estimate кбит/с" else label,
        if (estimate != null) "$proof. Средний битрейт по размеру и длительности" else proof)
}

/** Observe bytes already read by the player. No extra download, seek or URL storage. */
@OptIn(UnstableApi::class)
internal class StreamProbe(
    private val source: DataSource,
    private val lookup: (String, String) -> StreamProof?,
) : DataSource by source {
    private val prefix = ByteArray(42)
    private var filled = 0
    private var capture: StreamProof? = null

    override fun open(dataSpec: DataSpec): Long {
        capture = null
        filled = 0
        val length = source.open(dataSpec)
        val parts = dataSpec.uri.pathSegments
        if (parts.size == 2) {
            val proof = lookup(parts[0], parts[1])
            if (dataSpec.position == 0L) capture = proof
            // Unbounded range requests after a seek return the remaining size.
            if (dataSpec.length == C.LENGTH_UNSET.toLong() && length > 0 &&
                dataSpec.position in 0..(Long.MAX_VALUE - length)) proof?.totalBytes = dataSpec.position + length
        }
        return length
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val n = source.read(buffer, offset, length)
        val proof = capture ?: return n
        if (n > 0) {
            val count = minOf(n, prefix.size - filled)
            buffer.copyInto(prefix, filled, offset, offset + count)
            filled += count
            if (filled == prefix.size) {
                proof.header = flacHeader(prefix)
                capture = null
            }
        }
        return n
    }
}
