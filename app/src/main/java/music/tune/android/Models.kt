package music.tune.android

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

internal fun JSONObject.obj(name: String) = optJSONObject(name) ?: JSONObject()
internal fun JSONObject.arr(name: String) = optJSONArray(name) ?: JSONArray()
internal fun JSONObject.text(name: String): String? = opt(name).asId()
internal fun JSONArray.items(): List<Any?> = List(length()) { opt(it) }
internal fun JSONArray.objects() = items().filterIsInstance<JSONObject>()
internal fun Any?.asId(): String? = when (this) {
    is String -> takeIf(String::isNotBlank)
    is Number -> toString()
    else -> null
}

internal data class Track(
    val id: String,
    val title: String,
    val artists: List<Card> = emptyList(),
    val cover: String? = null,
    val duration: Long = 0,
    val album: Card? = null,
    val unavailable: Boolean = false,
    val explicit: Boolean = false,
    val alternate: Boolean = false,
    val batch: String? = null,
    val loudness: Double? = null,
    val peak: Double? = null,
    val fade: FadePoints? = null,
    val mixFade: FadePoints? = null,
    val mediaType: String? = null,
    val originalAvailable: Boolean? = null,
    val historyDate: String? = null,
    val historySource: String? = null,
    val addedAt: Long? = null,
    val uploaded: Boolean = false,
    val catalog: Boolean = false,
    val genres: List<String> = emptyList(),
    val year: Int? = null,
    val language: String? = null,
    val waveBpm: Float? = null,
    val waveEnergy: Float? = null,
    val similarArtists: List<String> = emptyList(),
    val markedAi: Boolean = false,
) {
    val artistText get() = artists.joinToString(", ") { it.title }
    val isPodcastEpisode get() = mediaType == "podcast_episode" || album?.isPodcast == true
    val fullId get() = album?.let { "$id:${it.id}" } ?: id
    val url get() = album?.let { "https://music.yandex.ru/album/${it.id}/track/$id" }
        ?: "https://music.yandex.ru/track/$id"

    fun withUploadedMetadata(title: String, artist: String) = copy(title = title,
        artists = listOf(artist).filter(String::isNotBlank).map { Card(Kind.ARTIST, "", it) })

    fun stored() = JSONObject().put("id", id).put("title", title).put("coverUri", cover)
        .put("durationMs", duration).put("available", !unavailable)
        .put("contentWarning", if (explicit) "explicit" else null)
        .put("alternate", alternate).put("catalog", catalog).put("batch", batch)
        .put("r128", JSONObject().put("i", loudness).put("tp", peak))
        .put("fade", fade?.stored()).put("mixFade", mixFade?.stored()).put("type", mediaType)
        .put("originalAvailable", originalAvailable)
        .put("historyDate", historyDate).put("historySource", historySource)
        .put("addedAt", addedAt)
        .put("trackSource", if (uploaded) "UGC" else null)
        .put("genres", if (genres.isNotEmpty()) JSONArray(genres) else null)
        .put("markedAi", markedAi)
        .put("year", year)
        .put("language", language)
        .put("waveBpm", waveBpm?.takeIf { it in 35f..240f })
        .put("waveEnergy", waveEnergy?.takeIf { it in 0f..1f })
        .put("similarArtists", if (similarArtists.isNotEmpty()) JSONArray(similarArtists) else null)
        .put("artists", JSONArray(artists.map { it.stored() }))
        .put("albums", JSONArray(listOfNotNull(album?.stored())))

    companion object {
        fun parse(
            data: JSONObject,
            alternate: Boolean = data.optBoolean("alternate"),
            batch: String? = data.text("batch"),
            catalog: Boolean = data.optBoolean("catalog"),
        ): Track? {
            val id = data.text("id") ?: return null
            val name = data.text("title") ?: return null
            val firstAlbum = data.arr("albums").optJSONObject(0)
            val album = firstAlbum?.let { Card.album(it, requireTitle = false) }
            val version = data.text("version")
            val genresList = buildList {
                data.arr("genres").items().mapNotNull { it as? String }.forEach { g ->
                    val code = g.trim().lowercase(Locale.ROOT)
                    if (code.isNotEmpty() && code !in this) add(code)
                }
                firstAlbum?.text("genre")?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }?.let { g ->
                    if (g !in this) add(g)
                }
            }
            val year = data.optInt("year", 0).takeIf { it > 0 }
                ?: firstAlbum?.optInt("year", 0)?.takeIf { it > 0 }
            val language = data.text("language")?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
            val similarArtists = data.arr("similarArtists").items().mapNotNull { it.asId() }
            return Track(
                id, if (version == null) name else "$name ($version)",
                data.arr("artists").objects().mapNotNull(Card::artist),
                data.text("coverUri") ?: album?.cover ?: data.text("ogImage") ?: firstAlbum?.text("ogImage"), data.optLong("durationMs").coerceAtLeast(0),
                album, !data.optBoolean("available", true) && !alternate && !catalog,
                data.text("contentWarning") == "explicit", alternate, batch,
                data.obj("r128").optDouble("i").takeIf(Double::isFinite), data.obj("r128").optDouble("tp").takeIf(Double::isFinite),
                FadePoints.parse(data.obj("fade")), FadePoints.parse(data.obj("mixFade")), data.text("type"),
                data.opt("originalAvailable") as? Boolean,
                data.text("historyDate"), data.text("historySource"),
                data.optLong("addedAt", 0).takeIf { it > 0 },
                data.text("trackSource")?.let { it == "UGC" } ?: id.any { !it.isDigit() },
                catalog = catalog,
                genres = genresList,
                year = year,
                language = language,
                similarArtists = similarArtists,
                waveBpm = data.optDouble("waveBpm").toFloat().takeIf { it in 35f..240f },
                waveEnergy = data.optDouble("waveEnergy").toFloat().takeIf { it in 0f..1f },
                markedAi = WaveTuning.isMarked(data),
            )
        }
    }
}

internal data class FadePoints(val inStart: Double, val inStop: Double, val outStart: Double, val outStop: Double) {
    fun stored() = JSONObject().put("inStart", inStart).put("inStop", inStop).put("outStart", outStart).put("outStop", outStop)

    companion object {
        fun parse(json: JSONObject): FadePoints? {
            val values = listOf("inStart", "inStop", "outStart", "outStop").map { json.optDouble(it) }
            if (values.any { !it.isFinite() || it < 0.0 } || values[1] < values[0] || values[3] <= values[2]) return null
            return FadePoints(values[0], values[1], values[2], values[3])
        }
    }
}

internal enum class Kind(val label: String) {
    ALBUM("Альбом"), ARTIST("Исполнитель"), PLAYLIST("Плейлист"), WAVE("Волна"), CLIP("Клип"), CONCERT("Концерт")
}

/** Keep the release calendar date of this edition even across a UTC day boundary. */
internal fun editionDate(value: JSONObject): String? {
    val raw=value.text("releaseDate").orEmpty().trim().substringBefore('T').substringBefore(' ')
    val ru=java.util.Locale.forLanguageTag("ru")
    val date=runCatching {
        when (raw.length) {
            10 -> java.time.LocalDate.parse(raw).takeIf { it.year > 0 }
                ?.format(java.time.format.DateTimeFormatter.ofPattern("d MMMM uuuu",ru))
            7 -> java.time.YearMonth.parse(raw).takeIf { it.year > 0 }
                ?.format(java.time.format.DateTimeFormatter.ofPattern("LLLL uuuu",ru))
            4 -> raw.toIntOrNull()?.takeIf { it in 1..9999 }?.toString()
            else -> null
        }
    }.getOrNull()
    return date ?: value.optInt("year",0).takeIf { it in 1..9999 }?.toString()
}

internal data class Card(
    val kind: Kind,
    val id: String,
    val title: String,
    val subtitle: String = "",
    val cover: String? = null,
    val owner: String? = null,
    val seeds: List<String> = emptyList(),
    val link: String? = null,
    val releaseType: String? = null,
    val eventDate: String? = null,
    val clipPlayerId: String? = null,
    val color: String? = null,
    val trackCount: Int = 0,
    val lookupArtist: Boolean = false,
) {
    val key get() = "${kind.name}:${owner.orEmpty()}:$id"
    val isPodcast get() = kind == Kind.ALBUM && releaseType == "podcast"
    val url: String? get() = when (kind) {
        Kind.ALBUM -> "https://music.yandex.ru/album/$id"
        Kind.ARTIST -> "https://music.yandex.ru/artist/$id"
        Kind.PLAYLIST -> "https://music.yandex.ru/users/$owner/playlists/$id"
        Kind.CLIP -> link ?: "https://music.yandex.ru/video?ids=$id"
        else -> link
    }

    fun stored() = JSONObject().put("id", id).put("title", title).put("name", title)
        .put("coverUri", cover).put("subtitle", subtitle).put("type", releaseType)

    fun cached() = stored().put("kind", kind.name).put("owner", owner)
        .put("seeds", JSONArray(seeds)).put("link", link).put("eventDate", eventDate)
        .put("clipPlayerId", clipPlayerId).put("color", color).put("trackCount", trackCount)
        .put("lookupArtist", lookupArtist)

    companion object {
        fun fromCache(data: JSONObject): Card? {
            val kind = Kind.entries.firstOrNull { it.name == data.text("kind") } ?: return null
            val id = data.text("id") ?: return null
            val title = data.text("title") ?: return null
            return Card(kind, id, title, data.text("subtitle").orEmpty(), data.text("coverUri"),
                data.text("owner"), data.arr("seeds").items().mapNotNull(Any?::asId), data.text("link"), data.text("type"),
                data.text("eventDate"), data.text("clipPlayerId"), data.text("color"), data.optInt("trackCount", 0),
                data.optBoolean("lookupArtist", false))
        }

        fun album(value: JSONObject, requireTitle: Boolean = true): Card? {
            val id = value.text("id") ?: return null
            val title = value.text("title") ?: if (requireTitle) return null else "Альбом"
            val date = editionDate(value)
            val credits = value.text("subtitle")?.split(" · ") ?: value.arr("artists").objects().mapNotNull { it.text("name") }
            val subtitle = if (date == null) credits.joinToString(" · ") else {
                val parts = credits.filterNot { it == date || it == value.text("year") || it == date.takeLast(4) }
                (parts + date).joinToString(" · ")
            }
            return Card(Kind.ALBUM, id, title, subtitle, value.text("coverUri") ?: value.obj("cover").text("uri"),
                releaseType = ArtistDiscography.releaseType(value,title),
                trackCount = value.optInt("trackCount",value.optInt("tracksCount",0)).takeIf { it > 0 }
                    ?: value.optJSONArray("volumes")?.items()?.sumOf { (it as? JSONArray)?.length() ?: 0 } ?: 0)
        }

        fun artist(value: JSONObject): Card? {
            val name = value.text("name") ?: return null
            return Card(Kind.ARTIST, value.text("id").orEmpty(), name, "Исполнитель",
                value.obj("cover").text("uri") ?: value.text("coverUri") ?: value.text("ogImage"))
        }

        fun playlist(value: JSONObject, fallbackOwner: String? = null): Card? {
            val (owner, id) = value.playlistIdentity(fallbackOwner) ?: return null
            return playlistDetails(value.optJSONObject("playlist") ?: value, owner, id)
        }

        private fun playlistDetails(value: JSONObject, owner: String, id: String): Card? {
            val title = value.text("title") ?: return null
            val cover = value.obj("cover")
            val count = value.optInt("trackCount", -1).takeIf { it >= 0 }
                ?: value.optJSONArray("tracks")?.length() ?: 0
            return Card(Kind.PLAYLIST, id, title, value.obj("owner").text("name") ?: "Плейлист",
                cover.text("uri") ?: cover.arr("itemsUri").opt(0).asId() ?: value.text("coverUri") ?: value.text("ogImage"),
                owner, trackCount = count)
        }

        fun wave(value: JSONObject, artistCard: Boolean = false): Card? {
            val wave = value.obj("wave")
            val title = value.text("title") ?: wave.text("name") ?: value.obj("artist").text("name")
                ?: value.obj("agent").text("name") ?: value.text("name")?.takeIf { artistCard } ?: return null
            val selection = ArtistStation.selection(value, title, artistCard)
            val seeds = selection.seeds
            if (seeds.isEmpty() && !selection.lookup) return null
            val color = value.obj("colors").text("average")
                ?: value.obj("agent").obj("cover").text("color")
                ?: wave.obj("colors").text("average")
                ?: value.obj("icon").text("backgroundColor")
                ?: value.text("backgroundColor")
            val cover = value.text("compactImageUrl")
                ?: value.obj("agent").obj("cover").text("uri")
                ?: value.text("imageUrl")
                ?: value.text("backgroundImageUrl")
            val key = if (selection.lookup) "artist-lookup:" + title else seeds.joinToString(",")
            return Card(Kind.WAVE, key, title, "", cover, seeds = seeds, color = color, lookupArtist = selection.lookup)
        }
    }
}

internal fun parseHexColor(raw: String?): Int? {
    val text = raw?.trim()?.takeIf(String::isNotEmpty) ?: return null
    val digits = text.removePrefix("#")
    return when (digits.length) {
        6 -> digits.toLongOrNull(16)?.let { (0xff000000L or it).toInt() }
        8 -> digits.toLongOrNull(16)?.toInt()
        else -> optional { android.graphics.Color.parseColor(text) }
    }
}

internal data class Shelf(val title: String, val cards: List<Card>)
internal fun formatConcertDate(value: String): String? {
    val day = optional { java.time.LocalDate.parse(value.substringBefore('T')) } ?: return null
    val date = day.format(java.time.format.DateTimeFormatter.ofPattern("d MMMM uuuu", Locale.forLanguageTag("ru")))
    val time = value.substringAfter('T', "").take(5)
        .takeIf { candidate -> optional { java.time.LocalTime.parse(candidate) } != null }
    return if (time == null) date else "$date · $time"
}
internal data class HomePage(val personal: List<Shelf> = emptyList(), val trends: List<Shelf> = emptyList(),
                             val recent: List<Track> = emptyList(), val chart: List<ChartEntry> = emptyList()) {
    val hasTrends get() = trends.isNotEmpty() || chart.isNotEmpty()
    val hasContent get() = personal.isNotEmpty() || hasTrends || recent.isNotEmpty()
}
internal data class MusicPage(
    val card: Card,
    val tracks: List<Track>,
    val shelves: List<Shelf> = emptyList(),
    val description: String? = null,
    val disks: List<Int> = emptyList(),
    val publicPlaylist: Boolean? = null,
    val latestRelease: Card? = null,
    val extraTracks: List<Track> = emptyList(),
)
internal sealed interface SearchBest {
    data class Song(val track: Track) : SearchBest
    data class Entry(val card: Card) : SearchBest
}
internal data class SearchResults(
    val tracks: List<Track>,
    val cards: List<Card>,
    val best: SearchBest? = null,
    val hasMore: Boolean? = null,
) {
    val episodes get() = tracks.filter(Track::isPodcastEpisode)
    val songs get() = tracks.filterNot(Track::isPodcastEpisode)
    val podcasts get() = cards.filter(Card::isPodcast)
}
internal data class Profile(val uid: String, val name: String, val plus: Boolean, val login: String = "")
internal data class Wave(val session: String, val tracks: List<Track>, val approximate:Boolean=false)
internal data class WaveRoom(val id: String, val name: String, val status: String, val people: List<String>, val seeds: List<String>) {
    val link get() = "https://music.yandex.ru/multivibe/$id"
    val canListen get() = status == "ENABLED" && seeds.isNotEmpty()

    companion object {
        fun parse(value: JSONObject): WaveRoom? {
            val id = value.text("id")?.takeIf { it.matches(Regex("[a-zA-Z0-9_-]{1,150}")) } ?: return null
            val root = value.obj("wave")
            val wave = if (root.has("seeds")) root else root.obj("wave")
            val names = listOfNotNull(value.obj("owner").text("name")) +
                value.arr("members").objects().mapNotNull { it.text("name") }
            return WaveRoom(id, value.text("name") ?: wave.text("name") ?: "Моя волна на двоих",
                value.text("status") ?: "DRAFT", names.distinct(), wave.arr("seeds").items().mapNotNull(Any?::asId))
        }
    }
}
internal data class LyricsLine(val position: Long?, val text: String, val words: List<LyricsWord> = emptyList())

internal enum class LyricsSource(val label: String?) {
    LOCAL("Личный файл"), EMBEDDED("Из аудиофайла"), YANDEX(null), LRCLIB("LRCLIB"), NETEASE("NetEase"), MOGTEXT("MogText"), COMMUNITY("Сообщество ASIS")
}

internal data class LyricsText(
    val lines: List<LyricsLine> = emptyList(),
    val authors: List<String> = emptyList(),
    val source: LyricsSource? = null,
    val version: Long = 0L
) {
    val timing: LyricsTiming get() = when {
        lines.any { it.words.isNotEmpty() } -> LyricsTiming.WORDS
        lines.any { it.position != null && it.text.isNotBlank() } -> LyricsTiming.LINES
        else -> LyricsTiming.PLAIN
    }

    fun withoutTiming(): LyricsText = copy(lines = lines.filter { it.text.isNotBlank() }.map { LyricsLine(null, it.text) })

    fun toCache(settings: String, recording: String? = null, durationMs: Long = 0): String {
        val rows = JSONArray(lines.map { line ->
            JSONObject().put("text", line.text).put("position", line.position).apply {
                if (line.words.isNotEmpty()) put("words", JSONArray(line.words.map {
                    JSONArray().put(it.position).put(it.start).put(it.end).put(it.until ?: -1L)
                }))
            }
        })
        return JSONObject().put("lines", rows).put("settings", settings).put("recording", recording)
            .put("durationMs", durationMs)
            .put("authors", JSONArray(authors)).put("source", source?.name).put("version", version).toString()
    }

    companion object {
        fun fromCache(raw: String, settings: String?, anySource: Boolean,
                      recording: String? = null, durationMs: Long = 0): LyricsText? {
            val value = org.json.JSONTokener(raw).nextValue()
            val metadata = value as? JSONObject
            if (metadata != null && !anySource && metadata.text("settings") != settings) return null
            val rows = (value as? JSONArray) ?: metadata?.optJSONArray("lines") ?: return null
            val lines = rows.objects().map { row ->
                val position = row.optLong("position", -1).takeIf { it >= 0 }
                val text = row.optString("text")
                val words = row.arr("words").items().filterIsInstance<JSONArray>().mapNotNull {
                    val word = LyricsWord(it.optLong(0, -1), it.optInt(1, -1), it.optInt(2, -1),
                        it.optLong(3, -1).takeIf { end -> end >= 0 })
                    word.takeIf { position != null && it.position >= position && it.start in 0 until it.end &&
                        it.end <= text.length && (it.until == null || it.until > it.position) }
                }
                LyricsLine(position, text, words)
            }.sortedBy { it.position ?: Long.MAX_VALUE }
            val authors = metadata?.arr("authors")?.items()?.filterIsInstance<String>().orEmpty()
            val source = LyricsSource.entries.firstOrNull { it.name == metadata?.text("source") }
            val result = LyricsText(lines, authors, source, metadata?.optLong("version") ?: 0L)
            // Offline mode can relax source preferences, never the identity of the recording.
            if (recording != null && recording != metadata?.text("recording")) return result.withoutTiming()
            val savedDuration = metadata?.optLong("durationMs") ?: 0L
            return if (lyricsDurationChanged(savedDuration, durationMs)) result.withoutTiming() else result
        }
    }
}
internal data class Stream(
    val urls: List<String>, val key: String? = null,
    val codec: String? = null, val quality: String? = null,
    val kbps: Int? = null
)
internal data class PlayContext(
    val kind: String = "various",
    val item: String? = null,
    val name: String = "",
    val wave: String? = null,
    val color: String? = null,
)
internal data class TrackFilter(val id: String, val name: String, val trackIds: Set<String>)

internal fun selectTrackFilters(raw: List<TrackFilter>, catalogIds: Set<String>): List<TrackFilter> {
    if (catalogIds.size < 4) return emptyList()
    val minTracks = when {
        catalogIds.size >= 40 -> 8
        catalogIds.size >= 16 -> 3
        else -> 2
    }
    val selected = raw.mapNotNull { filter ->
        if (filter.id == "all" || filter.id.isBlank() || filter.name.isBlank()) return@mapNotNull null
        val matched = filter.trackIds.intersect(catalogIds)
        if (matched.size < minTracks || matched.size >= catalogIds.size) return@mapNotNull null
        TrackFilter(filter.id, filter.name, matched)
    }.take(7)
    return if (selected.size >= 2) selected else emptyList()
}

internal fun coverUrl(cover: String?, size: Int): String? {
    if (cover.isNullOrBlank()) return null
    if (cover.startsWith("tune-cover:")) return null
    val trimmed = cover.trim()
    val side = when {
        size <= 100 -> 100
        size <= 200 -> 200
        size <= 300 -> 300
        size <= 400 -> 400
        size <= 600 -> 600
        size <= 800 -> 800
        else -> 1000
    }
    if (trimmed.startsWith("https://", ignoreCase = true)) {
        val resolved = if ("%%" in trimmed) trimmed.replace("%%", "${side}x$side") else trimmed
        return "https://" + resolved.substring(8)
    }
    val url = trimmed.replace("%%", "${side}x$side").removePrefix("http://").removePrefix("HTTP://").removePrefix("//")
    return "https://$url"
}

internal fun timeLabel(ms: Long): String {
    val seconds = ms.coerceAtLeast(0) / 1000
    return String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60)
}

internal val Track.artworkUri: String?
    get() = cover?.takeIf { it.isNotBlank() } ?: album?.cover
