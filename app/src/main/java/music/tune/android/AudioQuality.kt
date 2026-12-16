package music.tune.android

import java.io.IOException
import java.net.URI
import org.json.JSONObject

private val formatName = Regex("[a-z0-9._-]{1,40}")

/** Display a remote codec as a provider hint, never as measured FLAC. */
internal fun streamLabel(codec: String?): String? {
    val name = when (codec) {
        "flac", "flac-mp4" -> "FLAC"
        "alac", "alac-mp4" -> "ALAC"
        "mp3" -> "MP3"
        "aac", "aac-mp4" -> "AAC"
        "he-aac", "he-aac-mp4" -> "HE-AAC"
        else -> return null
    }
    return "$name · по данным сервиса"
}

/** Missing codec information is unknown, not an indication of MP3 or FLAC. */
internal fun parseOriginalAudio(info: JSONObject): Stream {
    val urls = (listOf(info.opt("url")) + info.arr("urls").items())
        .filterIsInstance<String>().map { it.trim() }.filter { url ->
            val uri = optional { URI(url) }
            uri != null && uri.scheme == "https" && !uri.host.isNullOrEmpty() &&
                uri.rawUserInfo == null && uri.rawFragment == null
        }.distinct()
    if (urls.isEmpty()) throw MusicError("Яндекс не дал файл трека", 200)
    fun format(field: String) = (info.opt(field) as? String)?.trim()?.lowercase()?.takeIf(formatName::matches)
    val key = info.text("key")
    if (key != null && !validAudioKey(key)) throw MusicError("Яндекс прислал неподдерживаемый ключ аудиофайла", 200)
    return Stream(urls, key, format("codec"), format("quality"), reportedKbps(info))
}

private val losslessCodecs = setOf("flac", "flac-mp4", "alac", "alac-mp4")
private fun Stream.lossless() = if (codec == null) quality == "lossless" else codec in losslessCodecs

/** Different server transports may provide different codecs for the same
 * quality request. Only probe the second transport when it could improve
 * maximum quality, or if the first response has no usable file. */
internal fun selectOriginalAudio(quality: String, request: (String) -> Stream): Stream {
    val raw = try {
        request("raw")
    } catch (error: MusicError) {
        if (error.status == 0 || error.status == 401 || error.status == 429) throw error
        return request("encraw")
    }
    if (quality != "lossless" || raw.lossless()) return raw
    val candidate = try {
        request("encraw")
    } catch (error: IOException) {
        if (error is MusicError && error.status == 401) throw error
        return raw
    }
    return if (candidate.lossless()) candidate else raw
}

/** A container alone cannot distinguish AAC from FLAC in an MP4 file.
 * Store separate facts, never CDN URLs, audio keys or a guessed codec. */
internal data class SavedAudioFormat(
    val container: String, val requested: String? = null, val codec: String? = null, val quality: String? = null
) {
    fun writeTo(row: JSONObject) {
        row.put("audioContainer", container)
        row.put("audioRequestedQuality", requested)
        row.put("audioCodec", codec)
        row.put("audioQuality", quality)
    }

    companion object {
        fun read(row: JSONObject): SavedAudioFormat? = row.text("audioContainer")?.let {
            SavedAudioFormat(it, row.text("audioRequestedQuality"), row.text("audioCodec"), row.text("audioQuality"))
        }

        fun of(container: String, edition: AudioEdition, requested: String, source: Stream?): SavedAudioFormat {
            val original = edition == AudioEdition.ORIGINAL
            val codec = when (container) {
                "mp3", "flac", "aac" -> container
                "m4a" -> if (original) source?.codec else null
                else -> null
            }
            val quality = source?.quality?.takeIf {
                original && (it != "lossless" || codec == null || codec in losslessCodecs)
            }
            return SavedAudioFormat(container, requested.takeIf { original }, codec, quality)
        }
    }
}
