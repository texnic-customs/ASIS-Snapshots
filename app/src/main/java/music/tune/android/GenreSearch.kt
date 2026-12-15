package music.tune.android

/** Search only genre stations delivered with this page. Keep their original IDs,
 * colors and seeds, and restore every section when the search is cleared. */
internal class GenreSearch(private val shelves: List<Shelf>) {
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
        val hits = genres.filter { (_, fields) ->
            fields.any { query in it } || terms.all { term -> fields.any { term in it } }
        }
        if (hits.isEmpty()) return emptyList()
        val (exact, rest) = hits.partition { (_, fields) -> query in fields }
        return listOf(Shelf("Жанры", (exact + rest).map { it.first }))
    }

    companion object {
        private val separators = Regex("[^\\p{L}\\p{N}]+")
        private fun words(value: String) = creditKey(value).split(separators).filter(String::isNotEmpty)
        private fun key(value: String) = words(value).joinToString("")
    }
}
