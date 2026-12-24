package music.tune.android

import org.json.JSONObject

internal const val NO_CAPPED_AUDIO = -418
internal const val CAPPED_REPLACEMENT = -419
internal const val NON_FLAC_REPLACEMENT = -420
internal fun Int.requiresAudioChoice() = this == NO_CAPPED_AUDIO || this == CAPPED_REPLACEMENT || this == NON_FLAC_REPLACEMENT

internal enum class AudioChoice { ALLOW_ONCE, ORIGINAL_ONCE, SKIP }

internal data class AudioConflict(
    val track: Track, val status: Int, val message: String, val respond: (AudioChoice) -> Unit
)

internal fun noCappedAudio(limit: Int) = MusicError("Нет версии до $limit кбит/с", NO_CAPPED_AUDIO)

/** Match the recording revision, not just its song ID or a legacy "alternate" flag. */
internal fun currentReplacement(
    row: JSONObject, url: String?, revision: String?, durationMs: Long?, savedDurationMs: Long,
): Boolean {
    if (url == null || row.text("audioEdition") != AudioEdition.ALTERNATE.name ||
        row.text("audioSourceUrl") != url || row.text("audioRev") != revision) return false
    val duration = row.optLong("audioDurationMs").takeIf { it > 0 } ?: savedDurationMs
    return duration <= 0 || durationMs == null || durationMs <= 0 || kotlin.math.abs(durationMs - duration) <= 2_000L
}

/** Network policy takes precedence for this play only. Do not mutate quality, Pure Audio or the saved edition. */
internal data class PlaybackPolicy(val preference: String, val limit: Int?, val flac: FlacMode) {
    fun edition(manual: Boolean, hasAlternate: Boolean): AudioEdition = when {
        preference == "original" -> AudioEdition.ORIGINAL
        manual -> AudioEdition.LOCAL
        preference == "alternate" || hasAlternate -> AudioEdition.ALTERNATE
        else -> AudioEdition.ORIGINAL
    }

    // Strict playback still verifies the actual codec in findFlac, including local files.
    inline fun useDownload(requested: AudioEdition, saved: AudioEdition?, current: () -> Boolean): Boolean =
        flac != FlacMode.STRICT && matchingDownload(requested, saved, automatic = false, offline = false) &&
            (requested != AudioEdition.ALTERNATE || current())

    fun probeFlac(edition: AudioEdition) = flac == FlacMode.STRICT ||
        (flac == FlacMode.PREFER && edition == AudioEdition.ORIGINAL)

    companion object {
        fun resolve(preference: String, limit: Int?, flac: FlacMode, choice: AudioChoice?) = PlaybackPolicy(
            if (choice == AudioChoice.ORIGINAL_ONCE) "original" else preference,
            limit.takeUnless { choice == AudioChoice.ALLOW_ONCE },
            if (limit != null || choice == AudioChoice.ALLOW_ONCE) FlacMode.ANY else flac
        )
    }
}

internal const val DEFAULT_TRAFFIC_LIMIT = 150
internal const val TRAFFIC_KEY = "trafficKbps:"

// A negative value remembers the chosen number while disabled. One atomic write, one player reload.
internal fun trafficSetting(value: String, enabled: Boolean): Int? =
    value.trim().toIntOrNull()?.takeIf { it > 0 }?.let { if (enabled) it else -it }

internal fun MusicStore.trafficKey(uid: String) = TRAFFIC_KEY + digest(uid)
internal val MusicStore.trafficLimit: Int?
    get() = profile.value?.uid?.let { preferences.getInt(trafficKey(it), -DEFAULT_TRAFFIC_LIMIT) }?.takeIf { it > 0 }

/** Full file size includes tags and container overhead. Round up so an over-limit VBR file never rounds down. */
internal fun fileKbps(bytes: Long?, durationMs: Long?): Int? {
    if (bytes == null || bytes !in 1..Long.MAX_VALUE / 8 || durationMs == null || durationMs <= 0) return null
    return ((bytes * 8 - 1) / durationMs + 1).takeIf { it <= Int.MAX_VALUE }?.toInt()
}

/** get-file-info uses kbit/s. A missing or zero rate (common with FLAC) is unknown.
 * A quality name is never a rate. Prefer a higher declared peak or exact file average. */
internal fun reportedKbps(info: JSONObject): Int? {
    fun number(name: String) = info.opt(name)?.toString()?.toLongOrNull()?.takeIf { it > 0 }
    val values = listOfNotNull(
        number("bitrate"), number("bitrateInKbps"), number("peakBitrateInKbps"),
        number("bitrateInBps")?.let { (it - 1) / 1000 + 1 },
        fileKbps(number("size"), number("durationMs"))?.toLong()
    )
    return values.maxOrNull()?.takeIf { it <= Int.MAX_VALUE }?.toInt()
}

internal fun Stream.labelWithRate(): String? {
    val codecLabel = streamLabel(codec)
    if (kbps == null) return codecLabel
    return listOfNotNull(codecLabel?.substringBefore(" · "), "$kbps кбит/с", "по данным сервиса").joinToString(" · ")
}

internal fun cappedReplacement(urls: List<String>, limit: Int?, durationMs: Long?, size: (String) -> Long?): Stream {
    if (limit == null) return Stream(urls)
    val candidates = urls.map { url -> Stream(listOf(url), kbps = fileKbps(size(url), durationMs)) }
    return bestUnderLimit(candidates, limit) ?: throw MusicError(
        "Полная версия превышает $limit кбит/с или её битрейт неизвестен", CAPPED_REPLACEMENT)
}

internal fun bestUnderLimit(candidates: List<Stream>, limit: Int): Stream? = candidates
    .filter { it.kbps != null && it.kbps in 1..limit && it.quality?.contains("preview") != true }
    .maxByOrNull { it.kbps!! }

/** Probe metadata only. The server may silently upgrade lq to nq, or return different MP3 and AAC rates.
 * Stop when no better result is possible. Never try to infer a file's bitrate by downloading its body. */
internal fun selectCappedAudio(limit: Int, request: (quality: String, transport: String, onlyMp3: Boolean) -> Stream): Stream {
    val candidates = mutableListOf<Stream>()
    fun probe(quality: String, onlyMp3: Boolean): Stream? {
        for (transport in listOf("raw", "encraw")) {
            try {
                return request(quality, transport, onlyMp3).also { candidates.add(it) }
            } catch (error: MusicError) {
                if (error.status !in listOf(200, 400, 403, 404, 422)) throw error
                if (error.status == 400 || error.status == 422) break
            }
        }
        return null
    }
    for (quality in listOf("lq", "nq", "hq", "lossless")) {
        val mixed = probe(quality, false)
        if (mixed?.kbps == limit && mixed.quality?.contains("preview") != true) return mixed
        if (mixed?.codec != "mp3" && (quality == "lq" || quality == "hq")) {
            val mp3 = probe(quality, true)
            if (mp3?.kbps == limit && mp3.quality?.contains("preview") != true) return mp3
        }
    }
    return bestUnderLimit(candidates, limit) ?: throw noCappedAudio(limit)
}
