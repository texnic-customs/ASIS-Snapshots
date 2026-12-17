package music.tune.android

import org.json.JSONObject
import java.util.Locale

/** The artist page and its "Все" routes share the same cursor. Never page a personal or synthetic ID. */
internal class ArtistDiscography(val artist: String, val account: String?) {
    private val direct = linkedMapOf<String,Card>()
    private var brief: List<Shelf> = emptyList()
    var pending: kotlinx.coroutines.Deferred<Unit>? = null
    var next: Int? = if (artist.isNotEmpty() && artist.all { it in '0'..'9' } &&
        !AlternateVersions.isSyntheticArtistId(artist) && !PersonalSongs.privateArtist(artist)) 0 else null
        private set
    var limitedUntil = 0L
        private set
    var incomplete = false
        private set

    fun seed(page: MusicPage): MusicPage {
        brief = page.shelves
        return page.copy(shelves = shelves())
    }

    /** Keep any local, restored and brief-only releases. Credits are a separate section. */
    fun shelves(): List<Shelf> {
        val main = brief.filter { it.title in primary }.flatMap { it.cards }
        val also = brief.filter { it.title == ALSO }.flatMap { it.cards }
        val other = brief.filterNot { it.title in primary || it.title == ALSO }
        val releases = main.filterNot { it.id in direct } + direct.values
        return split(releases,also) + other
    }

    fun accept(page: DirectAlbumsPage) {
        val current = next ?: return
        if (page.page != current) return
        val before = direct.size
        for (album in page.cards) direct.putIfAbsent(album.id,album)
        // Some endpoints ignore the page parameter. Never loop on a repeated window.
        next = if (page.more && page.rawSize > 0 && (direct.size > before || page.cards.isEmpty())) current+1 else null
        incomplete = false
        limitedUntil = 0L
    }

    fun failed(status: Int, now: Long) {
        if (status == 429) limitedUntil = now + 60_000
        incomplete = true
    }

    companion object {
        const val PAGE_SIZE = 100
        const val ALBUMS = "Альбомы"
        const val EP = "EP"
        const val SINGLES = "Синглы"
        const val ALSO = "Сборники и участие"
        private val primary = setOf(ALBUMS,EP,SINGLES,"Синглы и EP")
        fun isReleases(title: String) = title in primary || title == ALSO

        private val marker = Regex("""(?:^|[\s(\[\-:/])(?:e\.?p\.?|mini[-_ ]?album|мини[- ]?альбом|extended[-_ ]play)(?:$|[\s)\],.:/])""",RegexOption.IGNORE_CASE)
        private val suffix = Regex("""(?:^|[\s(\[\-:/])(?:e\.?p\.?|mini[-_ ]?album|мини[- ]?альбом|extended[-_ ]play)[)\]\s]*$""",RegexOption.IGNORE_CASE)
        fun releaseType(raw: JSONObject, title: String): String? {
            val type = raw.text("type")?.lowercase(Locale.ROOT)
            if (raw.optBoolean("compilation")) return "compilation"
            if (type in setOf("podcast","audiobook","compilation")) return type
            if (suffix.containsMatchIn(title) || listOf("type","albumType","releaseType","version","edition")
                    .any { raw.text(it)?.let(marker::containsMatchIn) == true }) return "ep"
            return type ?: (raw.text("albumType") ?: raw.text("releaseType"))?.lowercase(Locale.ROOT)
        }

        fun section(card: Card): String = when {
            card.releaseType == "compilation" -> ALSO
            card.releaseType == "ep" || suffix.containsMatchIn(card.title) -> EP
            card.releaseType == "album" || card.releaseType == "lp" -> ALBUMS
            card.releaseType != null && card.releaseType != "single" -> ALBUMS
            card.trackCount in 4..6 -> EP
            card.trackCount in 1..3 || card.releaseType == "single" && card.trackCount == 0 -> SINGLES
            else -> ALBUMS
        }

        fun split(releases: List<Card>, also: List<Card> = emptyList()): List<Shelf> {
            val grouped = releases.distinctBy { it.id }.groupBy(::section)
            val ids = releases.mapTo(hashSetOf()) { it.id }
            val credits = grouped[ALSO].orEmpty() + also.filter { ids.add(it.id) }
            return listOf(Shelf(ALBUMS,grouped[ALBUMS].orEmpty()), Shelf(EP,grouped[EP].orEmpty()),
                Shelf(SINGLES,grouped[SINGLES].orEmpty()), Shelf(ALSO,credits))
        }
    }
}

internal data class DirectAlbumsPage(val page: Int, val cards: List<Card>, val rawSize: Int, val more: Boolean) {
    companion object {
        fun parse(source: JSONObject, page: Int, read: (JSONObject) -> Card?): DirectAlbumsPage {
            val items = source.optJSONArray("albums") ?: throw MusicError("Яндекс не вернул список альбомов")
            val pager = source.obj("pager")
            val total = pager.optLong("total",source.optLong("total",-1))
            val perPage = pager.optInt("perPage",pager.optInt("pageSize",ArtistDiscography.PAGE_SIZE))
                .takeIf { it > 0 } ?: ArtistDiscography.PAGE_SIZE
            val count = items.length()
            val more = when {
                count == 0 -> false
                source.has("lastPage") -> !source.optBoolean("lastPage")
                total >= 0 -> page.toLong() * perPage + count < total
                else -> count >= perPage
            }
            return DirectAlbumsPage(page,items.objects().mapNotNull(read),count,more)
        }
    }
}
