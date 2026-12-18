package music.tune.android

import java.util.Locale

/** Pure, local spelling variants. Result tracks always retain their real IDs and credits. */
internal object SearchAliases {
    private val russian = arrayOf(
        "a","b","v","g","d","e","zh","z","i","y","k","l","m","n","o","p",
        "r","s","t","u","f","h","ts","ch","sh","sch","","y","","e","yu","ya"
    )

    private fun latin(word: String): String {
        if (word.none { it in 'а'..'я' }) return word
        return buildString {
            for (c in word) if (c in 'а'..'я') append(russian[c - 'а']) else append(c)
        }
    }

    private fun words(text: String) = AlternateVersions.searchTokens(text.replace('$', 's'))
    private fun folded(tokens: List<String>) = tokens.map(::latin).filter(String::isNotEmpty)
    private fun forms(text: String) = folded(words(text))
    private fun key(text: String) = forms(text).joinToString("")

    // Stage names are not necessarily phonetic translations. Match a complete credited artist
    // before adding the individual words and the joined spelling of their known aliases.
    private val aliases = listOf(
        listOf("FACE","фейс","фэйс","feis"),
        listOf("A\$AP Rocky","асап роки","эйсап роки","асап рокки"),
        listOf("Travis Scott","трэвис скотт","тревис скотт","трэвис скот"),
        listOf("Kanye West","канье уэст","канье вест","канье уест"),
        listOf("Tyler The Creator","тайлер зе креатор","тайлер зе криейтор","тайлер зе криэйтор"),
        listOf("System of a Down","систем оф э даун","систем оф а даун","SOAD"),
        listOf("GONE.Fludd","гон фладд","гон флад"),
        listOf("CUPSIZE","капсайз"),
        listOf("Scally Milano","скалли милано"),
        listOf("MORGENSHTERN","моргенштерн"),
        listOf("DK","ди кей"),
        listOf("SCHOKK","шокк"),
        listOf("NEWLIGHTCHILD","ньюлайтчайлд","нью лайт чайлд","неон чайлд","neon child"),
        listOf("T-Fest","ти фест","т фест"),
        listOf("Валентин Стрыкало","valentin strikalo","valentin strykalo"),
        listOf("Овсянкин","ovsiankin"),
        listOf("Хаски","husky","khaski")
    ).flatMap { variants ->
        val names = variants.flatMap { forms(it).plus(key(it)) }.distinct()
        variants.map { key(it) to names }
    }.toMap()

    private val internalNumber = Regex("""(?<![0-9])(?:[89][0-9]{8}|[0-9]{10,})(?![0-9])""")
    fun privateQuery(text: String) = internalNumber.containsMatchIn(text)

    internal fun near(a:String,b:String):Boolean {
        if (a.length < 5 || kotlin.math.abs(a.length-b.length)>1 ||
            a.any(Char::isDigit) || b.any(Char::isDigit)) return false
        var i=0
        while(i<minOf(a.length,b.length) && a[i]==b[i]) i++
        if(i==minOf(a.length,b.length))return true
        return a.substring(if(a.length>=b.length)i+1 else i)==b.substring(if(b.length>=a.length)i+1 else i)
    }
    private class Query(text: String) {
        val literal = words(text.trim().take(256))
        val folded = SearchAliases.folded(literal)
        val compact = folded.joinToString("")
        val prefix = literal.sumOf { it.length } >= 3
        fun matches(term: String, fields: List<String>) =
            if (prefix) fields.any { it.startsWith(term) } else term in fields
    }

    private class Entry(val track: Track) {
        val literal = words(track.title)
        val title = folded(literal)
        val base = forms(track.title.substringBefore(" ("))
        val joined = title.joinToString("")
        val credits = forms(track.artistText)
        val artist = buildList {
            addAll(credits)
            for (card in track.artists) {
                val name = key(card.title)
                if (name.isNotEmpty()) add(name)
                aliases[name]?.let(::addAll)
            }
        }
        val album = forms(track.album?.title.orEmpty())
        val sortName = track.title.lowercase(Locale.ROOT)

        fun rank(q: Query): Int {
            if (q.literal == literal) return 0
            if (q.folded == title || q.folded == base || q.prefix && q.compact == joined) return 1
            if (q.prefix && q.compact in artist) return 4
            var fuzzy = false
            var inTitle = 0
            var inArtist = false
            for (part in q.folded) {
                if (q.matches(part, title)) { inTitle++; continue }
                if (q.matches(part, artist)) { inArtist = true; continue }
                if (!q.matches(part, album)) {
                    if(fuzzy || title.none { near(part,it) }) return -1
                    fuzzy=true
                }
            }
            return when {
                inTitle == q.folded.size -> 2
                inTitle > 0 && inArtist -> 3
                q.folded == credits -> 4
                else -> 5
            }
        }
    }

    /** Reuse only the bundled, non-personal data. Toggle either catalog and its object changes. */
    internal class CatalogIndex {
        private var source: AlternateVersions.Catalog? = null
        private var rows: Map<String, Track>? = null
        private var index: Index? = null

        @Synchronized fun get(list: AlternateVersions.Catalog, restored: Map<String, Track>?,
                              build: () -> Collection<Track>): Index {
            index?.takeIf { list === source && rows === restored }?.let { return it }
            return Index(build()).also { index = it; source = list; rows = restored }
        }
    }

    internal class Index(tracks: Collection<Track>) {
        private val entries = tracks.distinctBy(Track::id).map(::Entry)
        fun search(text: String): List<Track> {
            val clean = text.trim()
            if (clean.length >= 6 && clean.all(Char::isDigit)) {
                entries.firstOrNull { it.track.id == clean }?.let { return listOf(it.track) }
            }
            val q = Query(clean)
            if (q.folded.isEmpty()) return emptyList()
            val hits = entries.mapNotNull { e -> e.rank(q).takeIf { it >= 0 }?.let { it to e } }
            // A full artist query can have substantially more matches than a normal first page.
            val limit = if (hits.any { it.first == 4 }) 250 else 30
            return hits.sortedWith(compareBy<Pair<Int, Entry>> { it.first }
                .thenBy { it.second.sortName }.thenBy { it.second.track.id })
                .take(limit).map { it.second.track }
        }
    }

    fun personal(tracks: List<Track>, query: String): List<Track> =
        (PersonalSongs.search(tracks, query) + Index(tracks).search(query)).distinctBy(Track::id)

    fun matchesCard(card: Card, query: String): Boolean {
        if (card.id.isNotEmpty() && card.id == query.trim()) return true
        val q = Query(query)
        if (q.folded.isEmpty()) return false
        val fields = forms(card.title) + forms(card.subtitle) + key(card.title) + aliases[key(card.title)].orEmpty()
        return q.folded.all { q.matches(it, fields) }
    }

    /** Only public rows survive from a previous search. Rebuild private matches every time so
     * removing a personal track also removes its old search entry and its artist/album cards. */
    fun cached(query: String, local: SearchResults, previous: SearchResults?, saved: List<Track>, offline: Boolean): SearchResults? {
        val cachedTracks = previous?.tracks.orEmpty().filterNot { AlternateVersions.isSyntheticTrackId(it.id) }
        val cachedCards = previous?.cards.orEmpty().filterNot {
            it.kind == Kind.ARTIST && PersonalSongs.privateArtist(it.id) ||
                it.kind == Kind.ALBUM && PersonalSongs.privateAlbum(it.id)
        }
        val tracks = (local.tracks.filter { PersonalSongs.personalId(it.id) || it.id == PersonalSongs.SHARED_NOW || (it.alternate && PersonalSongs.bundled(it.id)) } +
            saved + local.tracks + cachedTracks).distinctBy(Track::id)
        val cards = (local.cards + cachedCards).distinctBy(Card::key)
        if (!offline && previous == null && tracks.isEmpty() && cards.isEmpty()) return null
        val best = when (val old = previous?.best) {
            is SearchBest.Song -> tracks.firstOrNull { it.id == old.track.id }?.let(SearchBest::Song)
            is SearchBest.Entry -> cards.firstOrNull { it.key == old.card.key }?.let(SearchBest::Entry)
            null -> null
        } ?: tracks.firstOrNull()?.let(SearchBest::Song) ?: cards.firstOrNull()?.let(SearchBest::Entry)
        return preferPersonal(query, SearchResults(tracks, cards, best, !offline && previous?.hasMore == true))
    }

    /** A hit in the owner's private library must not be displaced by a remote homonym. */
    fun preferPersonal(query: String, result: SearchResults): SearchResults {
        val needle = key(query)
        if (needle.isEmpty()) return result
        val match = result.tracks.firstOrNull {
            (PersonalSongs.personalId(it.id) || it.id == PersonalSongs.SHARED_NOW || (it.alternate && PersonalSongs.bundled(it.id))) &&
                (it.id == needle || key(it.title) == needle || key(it.artistText + it.title) == needle)
        } ?: return result
        return result.copy(tracks = listOf(match) + result.tracks.filterNot { it.id == match.id }, best = SearchBest.Song(match))
    }
}
