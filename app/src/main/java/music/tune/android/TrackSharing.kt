package music.tune.android

import java.util.Base64
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject

private val publicNumber = Regex("[1-9][0-9]{0,9}")

private fun String.isPublicAlbum() = matches(publicNumber) && toLong() <= 900_000_000L

internal fun Track.publicLink(): String? {
    if (uploaded || !id.matches(publicNumber) || AlternateVersions.isSyntheticTrackId(id)) return null
    val release = album?.id?.takeIf { it.isPublicAlbum() }
    return if (release == null) "https://music.yandex.ru/track/$id"
        else "https://music.yandex.ru/album/$release/track/$id"
}

// Keep issue reports and catalogue URLs canonical. Only the share sheet uses App Links.
internal val asisLinks = TrackLinks(BuildConfig.ASIS_PAGES_HOST)

private const val PREVIEW_LIMIT = 2048
private val coverTemplate = Regex(
    """(?:https://|//)?(?:music-avatars\.music\.yandex\.net|avatars(?:\.mds)?\.yandex\.net)/get-music-content/""" +
    """([1-9][0-9]{0,11})/([A-Za-z0-9_-]{1,64}\.a\.([1-9][0-9]{0,8})-[0-9]{1,6})/m?(?:%%|([1-9][0-9]{1,3})x\4)"""
)
private val unsafeCaption = Regex(
    """(?i)[<>\p{Cc}\p{Cf}\p{Cs}\u2028\u2029\ufffd\\]|://|www\.|(?:javascript|data|file|mailto|intent):|(?:^|\s)/(?=\S)|[a-z]:/"""
)
private val spaces = Regex("""\p{Zs}+""")

private fun String.previewLabel(): String? {
    if (length > 512 || unsafeCaption.containsMatchIn(this)) return null
    return spaces.replace(trim(), " ").takeIf { it.length in 1..160 }
}

// Only an unmodified catalogue response is eligible. A cached queue entry can
// still contain a private title even after the corresponding override was reset.
private fun JSONObject.previewCard(track: String, album: String): String? {
    if (text("id") != track || opt("available") != true || text("trackSource").equals("UGC", ignoreCase = true) ||
        text("type") !in setOf(null, "music", "track")) return null
    val release = arr("albums").objects().singleOrNull { it.text("id") == album } ?: return null
    if (release.text("type") == "podcast") return null
    val image = release.text("coverUri") ?: text("coverUri") ?: return null
    return previewPayload(album, image)
}

private fun JSONObject.previewPayload(album: String, image: String): String? {
    val (folder, stem, imageAlbum) = coverTemplate.matchEntire(image)?.destructured ?: return null
    if (album != imageAlbum) return null
    val title = (opt("title") as? String)?.previewLabel() ?: return null
    val artists = arr("artists").items()
    if (artists.isEmpty()) return null
    val names = artists.map { artist ->
        ((artist as? JSONObject)?.opt("name") as? String)?.previewLabel() ?: return null
    }
    val artist = names.joinToString(", ").previewLabel() ?: return null
    val json = JSONArray().put(1).put(title).put(artist).put(folder).put(stem).toString()
    return Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray(Charsets.UTF_8))
        .takeIf { it.length <= PREVIEW_LIMIT }
}

// A link points at one row, independently of the queue, playback and bulk selection.
internal class LinkedTrack(val id: String, var pending: Boolean = true) {
    var resolved: Track? = null

    fun <T> locate(rows: List<T>, trackId: (T) -> String?): Int? {
        if (!pending) return null
        val index = rows.indexOfFirst { trackId(it) == id }
        if (index < 0) return null
        pending = false
        return index
    }
}

internal class TrackLinks(private val pagesHost: String) {
    private val legacyHost = "texnic-customs.github.io"
    private val legacy = "https://$legacyHost/asis/"
    private val prefix = legacy + "?track="
    private val short = pagesHost.takeIf { it.isNotEmpty() }?.let { "https://$it/t/" }
    // The preview is opaque. Never decode it, show it in the player or derive a destination from it.
    private val compact = short?.let { Regex(Regex.escape(it) +
        """([1-9][0-9]{0,9})(?:/([1-9][0-9]{0,8})(?:\?m=[A-Za-z0-9_-]{1,$PREVIEW_LIMIT})?)?""") }
    private val web = Regex(Regex.escape(prefix) + """([1-9][0-9]{0,9})(?:&album=([1-9][0-9]{0,9}))?""")
    private val native = Regex("""asis://track/([1-9][0-9]{0,9})(?:\?album=([1-9][0-9]{0,9}))?""")
    private val cardPrefix = short?.removeSuffix("t/")?.plus("c/")
    private val cardPreview = Regex("""[A-Za-z0-9_-]{1,$PREVIEW_LIMIT}""")
    private val cardPath = Regex("""(?:(?:album|artist)/[1-9][0-9]{0,9}|users/(?!\.{1,2}/)[A-Za-z0-9._-]{1,100}/playlists/[1-9][0-9]{0,9}|playlists/[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12})""")

    private fun validCard(path: String): Boolean {
        if (!cardPath.matches(path)) return false
        val id = path.substringAfterLast('/')
        return when (path.substringBefore('/')) {
            "album" -> !AlternateVersions.isSyntheticAlbumId(id)
            "artist" -> !AlternateVersions.isSyntheticArtistId(id)
            "users" -> !AlternateVersions.isSyntheticPlaylistId(id, path.split('/')[1])
            else -> true
        }
    }

    fun shareCard(card: Card, catalogue: JSONObject? = null): String? {
        val path = when (card.kind) {
            Kind.ALBUM -> if (AlternateVersions.isSyntheticAlbumId(card.id)) return null else "album/" + card.id
            Kind.ARTIST -> if (AlternateVersions.isSyntheticArtistId(card.id)) return null else "artist/" + card.id
            Kind.PLAYLIST -> if (card.owner.isNullOrBlank()) "playlists/" + card.id
                else "users/" + card.owner + "/playlists/" + card.id
            else -> return card.url
        }
        if (!validCard(path)) return null
        val base = (cardPrefix ?: "https://music.yandex.ru/") + path
        if (cardPrefix == null || card.kind != Kind.ALBUM || card.isPodcast || catalogue == null ||
            !card.id.isPublicAlbum() || catalogue.text("id") != card.id || catalogue.opt("available") != true ||
            catalogue.text("type") == "podcast") return base
        val image = catalogue.text("coverUri") ?: catalogue.obj("cover").text("uri") ?: return base
        val preview = catalogue.previewPayload(card.id, image) ?: return base
        return "$base?m=$preview"
    }

    private val prefixes = listOfNotNull(legacy, short, cardPrefix, "asis://card/", "asis://track/").joinToString("|") { Regex.escape(it) }
    private val shared = Regex("""(?<!\S)(?:$prefixes)[^\s<>"»]+""")

    fun owns(host: String?) = host == legacyHost || (short != null && host == pagesHost)

    fun share(track: Track, catalogue: JSONObject? = null): String? {
        if (track.publicLink() == null) return null
        val album = track.album?.id?.takeIf { it.isPublicAlbum() }
        if (short == null) return prefix + track.id + (album?.let { "&album=$it" } ?: "")
        if (album == null) return short + track.id
        val base = short + track.id + "/" + album
        if (track.unavailable || track.originalAvailable == false || track.isPodcastEpisode) return base
        val card = catalogue?.previewCard(track.id, album) ?: return base
        return "$base?m=$card"
    }

    suspend fun verifiedShare(card: Card, store: MusicStore): String? {
        val base = shareCard(card) ?: return null
        if (cardPrefix == null || card.kind != Kind.ALBUM || card.isPodcast || !card.id.isPublicAlbum()) return base
        return verifiedLink(base, store) { uid ->
            if (store.overrides.read(uid, "album", card.id) != MetadataOverride()) return@verifiedLink null
            shareCard(card, store.api().rawAlbums(listOf(card.id)).singleOrNull())
        }
    }

    suspend fun verifiedShare(track: Track, store: MusicStore): String? {
        val base = share(track) ?: return null
        val album = track.album?.id?.takeIf { it.isPublicAlbum() } ?: return base
        if (short == null || track.unavailable ||
            track.originalAvailable == false || track.isPodcastEpisode) return base
        return verifiedLink(base, store) { uid ->
            fun edited(kind: String, id: String) = store.overrides.read(uid, kind, id) != MetadataOverride()
            if (store.files.hasReplacement(track) || store.personal.hasBundled(track.id) || edited("track", track.id) ||
                edited("album", album) || track.artists.any { edited("artist", it.id) }) return@verifiedLink null
            share(track, store.api().rawTracks(listOf(track.id)).singleOrNull())
        }
    }

    private suspend fun verifiedLink(base: String, store: MusicStore, fetch: (String) -> String?): String? {
        if (store.offline) return base
        val uid = store.profile.value?.uid ?: return base
        // The API is blocking. Bound the wait for the share sheet independently of its socket timeout.
        val lookup = store.scope.async(Dispatchers.IO) {
            runInterruptible {
                optional {
                    if (store.offline || store.profile.value?.uid != uid) null else fetch(uid)
                }
            }
        }
        val link = try { withTimeoutOrNull(1500L) { lookup.await() } } finally { lookup.cancel() }
        if (store.profile.value?.uid != uid) return null
        return link ?: base
    }

    fun canonical(url: String): String? {
        val path = when {
            url.startsWith("asis://card/") -> url.removePrefix("asis://card/")
            cardPrefix != null && url.startsWith(cardPrefix) -> url.removePrefix(cardPrefix)
            else -> null
        }
        if (path != null) {
            if ('?' in path && (!path.startsWith("album/") || !cardPreview.matches(path.substringAfter("?m=", "")))) return null
            return path.substringBefore("?m=").takeIf(::validCard)?.let { "https://music.yandex.ru/" + it }
        }
        val match = compact?.matchEntire(url) ?: web.matchEntire(url) ?: native.matchEntire(url) ?: return null
        val (track, album) = match.destructured
        if (AlternateVersions.isSyntheticTrackId(track)) return null
        if (album.isEmpty()) return "https://music.yandex.ru/track/$track"
        if (!album.isPublicAlbum()) return null
        return "https://music.yandex.ru/album/$album/track/$track"
    }

    fun extract(text: String): String? = shared.find(text)?.value
        ?.trimEnd('.', ',', ')', '!', '…')?.let(::canonical)
}

// Only short, single-line metadata goes to the share sheet. A local recording can
// use its absolute filename as the title when its tags are missing.
internal fun plainMetadata(s: String, limit: Int = 90): String = s
    .replace(Regex("""(?i)(?:\w+://|[a-z]:[\\/]|(?:^|\s)[\\/](?=\S))[^\r\n]*"""), " ")
    .replace(Regex("""[\p{C}\s]+"""), " ").trim().take(limit).trimEnd()

internal fun Track.shareCaption(): String = listOf(artistText, title)
    .map { plainMetadata(it) }.filter { it.isNotBlank() }.joinToString(" · ")

internal fun artistMonogram(name: String): String = name.trim().split(Regex("\\s+"))
    .mapNotNull { it.firstOrNull(Char::isLetterOrDigit) }.take(2).joinToString("")
    .uppercase(Locale.ROOT).ifEmpty { "♪" }

internal fun reportTimestamp(ms: Long): String {
    val seconds = ms.coerceAtLeast(0) / 1000
    return String.format(Locale.ROOT, "%02d:%02d", seconds / 60, seconds % 60)
}

internal fun timestampMs(text: String): Long? {
    val m = Regex("""(\d{1,4}):([0-5]\d)""").matchEntire(text.trim()) ?: return null
    return (m.groupValues[1].toLong() * 60 + m.groupValues[2].toLong()) * 1000
}

internal data class TrackReport(
    val track: Track, val timeMs: Long, val problem: String, val comment: String
) {
    val link = track.publicLink()
    private val isLyrics = problem in textProblems
    val category = if (isLyrics) "Текст" else "Цензура"
    private val albumId = link?.substringAfter("/album/", "")?.substringBefore('/')?.ifBlank { null }
    val key = link?.let { "T" + track.id + "A" + (albumId ?: "0") }
    val title = "[$category] " + (key?.let { "[$it] " } ?: "") +
        track.shareCaption().replace('@', '＠').take(118)
    // Indented plain text keeps Markdown links, mentions and images inert in the issue.
    val body = buildString {
        appendLine("    Исполнитель: " + plainMetadata(track.artistText).ifBlank { "Не указан" })
        appendLine("    Трек: " + plainMetadata(track.title).ifBlank { "Без названия" })
        if (link != null) {
            appendLine("    ID трека: " + track.id)
            albumId?.let { appendLine("    ID альбома: " + it) }
        }
        appendLine("    Момент: " + reportTimestamp(timeMs))
        appendLine("    Проблема: " + problem)
        val note = plainMetadata(comment, 180)
        if (note.isNotBlank()) appendLine("    Комментарий: $note")
        if (link != null) append("\n$link")
    }.trimEnd()
    fun newIssueUrl() = "$ISSUES/new".toHttpUrl().newBuilder()
        .addQueryParameter("template", if (isLyrics) "lyrics.md" else "censorship.md")
        .addQueryParameter("title", title).addQueryParameter("body", body).build().toString()

    val searchQuery get() = key?.let { "repo:texnic-customs/ASIS is:issue is:open in:title $category $it" }
    fun matchingIssue(json: JSONObject): String? {
        val marker = key ?: return null
        val number = json.arr("items").objects().firstOrNull {
            it.optString("title").startsWith("[$category] [$marker]") && it.optString("state") == "open" &&
                !it.has("pull_request") && it.optInt("number") > 0
        }?.optInt("number") ?: return null
        return "$ISSUES/$number"
    }

    companion object {
        val textProblems = listOf("Нет синхронизации", "Текст отстаёт", "Текст спешит", "Неверный текст", "Нет текста")
        val problems = listOf("Заглушено слово", "Заменены слова", "Вырезан фрагмент") + textProblems
        const val ISSUES = "https://github.com/texnic-customs/ASIS/issues"
    }
}
