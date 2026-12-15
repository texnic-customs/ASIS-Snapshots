package music.tune.android

import kotlin.math.roundToLong

/** A temporary reading guide for plain text only. It never replaces downloaded LRC. */
internal class RhythmLyrics private constructor(
    val plain: List<LyricsLine>,
    private val rows: List<Row>,
    val duration: Long,
) {
    private data class Token(val start: Int, val end: Int, val weight: Double, val pause: Double)
    private data class Row(val tokens: List<Token>, val weight: Double)

    /**
     * Keep the vocal window stable when the first tempo estimate arrives. Each word
     * can move towards a subdivision, never across its neighbours. Explicit punctuation
     * and section headings reserve silent time instead of stretching the last word.
     */
    fun timeline(bpm: Int = 0, beatAtMs: Long? = null): List<LyricsLine> {
        val total = rows.sumOf { it.weight }
        val edge = (duration * .065).coerceAtMost(9_000.0)
        val unit = (duration - edge * 1.8) / total
        val beat = if (bpm in 65..180) 60_000.0 / bpm else 0.0
        val origin = beatAtMs?.toDouble() ?: 0.0
        fun stamp(value: Double, step: Double, span: Double): Long {
            if (step <= 0.0) return value.roundToLong()
            val closest = origin + ((value - origin) / step).roundToLong() * step
            val limit = minOf(135.0, span * .24)
            return (value + (closest - value).coerceIn(-limit, limit)).roundToLong()
        }
        var cursor = edge
        var lastPosition = -1L
        return rows.mapIndexed { i, row ->
            val stop = cursor + row.weight * unit
            val latest = duration - (rows.size - i)
            val start = stamp(cursor, beat, stop - cursor).coerceIn(lastPosition + 1, latest)
            lastPosition = start
            val words = row.tokens.mapIndexedNotNull { index, token ->
                val span = token.weight * unit
                val at = if (index == 0) start else stamp(cursor, beat / 4, span).coerceAtLeast(start)
                val end = (cursor + span).roundToLong().coerceAtMost(duration)
                cursor += (token.weight + token.pause) * unit
                if (end > at) LyricsWord(at, token.start, token.end, end) else null
            }
            cursor = stop
            LyricsLine(start, plain[i].text, words)
        }
    }

    companion object {
        private val token = Regex("""\S+""")
        private const val VOWELS = "аеёиоуыэюяaeiouy"

        fun create(lines: List<LyricsLine>, duration: Long): RhythmLyrics? {
            if (duration < maxOf(1_000L, lines.size.toLong()) ||
                lines.any { it.position != null && it.text.isNotBlank() }) return null
            val rows = lines.map { line ->
                val value = line.text.trim()
                if (value.isBlank() || (value.startsWith('[') && value.endsWith(']'))) return@map Row(emptyList(), 3.0)
                val tokens = token.findAll(line.text).mapNotNull { match ->
                    val word = match.value
                    val length = word.count(Char::isLetterOrDigit)
                    if (length == 0) return@mapNotNull null
                    val syllables = word.count { it.lowercaseChar() in VOWELS }
                    val weight = if (syllables > 0) .55 + .72 * syllables else .65 + length * .22
                    val pause = when (word.last()) {
                        '.', '!', '?', '…' -> 1.2
                        ',', ':', ';' -> .6
                        else -> .0
                    }
                    Token(match.range.first, match.range.last + 1, weight, pause)
                }.toList()
                Row(tokens, .8 + tokens.sumOf { it.weight + it.pause })
            }
            return if (rows.any { it.tokens.isNotEmpty() }) RhythmLyrics(lines, rows, duration) else null
        }
    }
}
