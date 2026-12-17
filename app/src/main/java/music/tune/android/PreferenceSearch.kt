package music.tune.android

/** Only labels from currently available settings are indexed. No profile,
 * mirror address, filename or query is persisted or sent to a provider. */
internal class PreferenceSearch(val title: String, val section: String, keywords: String = "") {
    private val name = normalize(title)
    private val category = normalize(section)
    private val extra = normalize(keywords)
    fun rank(words: List<String>): Int {
        if (words.isEmpty()) return 0
        val query = words.joinToString(" ")
        if (query == name) return 0
        if (name.startsWith(query)) return 1
        if (name.contains(query)) return 2
        if (words.all { name.contains(it) || extra.contains(it) }) return 3
        if (words.all { name.contains(it) || extra.contains(it) || category.contains(it) }) return 4
        return -1
    }

    companion object {
        private val separators = Regex("[^\\p{L}\\p{N}]+")
        private fun normalize(value: String) = value.lowercase().replace('ё','е').replace("флак", "flac")
            .replace(separators, " ").trim()
        fun words(query: String) = normalize(query).split(' ').filter(String::isNotBlank).distinct()
    }
}

internal data class LyricSettingsVisibility(val automatic: Boolean, val lrclib: Boolean, val netEase: Boolean) {
    val canSearch get() = automatic && (lrclib || netEase)
    val priority get() = automatic && lrclib && netEase
    val mirror get() = automatic && lrclib
}
