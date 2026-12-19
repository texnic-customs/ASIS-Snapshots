package music.tune.android

import kotlin.math.roundToLong

/** A temporary reading guide for plain text only. It never replaces downloaded LRC. */
internal class RhythmLyrics private constructor(
    val plain: List<LyricsLine>,
    private val rows: List<Row>,
    val duration: Long,
    val sharedKey: String?,
) {
    private data class Token(val start: Int, val end: Int, val weight: Double, val pause: Double)
    private data class Row(val tokens: List<Token>, val weight: Double)

    // Marks belong to this temporary guide only, never to the source recording or LRC.
    private val anchors = java.util.TreeMap<Int, Long>()
    private val heard = java.util.TreeMap<Int, Long>()
    val detectedCount get() = heard.size
    val checkedCount get() = heard.size + anchors.keys.count { it !in heard }
    internal fun confirmedVocals() = heard.entries.take(500).joinToString("\n") { it.key.toString() + " " + it.value }
    private val history = ArrayDeque<Pair<Int, Long?>>()
    val anchorCount get() = anchors.size
    val canUndo get() = history.isNotEmpty()
    fun canAnchor(index: Int) = rows.getOrNull(index)?.tokens?.isNotEmpty() == true

    // The fast path is deliberately separate from both the seek table and the undo stack.
    // Its timestamp is the media position of the recognizer block, not a word onset.
    private var hint: Pair<Int, Long>? = null
    private var previousPosition = -1L
    private var displayed = -1

    fun preview(index: Int, blockMs: Long) {
        if (!canAnchor(index) || index in anchors || index in heard || blockMs !in 0L until duration) return
        hint = index to blockMs
    }

    fun clearPreview() {
        hint = null
        previousPosition = -1L
        displayed = -1
    }

    fun liveLine(lines: List<LyricsLine>, index: Int, now: Long, playing: Boolean): Int {
        if (previousPosition >= 0 && (now < previousPosition - 80 || now > previousPosition + 1_000 ||
                (!playing && now != previousPosition && kotlin.math.abs(now - previousPosition) > 160))) clearPreview()
        if (!playing && previousPosition >= 0 && displayed > index) return displayed
        previousPosition = now
        displayed = displayLine(lines, index, now, playing)
        return displayed
    }

    private fun displayLine(lines: List<LyricsLine>, index: Int, now: Long, playing: Boolean): Int {
        // Start the fade a little before the estimated onset. Never anticipate a
        // manual mark, cross a section break early, or advance while paused.
        val next = index + 1
        val nextAt = lines.getOrNull(next)?.position
        val fading = if (playing && nextAt != null && lines.visualLine(now, index) == next &&
            next !in anchors && canAnchor(next) && canAnchor(index)) next else index
        val (row, block) = hint ?: return fading
        if (row <= index || now - block > 4_000L || block - now > 2_500L) {
            hint = null
            return fading
        }
        if (!playing || row <= fading || row - index > 3 || now < block - 200L) return fading
        // Never skip over a correction or a known later onset.
        if ((next..row).any { it in anchors || it in heard }) return fading
        return row
    }

    /**
     * A view onto the original rows. Keep this independent of the beat grid and
     * the marks so a new match can't split the phrase under the listener's finger.
     */
    fun phrases(visualLines: (Int) -> Int, fits: (Int, Int) -> Boolean): List<IntRange> {
        val result = ArrayList<IntRange>(rows.size)
        while (result.size < rows.size) {
            val first = result.size
            if (!canAnchor(first)) {
                result.add(IntRange.EMPTY)
                continue
            }
            var last = first
            var lines = visualLines(first).coerceAtLeast(1)
            var words = rows[first].tokens.size
            while (lines < 3 && words < 10 && canAnchor(last + 1)) {
                if (rows[last].tokens.size > 5 || plain[last].text.trimEnd().last() in ".?!…") break
                val next = last + 1
                val nextWords = rows[next].tokens.size
                val nextLines = visualLines(next).coerceAtLeast(1)
                if (nextWords > 5 || words + nextWords > 10 || lines + nextLines > 3 || !fits(first, next)) break
                lines += nextLines
                words += nextWords
                last = next
            }
            val phrase = first..last
            repeat(last - first + 1) { result.add(phrase) }
        }
        return result
    }

    fun anchor(index: Int, at: Long): Boolean {
        if (!canAnchor(index)) return false
        val left = anchors.lowerEntry(index)
        val right = anchors.higherEntry(index)
        // Reserve at least one millisecond per row, including instrumental breaks.
        val earliest = left?.let { it.value + (index - it.key) } ?: index.toLong()
        val latest = right?.let { it.value - (it.key - index) } ?: duration - (rows.size - index)
        if (at !in earliest..latest) return false
        clearPreview()
        if (anchors[index] != at) {
            // Explicit corrections take precedence over a recognition hypothesis.
            heard.entries.removeAll { (i, t) ->
                i == index || (i < index && t + index - i > at) || (i > index && t - i + index < at)
            }
            if (history.size >= 64) history.removeFirst()
            history.addLast(index to anchors.put(index, at))
        }
        return true
    }

    fun undo() {
        val (index, previous) = history.removeLastOrNull() ?: return
        clearPreview()
        heard.clear()
        if (previous == null) anchors.remove(index) else anchors[index] = previous
    }

    fun reset() {
        clearPreview()
        heard.clear()
        anchors.clear()
        history.clear()
    }

    fun detected(index: Int, at: Long): Boolean {
        if (!canAnchor(index) || index in anchors || index in heard || at < index ||
            at > duration - (rows.size - index)) return false
        // Even a confident match must leave room for the phrases on each side.
        for (marks in listOf(anchors,heard)) {
            val lower = marks.lowerEntry(index)
            val upper = marks.higherEntry(index)
            if (lower != null && at - lower.value < 180L * (index - lower.key)) return false
            if (upper != null && upper.value - at < 180L * (upper.key - index)) return false
        }
        heard[index] = at
        if (hint?.first == index) hint = null
        return true
    }

    /**
     * Keep the vocal window stable when the first tempo estimate arrives. Each word
     * can move towards a subdivision, never across its neighbours. Explicit punctuation
     * and section headings reserve silent time instead of stretching the last word.
     */
    fun timeline(bpm: Int = 0, beatAtMs: Long? = null, includeWords: Boolean = true): List<LyricsLine> {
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
        // Interpolate in syllable-weighted time, including the intro and outro.
        // The two virtual boundaries keep the extrapolated rows inside the recording.
        val base = DoubleArray(rows.size + 1)
        base[0] = edge
        rows.forEachIndexed { i, row -> base[i + 1] = base[i] + row.weight * unit }
        val times = LongArray(rows.size + 1)
        var sourceStart = 0.0
        var targetStart = 0L
        var first = 0
        fun segment(next: Int, sourceEnd: Double, targetEnd: Long) {
            val rate = (targetEnd - targetStart) / (sourceEnd - sourceStart)
            for (i in first until next) {
                val value = targetStart + (base[i] - sourceStart) * rate
                val min = if (i == 0) 0L else times[i - 1] + 1
                val max = targetEnd - (next - i)
                times[i] = stamp(value, beat, rows[i].weight * unit * rate).coerceIn(min, max)
            }
            times[next] = targetEnd
            sourceStart = sourceEnd
            targetStart = targetEnd
            first = next + 1
        }
        val marks = if (heard.isEmpty()) anchors else java.util.TreeMap(heard).apply { putAll(anchors) }
        for ((i, at) in marks) segment(i, base[i], at)
        // An instrumental outro or a long break can stretch an entire fast verse.
        // Estimate only the next couple of rows from recent, confirmed local pace.
        // Leave the rest of the track, section boundaries and all marks in place.
        val last = first - 1
        val prev = heard.lowerEntry(last)
        if (prev != null && first < rows.size && last in heard) {
            val span = last - prev.key
            val elapsed = targetStart - prev.value
            if (span in 1..3 && elapsed / span in 400L..6_000L &&
                (prev.key..last).all(::canAnchor) && anchors.subMap(prev.key, last).isEmpty()) {
                val pace = elapsed / (base[last] - base[prev.key])
                val remaining = (duration - targetStart) / (duration - sourceStart)
                // Both slower and faster new verses get a local estimate. Reject
                // instrumental gaps and avoid moving an entire later chorus.
                if (pace <= remaining * 1.8) {
                    for (i in first..minOf(first + 1, rows.lastIndex)) {
                        if (!canAnchor(i)) break
                        val projected = ((base[i] - sourceStart) * pace).roundToLong()
                        if (projected !in 350L..6_000L) break
                        val at = targetStart + projected
                        if (at >= duration - (rows.size - i)) break
                        segment(i, base[i], stamp(at.toDouble(), beat, projected.toDouble())
                            .coerceIn(targetStart + 180L, duration - (rows.size - i)))
                    }
                }
            }
        }
        val tailRate = (duration - targetStart) / (duration - sourceStart)
        segment(rows.size, duration.toDouble(), duration)
        if (!includeWords) return plain.mapIndexed { i, line -> LyricsLine(times[i], line.text) }
        // Preserve the tail in proportion to any stretch after the last mark.
        times[rows.size] = (duration - (duration - base.last()) * tailRate).roundToLong()
            .coerceIn(times[rows.lastIndex] + 1, duration)
        return rows.mapIndexed { i, row ->
            val start = times[i]
            val stop = times[i + 1]
            val scale = (stop - start) / row.weight
            var cursor = start.toDouble()
            val words = ArrayList<LyricsWord>(row.tokens.size)
            for ((index, token) in row.tokens.withIndex()) {
                val span = token.weight * scale
                val at = if (index == 0) start else stamp(cursor, beat / 4, span).coerceAtLeast(start)
                val end = (cursor + span).roundToLong().coerceAtMost(stop)
                cursor += (token.weight + token.pause) * scale
                val prev = words.lastOrNull()
                if (at >= end || (prev != null && at <= prev.position)) continue
                if (prev != null && at < requireNotNull(prev.until)) {
                    words[words.lastIndex] = prev.copy(until = at)
                }
                words.add(LyricsWord(at, token.start, token.end, end))
            }
            LyricsLine(start, plain[i].text, words)
        }
    }

    companion object {
        private val token = Regex("""\S+""")
        private const val VOWELS = "аеёиоуыэюяaeiouy"

        fun create(lines: List<LyricsLine>, duration: Long, shared: Boolean = false): RhythmLyrics? {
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
            if (rows.none { it.tokens.isNotEmpty() }) return null
            val key = if (shared) digest(lines.joinToString("\n") { it.text }) else null
            return RhythmLyrics(lines, rows, duration, key)
        }
    }
}
