package music.tune.android

/** Search only genre stations delivered with this page. Keep their original IDs,
 * colors and seeds, and restore every section when the search is cleared. */
internal class GenreSearch(private val shelves: List<Shelf>, private val allSections: Boolean = false) {
    private val genres = shelves.flatMap { shelf ->
        shelf.cards.mapNotNull { card ->
            val seeds = card.stationSeeds().filter { it.startsWith("genre:") }
            if (card.kind != Kind.WAVE || seeds.isEmpty()) return@mapNotNull null
            val labels = listOf(card.title) + seeds.map { it.substringAfter(':') }
            card to labels.map(::key)
        }
    }.distinctBy { it.first.key }

    fun filter(input: String): List<Shelf> {
        val query = key(input)
        if (query.isEmpty()) return shelves
        val terms = words(input)
        if (allSections) return shelves.mapNotNull { shelf ->
            val matches = shelf.cards.filter { card ->
                val labels = words(card.title + " " + card.stationSeeds().joinToString(" ") + " " + shelf.title)
                val expanded = labels + aliases.filter { group -> group.any { word -> labels.any { it.startsWith(word) } } }.flatten()
                query in expanded.joinToString("") || terms.filter { it.length > 1 }.let { tokens ->
                    tokens.isNotEmpty() && tokens.all { part -> expanded.any { part in it || (it.length >= 4 && part.startsWith(it)) } }
                }
            }.distinctBy { it.key }.sortedByDescending { key(it.title) == query }
            if (matches.isEmpty()) null else Shelf(shelf.title, matches)
        }
        val hits = genres.filter { (_, fields) ->
            fields.any { query in it } || terms.all { term -> fields.any { term in it } }
        }
        if (hits.isEmpty()) return emptyList()
        val (exact, rest) = hits.partition { (_, fields) -> query in fields }
        return listOf(Shelf("Жанры", (exact + rest).map { it.first }))
    }

    companion object {
        private val aliases = listOf(
            listOf("машин", "рул", "еду", "авто", "дорог", "drive", "car"),
            listOf("тренир", "занима", "спорт", "workout", "gym"),
            listOf("учусь", "учеб", "учит", "study"), listOf("бег", "беж", "run"),
            listOf("работ", "work"), listOf("усну", "сон", "спать", "sleep"),
            listOf("прогул", "гуля", "walk"), listOf("отдых", "relax"), listOf("утро", "просну", "пробуж", "wake")
        )
        private val separators = Regex("[^\\p{L}\\p{N}]+")
        private fun words(value: String) = creditKey(value).split(separators).filter(String::isNotEmpty)
        private fun key(value: String) = words(value).joinToString("")
    }
}
