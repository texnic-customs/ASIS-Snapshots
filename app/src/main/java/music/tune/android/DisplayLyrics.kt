package music.tune.android

import kotlin.math.abs

private val fragmentToken = Regex("""\S+""")

/**
 * A view of the selected lyrics, after source matching and cache validation.
 * Keep the original enhanced LRC intact for editing/export. The player seeks
 * to the first timestamp in each phrase and paints the complete phrase.
 */
internal fun LyricsText.displayLyrics(): LyricsText {
    if (lines.isEmpty()) return this
    val rows = lines.map { row ->
        if (row.words.isEmpty()) row
        else LyricsLine(row.position ?: row.words.first().position, row.text)
    }
    // A personal transcript has explicit user-defined calibration targets.
    if (source == LyricsSource.LOCAL) return copy(lines = rows)

    val counts = IntArray(rows.size) { i ->
        val s = rows[i].text.trim()
        if (s.isEmpty() || s.startsWith('[') || s.endsWith(']') ||
            s.startsWith('(') && s.endsWith(')') || s.none(Char::isLetterOrDigit)) 0
        else fragmentToken.findAll(s).take(9).count()
    }
    if (counts.none { it == 1 }) return copy(lines = rows)

    // Choose bounded phrases globally rather than chopping every N words and
    // stranding a one-word tail. Preserve pauses, sections and complete lines.
    val cost = IntArray(rows.size + 1)
    val next = IntArray(rows.size)
    for (first in rows.indices.reversed()) {
        val single = counts[first] == 1
        cost[first] = cost[first + 1] + if (single) 30 else 0
        next[first] = first + 1
        if (counts[first] == 0) continue
        val start = rows[first].position
        var tokens = counts[first]
        var characters = rows[first].text.length
        var singles = if (single) 1 else 0
        var boundaryCost = 0
        for (i in first + 1 until minOf(rows.size, first + 8)) {
            if (counts[i] == 0) break
            val previous = rows[i - 1]
            val stamp = rows[i].position
            if (start != null && stamp != null) {
                val gap = stamp - (previous.position ?: break)
                if (gap !in 0L..1_650L || stamp - start !in 0L..5_200L) break
                // Only connect a full timed line to a stray rapid syllable.
                if (maxOf(counts[i], counts[i - 1]) >= 3 &&
                    (i != first + 1 || minOf(counts[i], counts[first]) != 1 || gap > 800)) break
            } else if (start != stamp || counts[i] > 2 || counts[first] > 2) break
            val punctuation = previous.text.trimEnd().lastOrNull()
            if (punctuation != null && punctuation in ".?!…") boundaryCost += 12
            if (punctuation == ',') boundaryCost += 3
            characters += rows[i].text.length + 1
            tokens += counts[i]
            if (tokens > 8 || characters > 56) break
            if (counts[i] == 1) singles++
            if (singles == 0) continue
            val score = cost[i + 1] + 4 + abs(5 - tokens) + boundaryCost
            if (score < cost[first]) {
                cost[first] = score
                next[first] = i + 1
            }
            if (counts[first] >= 3 || counts[i] >= 3) break
        }
    }
    val result = ArrayList<LyricsLine>()
    var i = 0
    while (i < rows.size) {
        val end = next[i]
        result += if (end == i + 1) rows[i] else LyricsLine(
            rows[i].position, rows.subList(i, end).joinToString(" ") { it.text.trim() })
        i = end
    }
    return copy(lines = result)
}
