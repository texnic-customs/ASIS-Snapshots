package music.tune.android

import java.util.Locale

/** Match only the loaded list. A query may mix artist and title in either order. */
internal class TrackListQuery(input: String) {
    private val words = normalize(input).split(whitespace).filter(String::isNotEmpty).distinct()
    val empty get() = words.isEmpty()

    fun matches(title: String, artists: String): Boolean {
        if (empty) return true
        val text = normalize("$title $artists")
        return words.all { it in text }
    }

    companion object {
        private val whitespace = Regex("""[\s\p{Z}]+""")
        private fun normalize(value: String) = value.lowercase(Locale.ROOT).replace('ё', 'е')
        fun useful(trackCount: Int) = trackCount > 1
    }
}
