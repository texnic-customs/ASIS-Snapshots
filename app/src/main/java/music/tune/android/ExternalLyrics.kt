package music.tune.android

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URI
import java.net.URLEncoder
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

internal data class LyricsHit(val id: String?, val title: String, val artist: String, val seconds: Int)

private fun encode(text: String) = URLEncoder.encode(text, "UTF-8")

// Keep the outbound data model deliberately narrower than Track. Durations,
// album names, provider IDs and user-specific tags are never part of a URL.
internal data class LyricsQuery(val artist: String, val title: String) {
    val lrclibPath get() = "/api/search?track_name=" + encode(title) + "&artist_name=" + encode(artist)
    val exactPath get() = lrclibPath.replaceFirst("/api/search?", "/api/get?")
    // Same two public fields, different index. Never include IDs.
    val retryPath get() = "/api/search?q=" + encode("$artist " + lyricTitle(title))
    val words get() = "$artist $title"
}

// Measure bytes from the decoded HTTP stream, not compressed Content-Length or
// UTF-16 character count. Large LRCLIB search results include word-timing data.
internal fun readLyricsPayload(stream: InputStream, lrclibSearch: Boolean): String? {
    val limit = if (lrclibSearch) 2 * 1024 * 1024 else 512 * 1024
    val bytes = ByteArrayOutputStream(8192)
    val buffer = ByteArray(8192)
    while (true) {
        val count = stream.read(buffer, 0, minOf(buffer.size, limit - bytes.size() + 1))
        if (count < 0) return bytes.toString("UTF-8")
        if (count == 0 || count > limit - bytes.size()) return null
        bytes.write(buffer,0,count)
    }
}

internal fun lyricsQuery(track: Track): LyricsQuery? {
    if (PersonalSongs.imported(track.id) || track.uploaded || track.isPodcastEpisode) return null
    val artist = track.artists.firstOrNull()?.title?.trim() ?: return null
    val title = track.title.trim()
    if (listOf(artist, title).any {
            it.isBlank() || it.length > 256 || "://" in it || it.any(Char::isISOControl) ||
                SearchAliases.privateQuery(it)
        }) return null
    return LyricsQuery(artist, title)
}

// Try a second *credited* artist only when the first query has no usable hit.
// Validate the second artist with the same private-file and metadata checks.
internal fun lyricsQueries(track: Track): List<LyricsQuery> {
    val primary = lyricsQuery(track) ?: return emptyList()
    val second = track.artists.getOrNull(1)?.let { artist ->
        if (PersonalSongs.privateArtist(artist.id)) null else lyricsQuery(track.copy(artists=listOf(artist)))
    }
    val artists = listOfNotNull(primary,second).distinctBy { it.artist.lowercase(Locale.ROOT) }
    val alt = when (lyricTitle(primary.title).lowercase(Locale.ROOT)) {
        "5 минут назад" -> "Пять минут назад"
        "пять минут назад" -> "5 минут назад"
        else -> return artists
    }
    return artists + artists.map { it.copy(title = alt) }
}

internal fun geniusSearchUrl(track: Track): String? =
    lyricsQuery(track)?.let { "https://genius.com/search?q=" + encode(it.words) }

// Explicit request from the import form only. Do not opt private tracks into automatic lookups.
internal fun personalTextQuery(artist: String, title: String): LyricsQuery? {
    val parts = listOf(artist.trim(), title.trim())
    if (parts.any { s -> s.length !in 1..160 || s.any { it.isISOControl() || it == '/' || it == '\\' } ||
            s.contains("://") || SearchAliases.privateQuery(s) }) return null
    return LyricsQuery(parts[0], parts[1])
}

internal fun LyricsQuery.geniusPage() = "https://genius.com/search?q=" + encode(words)

// Back off without sleeping in the player's lookup coroutine. Never retry
// automatically, and keep a mirror's cooldown separate from lrclib.net.
internal fun lrclibRetryAt(header: String?, now: Long): Long {
    val value = header?.trim().orEmpty()
    val seconds = value.toLongOrNull()?.takeIf { it >= 0 }
    if (seconds != null) return now + seconds.coerceIn(1L, 86_400L) * 1000
    val date = if (value.length in 1..96) runCatching {
        ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
    }.getOrNull() else null
    return date?.coerceIn(now + 1000, now + 86_400_000) ?: (now + 60_000)
}

internal class ExternalLyrics(private val store: MusicStore) {
    private val retryAt = ConcurrentHashMap<String, Long>()
    private val prefs get() = store.preferences
    val enabled get() = prefs.getBoolean("lyricsExternal", true)
    private val netEase get() = enabled && prefs.getBoolean("lyricsNetEase", false)
    private val lrclib get() = enabled && prefs.getBoolean("lyricsLRCLIB", true)
    private val configuredMirror get() = prefs.getString("lyricsMirror", null)?.let(::lyricsMirror)
    private val mogText get() = enabled && prefs.getBoolean("lyricsMogText",false)
    private val always get() = enabled && prefs.getBoolean("lyricsAlways", false)
    val cacheKey get() = listOf(netEase, if (lrclib) "words-1" else "false", prefs.getBoolean("lyricsNetEaseFirst", false), configuredMirror, always).joinToString(":") + if (mogText) ":mogtext" else ""

    // A previous custom mirror needs its own explicit activation in Settings.
    // A tap on the LRCLIB prompt must never activate another destination.
    fun canOffer(track: Track) = !store.offline && !lrclib && configuredMirror == null && lyricsQuery(track) != null

    fun enableAutomatic(track: Track) {
        if (!canOffer(track)) return
        val edit = prefs.edit()
        if (!enabled) edit.putBoolean("lyricsNetEase", false)
            .putBoolean("lyricsAlways", false).putBoolean("lyricsOnDownload", false)
        edit.putBoolean("lyricsExternal", true).putBoolean("lyricsLRCLIB", true).apply()
    }

    val hasSources get() = lrclib || netEase || mogText
    fun allowLookup(inPlayer: Boolean) = hasSources && !store.offline && (inPlayer || prefs.getBoolean("lyricsOnDownload", false))

    fun find(track: Track, inPlayer: Boolean, current: () -> Boolean, retry: Boolean = false, missing: Boolean = true, yandex: () -> LyricsText): LyricsText {
        val query = lyricsQuery(track)
        val sources = buildList<() -> LyricsText> {
            add(yandex)
            if (query == null || !allowLookup(inPlayer)) return@buildList
            val preferNetEase = prefs.getBoolean("lyricsNetEaseFirst", false)
            fun allowed() = current() && allowLookup(inPlayer)
            val fromNetEase = {
                LyricsText(netEase(track) { allowed() && netEase }, source = LyricsSource.NETEASE)
            }
            if (preferNetEase && netEase) add(fromNetEase)
            if (lrclib) add { LyricsText(lrclib(track, query, retry) { allowed() && lrclib }, source = LyricsSource.LRCLIB) }
            if (!preferNetEase && netEase) add(fromNetEase)
        }
        val result = runCatching { selectLyrics(sources, always) }
        result.exceptionOrNull()?.let { error ->
            if (error !is Exception || error is kotlinx.coroutines.CancellationException ||
                error is MusicError && error.status == 401) throw error
        }
        if ((missing || retry) && result.getOrNull()?.lines.isNullOrEmpty() && query != null && mogText && current() && allowLookup(inPlayer)) {
            val backup = MogText.find(track) { current() && mogText && allowLookup(inPlayer) }
            if (backup.lines.isNotEmpty()) return backup
        }
        return result.getOrThrow()
    }

    fun personalDraft(query: LyricsQuery, duration: Long, uid: String): String? {
        fun allowed() = !store.offline && store.profile.value?.uid == uid
        val result = get(listOf("https://lrclib.net"), query.lrclibPath, allowed = ::allowed) as? JSONArray ?: return null
        if (!allowed()) return null
        val track = Track("", query.title, listOf(Card(Kind.ARTIST, "", query.artist)), duration = duration)
        val lines = matchLrclib(track, result)
        if (lines.isEmpty()) return null
        return editableLyrics(LyricsText(lines, source = LyricsSource.LOCAL).toCache("local"))
    }

    fun searchByLine(query: String): List<LyricsHit> =
        if (!netEase || query.trim().split(Regex("\\s+")).size < 2) emptyList() else searchNetEase(query, 1006).orEmpty()

    private fun get(hosts: List<String>, path: String, netease: Boolean = false, allowed: () -> Boolean): Any? {
        for (host in hosts) {
            if (!allowed()) return null
            if (!netease && (retryAt[host] ?: 0L) > System.currentTimeMillis()) continue
            val connection = optional { secureConnection(host + path) } ?: continue
            try {
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                connection.connectTimeout = 5_000
                connection.readTimeout = 6_000
                connection.setRequestProperty("User-Agent", "ASIS Android/${BuildConfig.VERSION_NAME} (https://github.com/texnic-customs/ASIS)")
                if (netease) connection.setRequestProperty("Referer", "https://music.163.com/")
                val code = connection.responseCode
                if (!netease && (code == 429 || code == 503)) {
                    retryAt[host] = lrclibRetryAt(connection.getHeaderField("Retry-After"), System.currentTimeMillis())
                    continue
                }
                if (code == 403 || code == 429 || code >= 500) continue
                if (code !in 200..299) return null
                val text = connection.inputStream.use {
                    readLyricsPayload(it, !netease && path.startsWith("/api/search?"))
                } ?: continue
                return optional { JSONTokener(text).nextValue() }
            } catch (_: java.io.IOException) {
                // Try the provider's next endpoint.
            } finally {
                connection.disconnect()
            }
        }
        return null
    }

    private fun lrclib(track: Track, query: LyricsQuery, retry: Boolean, allowed: () -> Boolean): List<LyricsLine> {
        val hosts = (listOfNotNull(configuredMirror) + "https://lrclib.net").distinct()
        return lookupPreferredLrclib(track,query,retry) { path ->
            if (allowed()) get(hosts, path, allowed = allowed) else null
        }
    }

    private fun netEase(track: Track, allowed: () -> Boolean): List<LyricsLine> {
        val attempted = mutableSetOf<String>()
        for (query in lyricsQueries(track)) {
            if (!allowed()) break
            val candidates = searchNetEase(query.words, 1, allowed) ?: break
            val matching = candidates.filter { lyricsMatch(track, it) && lyricsTimingsMatch(track.duration, it.seconds) }
                .sortedBy { abs(track.duration - it.seconds * 1000L) }
            for (hit in matching) {
                val id = hit.id?.takeIf { it.isNotBlank() && it.all(Char::isDigit) } ?: continue
                if (!attempted.add(id)) continue
                if (attempted.size > 3) return emptyList()
                val result = get(NETEASE, "/api/song/lyric?id=$id&lv=1", true, allowed) as? JSONObject ?: continue
                val lines = externalLines(result.obj("lrc").text("lyric"))
                if (lines.any { it.position != null && it.text.isNotBlank() }) return lines
            }
        }
        return emptyList()
    }

    private fun searchNetEase(query: String, type: Int, allowed: () -> Boolean = { netEase && !store.offline }): List<LyricsHit>? {
        val payload = get(NETEASE, "/api/search/get?s=${encode(query)}&type=$type&limit=8", true, allowed) as? JSONObject
            ?: return null
        return payload.obj("result").arr("songs").objects().mapNotNull { song ->
            val title = song.text("name") ?: return@mapNotNull null
            val artist = song.arr("artists").objects().mapNotNull { it.text("name") }.joinToString(", ")
            if (artist.isBlank()) return@mapNotNull null
            LyricsHit(song.text("id"), title, artist, (song.optLong("duration") / 1000).toInt())
        }
    }

    companion object {
        private val NETEASE = listOf("https://music.163.com", "https://interface.music.163.com", "https://interface3.music.163.com")
    }
}

private val creditLabels = listOf(
    "lyrics", "lyricist", "composer", "composed", "written", "producer", "produced",
    "arranger", "arranged", "mixing", "mixed", "mastering", "текст", "слова", "музыка",
    "автор", "аранжировка", "сведение", "мастеринг"
)

private fun isCredit(line: String): Boolean {
    val text = line.trim()
    val separator = text.indexOfFirst { it == ':' || it == '：' }
    if (separator !in 1..24) return false
    val label = text.take(separator).trim().lowercase(Locale.ROOT)
    return label.any { it in '\u4E00'..'\u9FFF' } || creditLabels.any(label::startsWith)
}

internal fun LyricsText.usableLyrics(): LyricsText {
    val filtered = lines.filterNot { it.text.contains("текст доступен по подписке", ignoreCase = true) }
    return when {
        filtered.none { it.text.isNotBlank() } -> LyricsText()
        filtered.size == lines.size -> this
        else -> copy(lines = filtered)
    }
}

// Keep a good cache through transient failures. A manual retry may replace an
// equal-quality result, but never downgrade existing line or word timestamps.
internal fun lyricsRefreshNeeded(previous: LyricsText, retry: Boolean, offline: Boolean, localOnly: Boolean): Boolean =
    !offline && !localOnly && (retry || previous.usableLyrics().timing == LyricsTiming.PLAIN)

// A popular song can have twenty full transcripts in a single search response.
// Prefer one validated record. Keep the full search for alternate recordings,
// missing timecodes, unavailable records and mirrors without /api/get.
internal fun lookupPreferredLrclib(track: Track, query: LyricsQuery, retry: Boolean, fetch: (String) -> Any?): List<LyricsLine> {
    if (lyricsQuery(track) != query) return emptyList()
    val exact = fetch(query.exactPath) as? JSONObject
    val candidate = if (exact == null) LyricsText()
        else LyricsText(matchLrclib(track, JSONArray().put(exact))).usableLyrics()
    if (candidate.lines.isNotEmpty() && candidate.timing != LyricsTiming.PLAIN) return candidate.lines
    val others = lookupLrclib(track,query,retry) { fetch(it) as? JSONArray }
    return bestLyrics(candidate, LyricsText(others).usableLyrics()).lines
}

internal fun lookupLrclib(track: Track, query: LyricsQuery, retry: Boolean, fetch: (String) -> JSONArray?): List<LyricsLine> {
    val queries = lyricsQueries(track)
    if (queries.firstOrNull() != query) return emptyList()
    val paths = queries.map { it.lrclibPath } + listOfNotNull(query.retryPath.takeIf { retry || queries.size > 1 || MogText.isAlbumTrack(track) })
    var best = LyricsText()
    for (path in paths.distinct()) {
        val result = fetch(path) ?: break // respect network errors and Retry-After
        val found = LyricsText(matchLrclib(track,result)).usableLyrics()
        best = bestLyrics(best,found)
        if (best.lines.isNotEmpty() && (!retry || best.timing != LyricsTiming.PLAIN)) break
    }
    return best.lines
}

internal fun yandexLyricsFormats(fetch: (String) -> LyricsText): LyricsText {
    var error: Exception? = null
    for (format in listOf("LRC","TEXT")) {
        try {
            val text = fetch(format).usableLyrics()
            if (text.lines.isNotEmpty()) return text
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException || e is MusicError && e.status in setOf(401,429)) throw e
            if (e !is MusicError || e.status !in setOf(400,403,404)) error = e
        }
    }
    error?.let { throw it }
    return LyricsText()
}

// The first source is always Yandex. All others are lazy, opt-in fallbacks.
internal fun selectLyrics(sources: List<() -> LyricsText>, always: Boolean): LyricsText {
    var previous = LyricsText()
    var failure: Exception? = null
    for ((index, source) in sources.withIndex()) {
        val result = try { source() } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            if (index == 0 && error is MusicError && error.status == 401) throw error
            failure = error
            continue
        }
        val usable = result.usableLyrics()
        if (usable.lines.isEmpty()) continue
        val text = usable.copy(authors = result.authors.ifEmpty { previous.authors })
        if (text.timing != LyricsTiming.PLAIN && (index > 0 || !always)) return text
        if (previous.lines.isEmpty()) previous = text
    }
    if (previous.lines.isEmpty()) failure?.let { throw it }
    return previous
}

// External responses get the same line, character and encoding limits as files.
private fun externalLines(raw: String?): List<LyricsLine> =
    raw?.let { optional { privateLyrics(it).lines } }.orEmpty().filterNot { isCredit(it.text) }

internal fun matchLrclib(track: Track, results: JSONArray): List<LyricsLine> {
    val matches = results.objects().take(20).filter {
        !it.optBoolean("instrumental") && lyricsMatch(track, LyricsHit(
            null, it.text("trackName").orEmpty(), it.text("artistName").orEmpty(), it.optInt("duration")
        ))
    }.sortedBy {
        val seconds = it.optInt("duration")
        if (seconds > 0 && track.duration > 0) abs(track.duration - seconds * 1000L) else Long.MAX_VALUE
    }
    var plain = emptyList<LyricsLine>()
    var lines = emptyList<LyricsLine>()
    for (match in matches) {
        val sameRecording = lyricsTimingsMatch(track.duration, match.optInt("duration"))
        if (sameRecording && match.optBoolean("hasWordSync", true)) {
            val words = match.text("lyricsfile")?.let { lyricsfileWords(track, it) }.orEmpty().filterNot { isCredit(it.text) }
            if (words.any { it.words.isNotEmpty() }) return words
        }
        val timed = externalLines(match.text("syncedLyrics"))
        val stamped = timed.any { it.position != null && it.text.isNotBlank() }
        if (stamped && sameRecording) {
            if (timed.any { it.words.isNotEmpty() }) return timed
            if (lines.isEmpty()) lines = timed
        }
        if (plain.isEmpty()) {
            val unverified = externalLines(match.text("plainLyrics")).ifEmpty { if (stamped) timed else emptyList() }
            plain = LyricsText(unverified).withoutTiming().lines
        }
    }
    return lines.ifEmpty { plain }
}

// A loose duration match is useful for search, but not safe for synchronization.
internal fun lyricsTimingsMatch(durationMs: Long, seconds: Int): Boolean =
    durationMs > 0 && seconds > 0 && !lyricsDurationChanged(durationMs, seconds * 1000L)

internal fun lyricsMirror(input: String): String? {
    val clean = input.trim().trimEnd('/').takeIf(String::isNotEmpty) ?: return null
    val uri = optional { URI(if ("://" in clean) clean else "https://$clean") } ?: return null
    if (uri.scheme != "https" || uri.host == null || uri.rawUserInfo != null || uri.query != null || uri.fragment != null) return null
    return uri.toString()
}

private val trailingFeature = Regex("""(?i)\s+[\[(](?:feat\.?|ft\.?|featuring)\s+[^\[\]()]+[\])]\s*$""")
private fun lyricTitle(title: String) = title.replace(trailingFeature, "").trim()

internal fun lyricsMatch(track: Track, hit: LyricsHit): Boolean {
    fun clean(text: String) = text.lowercase(Locale.ROOT).replace('ё', 'е').replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()
    val duration = track.duration / 1000
    fun normalizedTitle(raw: String) = clean(lyricTitle(raw)).let {
        if (it == "пять минут назад") "5 минут назад" else it
    }
    val title = normalizedTitle(track.title)
    if (title.isBlank() || title != normalizedTitle(hit.title)) return false
    if (duration > 0 && hit.seconds > 0 && abs(duration - hit.seconds) > 8) return false
    val known = track.artists.map { clean(it.title) }.filter { it.isNotBlank() }.toSet()
    val name = clean(hit.artist)
    if (name.isBlank()) return false
    if (name in known) return true
    val credits = hit.artist.split(artistSeparator).map(::clean).filter { it.isNotBlank() }
    if (credits.size > 1 && credits.all { it in known }) return true
    // Some indexes concatenate credits without a delimiter. A partial artist
    // name (e.g. "Depo") or an unrelated guest is not enough to match.
    return known.any { first -> name.startsWith("$first ") && name.removePrefix("$first ") in known }
}

private val artistSeparator = Regex("""(?i)\s*[,;&+/×]\s*|\s+(?:feat\.?|ft\.?|featuring|x|и|and)\s+""")
