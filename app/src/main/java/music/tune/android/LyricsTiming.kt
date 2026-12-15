package music.tune.android

import kotlin.math.abs

internal enum class LyricsTiming { PLAIN, LINES, WORDS }

/** UTF-16 offsets into the visible line, with an exclusive end for Android spans. */
internal data class LyricsWord(val position: Long, val start: Int, val end: Int, val until: Long?)

internal fun lyricsDurationChanged(a: Long, b: Long) = a > 0 && b > 0 && abs(a - b) > 1_500

// Keep source priority on ties, but a plain TXT must not conceal a synchronized recording.
internal fun bestLyrics(vararg candidates: LyricsText?): LyricsText =
    candidates.filterNotNull().filter { text -> text.lines.any { it.text.isNotBlank() } }
        .maxByOrNull { it.timing.ordinal } ?: LyricsText()

// Derive the cursor from the media clock on every update. Never extrapolate using
// wall time, so pauses, speed changes, reverse seeks and repeats behave identically.
internal fun List<LyricsLine>.lineAt(positionMs: Long): Int {
    var low = 0
    var high = size
    while (low < high) {
        val mid = (low + high) ushr 1
        val time = this[mid].position
        if (time != null && time <= positionMs) low = mid + 1 else high = mid
    }
    return low - 1
}

internal fun LyricsLine.wordAt(positionMs: Long): Int = words.indexOfLast {
    it.position <= positionMs && (it.until == null || positionMs < it.until)
}

private const val TIME = """(\d{1,6}):([0-5]?\d)(?:[.,](\d+))?"""
private val lineStamp = Regex("""\[""" + TIME + """\]""")
private val wordStamp = Regex("<" + TIME + ">")
private val offsetTag = Regex("""(?im)^\s*\[offset:\s*([+-]?\d{1,9})\]""")

private fun MatchResult.timeMs(): Long {
    val (_, minutes, seconds, fraction) = groupValues
    return minutes.toLong() * 60_000 + seconds.toLong() * 1_000 + fraction.take(3).padEnd(3, '0').toLong()
}

private fun stampedLine(raw: String, lineTime: Long, shift: Long): LyricsLine {
    val position = (lineTime + shift).coerceAtLeast(0)
    if ('<' !in raw) return LyricsLine(position, raw)
    val markers = wordStamp.findAll(raw).toList()
    if (markers.isEmpty()) return LyricsLine(position, raw)
    val visible = StringBuilder(raw.substring(0, markers.first().range.first).trimStart())
    val words = mutableListOf<LyricsWord>()
    val times = markers.map { (it.timeMs() + shift).coerceAtLeast(0) }
    if (visible.isNotBlank() && times.first() > position) {
        words.add(LyricsWord(position, 0, visible.trimEnd().length, times.first()))
    }
    for ((i, marker) in markers.withIndex()) {
        val end = markers.getOrNull(i + 1)?.range?.first ?: raw.length
        val part = raw.substring(marker.range.last + 1, end).let { if (visible.isEmpty()) it.trimStart() else it }
        val start = part.indexOfFirst { !it.isWhitespace() }
        val until = times.getOrNull(i + 1)
        if (start >= 0 && times[i] >= position && (until == null || until > times[i])) {
            words.add(LyricsWord(times[i], visible.length + start, visible.length + part.trimEnd().length, until))
        }
        visible.append(part)
    }
    // Out-of-order word tags are unreliable. Keep the line and its own timestamp.
    return LyricsLine(position, visible.trimEnd().toString(),
        if (times.zipWithNext().any { (a, b) -> a > b }) emptyList() else words)
}

internal fun parseLyrics(text: String): List<LyricsLine> {
    val content = text.removePrefix("\ufeff")
    val offset = offsetTag.find(content)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
    val lines = mutableListOf<LyricsLine>()
    for (row in content.lineSequence()) {
        val line = row.trim()
        if (line.isEmpty()) continue
        var index = 0
        val stamps = mutableListOf<Long>()
        while (index < line.length) {
            val marker = lineStamp.matchAt(line, index) ?: break
            stamps.add(marker.timeMs())
            index = marker.range.last + 1
            while (index < line.length && line[index].isWhitespace()) index++
        }
        val body = line.substring(index)
        if (stamps.isEmpty()) {
            val first = wordStamp.matchAt(body, 0)
            if (first != null) stamps.add(first.timeMs())
            else {
                if (!(line.startsWith("[") && line.endsWith("]") && ':' in line)) lines.add(LyricsLine(null, line))
                continue
            }
        }
        // Repeated line tags reuse the same relative word positions.
        for (stamp in stamps) lines.add(stampedLine(body, stamps.first(), offset + stamp - stamps.first()))
    }
    return lines.sortedBy { it.position ?: Long.MAX_VALUE }
}
