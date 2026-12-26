package music.tune.android

import java.text.Normalizer
import java.util.Locale

internal data class PersonalImportReport(
    val added: Int,
    val duplicates: Int,
    val failed: Int,
    val excess: Int,
    val noSpace: Int,
) {
    val message get() = buildList {
        add("Добавлено $added")
        if (duplicates > 0) add("повторов $duplicates")
        if (failed > 0) add("не удалось прочитать $failed")
        if (excess > 0) add("сверх лимита $excess")
        if (noSpace > 0) add("не хватило места для $noSpace")
    }.joinToString(" · ")
}

internal object ImportLimits {
    const val batch = 300
    const val maxBytes = 300L * 1024 * 1024
    const val reserve = 128L * 1024 * 1024
    fun validSize(size: Long) = size < 0 || size in 1..maxBytes
    fun canCopy(available: Long, size: Long) = validSize(size) &&
        available >= reserve + (if (size < 0) maxBytes else size)
}

private val spaceRun = Regex("""[\p{Z}\s]+""")
private val controls = Regex("""[\p{Cc}\u202a-\u202e\u2066-\u2069]""")
private val numberPrefix = Regex("""^\d{1,3}[.)_-]\s+(?=.+)""")
private val dash = Regex("""\s+[-\u2013\u2014]\s+""")
private fun tag(value: String?) = value.orEmpty().take(512)
    .replace(controls, " ").replace(spaceRun, " ").trim().take(160)

internal fun creditKey(value: String): String = Normalizer.normalize(tag(value), Normalizer.Form.NFKC)
    .lowercase(Locale.ROOT).replace('ё', 'е')

internal fun Track.personalKey() = creditKey(artistText) to creditKey(title)

// A comma, slash or ampersand can be part of a band's name.
private val artistSeparator = Regex("""\s*;\s*|\s+(?:feat(?:uring)?|ft)\.?\s+""", RegexOption.IGNORE_CASE)
internal fun localArtists(value: String): List<Card> =
    tag(value.replace('\u0000', ';')).split(artistSeparator)
        .map { it.trim() }.filter { it.isNotBlank() }.distinctBy(::creditKey)
        .ifEmpty { listOf("") }.map { Card(Kind.ARTIST, "", it) }

internal fun Track.withLeadArtist(artist: Card): Track = copy(
    artists = listOf(artist) + artists.drop(1).filterNot {
        if (artist.id.isNotBlank() && it.id.isNotBlank()) it.id == artist.id
        else creditKey(it.title) == creditKey(artist.title)
    }
)

/** Match an artist only if one exact, unambiguous, non-synthetic ID was seen locally. */
internal class LocalArtistIndex {
    private val ids = hashMapOf<String, String>()
    fun note(card: Card) {
        if (card.kind != Kind.ARTIST || card.title.isBlank()) return
        val id = card.id.toLongOrNull() ?: return
        if (id !in 1L..90_000_000L) return
        val key = creditKey(card.title)
        val previous = ids[key]
        ids[key] = if (previous == null || previous == card.id) card.id else ""
    }

    fun resolve(name: String) = ids[creditKey(name)].orEmpty()

    private val local = mutableMapOf<String, String>()

    private fun reserve(base: Long, width: Long, identity: String): String {
        var offset = digest(identity).take(12).toLong(16) % width
        while (true) {
            val id = (base + offset).toString()
            val old = local[id]
            if (old == null || old == identity) {
                local[id] = identity
                return id
            }
            offset = (offset + 1) % width
        }
    }

    private fun albumKey(title: String, credit: String) = creditKey(credit) + "\u0000" + creditKey(title)

    fun include(track: Track) {
        for (artist in track.artists) {
            note(artist)
            if (PersonalSongs.privateArtist(artist.id)) local[artist.id] = creditKey(artist.title)
        }
        track.album?.takeIf { PersonalSongs.privateAlbum(it.id) }?.let {
            local[it.id] = albumKey(it.title, it.subtitle)
        }
    }

    fun assign(track: Track, selected: Card? = null): Track {
        if (selected != null) {
            require(selected.kind == Kind.ARTIST && selected.id.isNotBlank() && selected.title.isNotBlank())
            include(track.copy(artists = listOf(selected), album = null))
        }
        val source = if (selected == null) track else track.withLeadArtist(selected)
        val artists = source.artists.map { card ->
            if (LibraryCredits.artistId.matches(card.id) && card.title.isNotBlank()) return@map card
            val name = card.title.ifBlank { "Неизвестный исполнитель" }
            val id = resolve(name).ifBlank { reserve(800_000_000L, 100_000_000L, creditKey(name)) }
            card.copy(id = id, title = name)
        }.distinctBy { it.id }
        val album = track.album?.let { card ->
            val credit = card.subtitle.ifBlank { artists.firstOrNull()?.title.orEmpty() }
            card.copy(id = reserve(8_000_000_000L, 1_000_000_000L, albumKey(card.title, credit)), subtitle = credit)
        }
        return track.copy(artists = artists, album = album)
    }
}

/** Filename is a fallback for untagged tracks. Never use a document path as a title. */
internal data class LocalAudioTags(
    val title: String,
    val artist: String,
    val album: String,
    val albumArtist: String,
    val duration: Long,
    val year: Int?,
) {
    companion object {
        fun parse(
            name: String?, title: String?, artist: String?, album: String?, albumArtist: String?,
            duration: Long, year: String?,
        ): LocalAudioTags {
            val base = name.orEmpty().substringAfterLast('/').substringAfterLast('\\')
                .substringBeforeLast('.').trim().take(512)
            val parts = dash.split(base, limit = 2)
            val plain = tag(title)
            val guessedArtist = if (parts.size == 2 && !parts.first().all(Char::isDigit) &&
                (plain.isBlank() || creditKey(parts.last()) == creditKey(plain))) {
                tag(parts.first().replaceFirst(numberPrefix, ""))
            } else ""
            val albumCredit = tag(albumArtist)
            return LocalAudioTags(
                title = plain.ifBlank { tag(parts.last()) },
                artist = tag(artist?.replace('\u0000', ';')).ifBlank { guessedArtist }.ifBlank { albumCredit },
                album = tag(album),
                albumArtist = albumCredit,
                duration = duration,
                year = year?.take(4)?.toIntOrNull()?.takeIf { it in 1000..2999 },
            )
        }
    }
}
