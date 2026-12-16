package music.tune.android

import org.json.JSONArray
import java.util.Locale
import kotlin.math.abs

// No account, stream, file name or recording identifier in the request.
internal object MogText {
    private const val SCRIPT = "<script type=\"application/ld+json\">"
    private const val ORIGINAL = "<pre class=\"lyrics-text\" id=\"lyrics-pre-original\""
    private const val CONTINUATION = "<pre class=\"lyrics-text\" "
    private const val MAX_BYTES = 1024 * 1024
    private val entity = Regex("""&(#x[0-9a-fA-F]{1,6}|#[0-9]{1,7}|amp|lt|gt|nbsp|quot|apos);""")
    private fun key(text: String) = text.trim().lowercase(Locale.ROOT).replace('ё','е')
    private val separators = Regex("""(?i)\s*[,;&+/×]\s*|\s+(?:feat\.?|ft\.?|featuring|x)\s+""")
    private fun names(input: String) = separators.split(input).map(::key).filter(String::isNotBlank).toSet()
    private data class Entry(val path: String, val durationMs: Long, val artist: String)
    private val album = mapOf(
        "туча" to Entry("miyagi-tucha", 184615L, "Miyagi"),
        "promises" to Entry("miyagi-onna-badvibes-promises", 203077L, "Miyagi & onna badvibes"),
        "дорога" to Entry("miyagi-mav-d-tumaniyo-doroga", 240000L, "Miyagi, Mav-d & TumaniYO"),
        "zatoichi" to Entry("miyagi-papillon-zatoichi", 237419L, "Miyagi & PAPILLON"),
        "руины" to Entry("endshpil-ruiny", 192000L, "Miyagi, Эндшпиль & TumaniYO"),
        "бездна" to Entry("miyagi-endshpil-mav-d-bezdna", 240000L, "Miyagi, Эндшпиль & Mav-d"),
        "нутро" to Entry("miyagi-ollane-tumaniyo-nutro", 259385L, "Miyagi, Ollane & TumaniYO"),
        "larusso" to Entry("miyagi-onna-badvibes-larusso", 187846L, "Miyagi & onna badvibes"),
        "плотный" to Entry("miyagi-mav-d-bufo-plotnyy", 183692L, "Miyagi, Mav-d & Bufo"),
        "donations" to Entry("miyagi-onna-badvibes-badta-donations", 195692L, "Miyagi, onna badvibes & badta"),
        "сети" to Entry("miyagi-daena-hloy-seti", 182769L, "Miyagi, даена & Hloy"),
        "stalker" to Entry("miyagi-kadi-stalker", 162231L, "Miyagi & KADI"),
        "костры" to Entry("miyagi-castle-kostry", 241615L, "Miyagi & Castle"),
        "на дне" to Entry("miyagi-endshpil-na-dne", 215538L, "Miyagi & Эндшпиль"),
        "15" to Entry("miyagi-endshpil-matrang-15", 270923L, "Miyagi, Эндшпиль & MATRANG"),
        "память" to Entry("miyagi-pamyat", 167889L, "Miyagi"),
    )

    private fun entry(track: Track): Entry? {
        if (lyricsQuery(track) == null || track.duration <= 0L) return null
        val title = track.album?.title.orEmpty().trim()
        if (title.isNotEmpty() && key(title) != "suspense") return null
        val release = album[key(track.title)] ?: return null
        if (abs(release.durationMs - track.duration) > 3000L) return null
        val credited = names(release.artist)
        val actual = track.artists.flatMap { names(it.title) }.toSet()
        if ("miyagi" !in actual || !credited.containsAll(actual) || (title.isEmpty() && actual != credited)) return null
        return release
    }
    fun isAlbumTrack(track: Track) = entry(track) != null

    private val latin = "a b v g d e zh z i y k l m n o p r s t u f h ts ch sh sch _ y _ e yu ya".split(' ')
    private fun slug(raw: String) = buildString {
        for (c in key(raw)) when (c) {
            in 'а'..'я' -> latin[c-'а'].takeUnless { it=="_" }?.let { append(it) }
            in 'a'..'z', in '0'..'9' -> append(c)
            else -> if (isNotEmpty() && last()!='-') append('-')
        }
    }.trimEnd('-')

    fun url(track: Track): String? {
        val q = lyricsQuery(track) ?: return null
        if (track.duration <= 0 || track.artists.size !in 1..5 || track.artists.any {
                PersonalSongs.privateArtist(it.id) || lyricsQuery(track.copy(artists=listOf(it))) == null
            }) return null
        val path = entry(track)?.path ?: run {
            if (track.album?.title.isNullOrBlank() || key(track.album?.title.orEmpty()) == "suspense" ||
                track.unavailable || track.id.toLongOrNull()?.let { it > 0L } != true ||
                key(q.title) in album && track.artists.any { key(it.title) == "miyagi" }) return null
            val parts = track.artists.map { slug(it.title) } + slug(q.title)
            if (parts.any(String::isBlank)) return null
            parts.joinToString("-")
        }
        return if (path.length in 3..220) "https://mogtext.com/song/$path/" else null
    }

    private fun unescape(raw: String) = entity.replace(raw) { match ->
        when (val code = match.groupValues[1]) {
            "amp" -> "&"
            "apos" -> "'"
            "quot" -> "\""
            "nbsp" -> " "
            "gt" -> ">"
            "lt" -> "<"
            else -> {
                val n = if (code.startsWith("#x")) code.drop(2).toIntOrNull(16) else code.drop(1).toIntOrNull()
                if (n != null && n in 32..0x10ffff && n !in 0xd800..0xdfff)
                    String(Character.toChars(n)) else ""
            }
        }
    }

    fun parse(track: Track, html: String): LyricsText {
        val empty = LyricsText()
        val address = url(track) ?: return empty
        if (html.length > MAX_BYTES) return empty
        val schema = html.substringAfter(SCRIPT,"").substringBefore("</script>", "")
        if (schema.length !in 2..131072) return empty
        val rec = optional { JSONArray(schema).objects().firstOrNull {
            it.optString("@type") == "MusicRecording" && it.optString("url") == address
        } } ?: return empty
        val credited = names(rec.optJSONObject("byArtist")?.optString("name").orEmpty())
        val actual = track.artists.flatMap { names(it.title) }.toSet()
        if (key(rec.optString("name")) != key(track.title) || actual.isEmpty()) return empty
        val recordAlbum = key(rec.optJSONObject("inAlbum")?.optString("name").orEmpty())
        if (isAlbumTrack(track)) {
            if (recordAlbum != "suspense" || credited != names(entry(track)?.artist ?: return empty)) return empty
        } else {
            if (actual != credited) return empty
            val expected = key(track.album?.title.orEmpty())
            if (expected.isEmpty() || recordAlbum != expected) return empty
        }

        // Schema text is only a 500-character preview. Use all original blocks
        // in the same section and skip the ad between them, without a WebView.
        val offset = html.indexOf(ORIGINAL)
        if (offset < 0) return empty
        val end = html.indexOf("</section>",offset)
        if (end < 0) return empty
        val section = html.substring(offset,end)
        var start = 0
        val lines = mutableListOf<LyricsLine>()
        repeat(8) {
            val open = section.indexOf('>',start)
            val close = section.indexOf("</pre>",start)
            if (open < 0 || close <= open || close-open > 65536) return empty
            if (start > 0 && " id=" in section.substring(start,open)) return empty
            val raw = section.substring(open+1,close)
            if ('<' in raw) return empty
            unescape(raw).lineSequence().map { it.trim() }.filter { it.isNotBlank() }.forEach { line ->
                if (line.length > 900 || line.any { c -> c.isISOControl() && c != '\t' } || lines.size >= 800) return empty
                if (!(line.startsWith('[') && line.endsWith(']'))) lines += LyricsLine(null,line)
            }
            start = section.indexOf(CONTINUATION,close+6)
            if (start < 0) return if (lines.size < 2) empty else LyricsText(lines,source=LyricsSource.MOGTEXT)
        }
        return empty
    }

    fun find(track: Track, allowed: () -> Boolean): LyricsText {
        val address = url(track) ?: return LyricsText()
        if (!allowed()) return LyricsText()
        return optional {
            val conn = secureConnection(address)
            try {
                conn.instanceFollowRedirects = false
                conn.useCaches = false
                conn.connectTimeout = 5000
                conn.readTimeout = 6000
                conn.setRequestProperty("User-Agent","ASIS/" + BuildConfig.VERSION_NAME + " (https://github.com/texnic-customs/ASIS)")
                if (conn.responseCode != 200 || !allowed() ||
                    !conn.contentType.orEmpty().startsWith("text/html",ignoreCase=true)) return@optional null
                val bytes = conn.inputStream.use { stream ->
                    val dst = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    while (true) {
                        val count = stream.read(buffer)
                        if (count < 0) break
                        if (count == 0 || dst.size()+count > MAX_BYTES) return@optional null
                        dst.write(buffer,0,count)
                    }
                    dst.toString("UTF-8")
                }
                if (allowed()) parse(track,bytes) else null
            } finally { conn.disconnect() }
        } ?: LyricsText()
    }
}
