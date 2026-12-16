package music.tune.android

// Strict, bounded subset of https://github.com/tranxuanthang/lyricsfile/blob/main/SPECIFICATION.md
// Only block maps and sequences of 1.0 are read. No YAML loader, references, tags or
// unbounded recursion. Any unsupported document leaves the existing LRC path intact.
internal fun lyricsfileWords(track: Track, raw: String): List<LyricsLine> =
    try {
        require(raw.length in 1..384 * 1024 && track.duration > 0 && '\uFFFD' !in raw)
        LyricsfileReader(track, raw).read()
    } catch (_: IllegalArgumentException) {
        emptyList()
    }

private class LyricsfileReader(private val track: Track, raw: String) {
    private data class Field(val indent: Int, val item: Boolean, val key: String, val value: String)
    private data class Segment(val text: String, val start: Long, val end: Long?)
    private val fields = ArrayList<Field>()
    private var cursor = 0
    private var totalText = 0
    private var totalWords = 0
    private val peek: Field? get() = fields.getOrNull(cursor)

    init {
        var literalPlain = false
        var docStart = false
        var docEnd = false
        for (row in raw.removePrefix("\uFEFF").lineSequence()) {
            require(row.length <= 4096)
            val body = row.trimStart(' ')
            val indent = row.length - body.length
            if (body.isEmpty() || body.startsWith('#')) continue
            if (literalPlain && indent > 0) continue
            literalPlain = false
            require(!docEnd && indent <= 24 && '\t' !in body)
            if (row == "---" && fields.isEmpty() && !docStart) { docStart = true; continue }
            if (row == "...") { docEnd = true; continue }
            val item = body.startsWith("- ")
            val entry = if (item) body.drop(2) else body
            val split = entry.indexOf(':')
            require(split in 1..16 && (split == entry.lastIndex || entry[split + 1] == ' '))
            val key = entry.take(split)
            val value = entry.substring(split + 1).trim(' ')
            literalPlain = indent == 0 && key == "plain" && value in setOf("|", "|-", "|+", ">", ">-", ">+")
            require(fields.size < 18_000)
            fields.add(Field(indent, item, key, if (literalPlain) "''" else value))
        }
    }

    private fun take(): Field = requireNotNull(peek).also { cursor++ }

    fun read(): List<LyricsLine> {
        val seen = mutableSetOf<String>()
        val lines = mutableListOf<LyricsLine>()
        while (peek != null) {
            val f = take()
            require(f.indent == 0 && !f.item && seen.add(f.key))
            when (f.key) {
                "version" -> require(f.value == "'1.0'" || f.value == "\"1.0\"")
                "metadata" -> { require(f.value.isEmpty()); metadata() }
                "plain" -> scalar(f.value)
                "lines" -> {
                    require(f.value.isEmpty())
                    val indent = requireNotNull(peek).indent
                    while (peek?.item == true && peek?.indent == indent) {
                        require(lines.size < 800)
                        val parts = mutableListOf<Segment>()
                        val line = segment(parts)
                        require(line.start >= (lines.lastOrNull()?.position ?: 0L))
                        totalText += line.text.length
                        require(totalText <= 80_000)
                        lines.add(LyricsLine(line.start, line.text, wordOffsets(line, parts)))
                    }
                }
                else -> throw IllegalArgumentException()
            }
        }
        require(seen.containsAll(listOf("version", "metadata", "lines")))
        return if (lines.any { it.words.isNotEmpty() }) lines else emptyList()
    }

    private fun metadata() {
        val indent = requireNotNull(peek).indent
        require(indent > 0)
        val meta = mutableMapOf<String, String>()
        while (peek?.indent == indent) {
            val f = take()
            require(!f.item && f.key !in meta)
            when (f.key) {
                "title", "artist", "album", "language" -> meta[f.key] = scalar(f.value)
                "duration_ms" -> {
                    val ms = number(f.value)
                    require(ms > 0 && !lyricsDurationChanged(track.duration, ms))
                    meta[f.key] = f.value
                }
                // Sign convention is unspecified in 1.0. Never guess.
                "offset_ms" -> { require(f.value == "0"); meta[f.key] = f.value }
                "instrumental" -> { require(f.value == "false"); meta[f.key] = f.value }
                else -> throw IllegalArgumentException()
            }
        }
        val title = requireNotNull(meta["title"])
        val artist = requireNotNull(meta["artist"])
        require(title.isNotBlank() && artist.isNotBlank() && lyricsMatch(track, LyricsHit(null, title, artist, 0)))
    }

    // Only lines may have a words collection. The second level cannot descend.
    private fun segment(parts: MutableList<Segment>?): Segment {
        val start = requireNotNull(peek)
        require(start.item)
        val indent = start.indent + 2
        val seen = mutableSetOf<String>()
        var text: String? = null
        var from: Long? = null
        var until: Long? = null
        while (seen.isEmpty() || (peek?.indent == indent && peek?.item == false)) {
            val f = take()
            require(seen.add(f.key))
            when (f.key) {
                "text" -> text = scalar(f.value).also { require(it.length <= 600) }
                "start_ms" -> from = number(f.value)
                "end_ms" -> until = number(f.value)
                "words" -> {
                    require(parts != null)
                    if (f.value == "[]") continue
                    require(f.value.isEmpty())
                    val nested = requireNotNull(peek)
                    require(nested.item && nested.indent >= indent)
                    while (peek?.item == true && peek?.indent == nested.indent) {
                        require(parts.size < 600 && ++totalWords <= 6000)
                        parts.add(segment(null))
                    }
                }
                else -> throw IllegalArgumentException()
            }
        }
        val position = requireNotNull(from)
        require(position < track.duration && (until == null || until >= position))
        return Segment(requireNotNull(text), position, until)
    }

    private fun wordOffsets(line: Segment, parts: List<Segment>): List<LyricsWord> {
        if (parts.isEmpty()) return emptyList()
        val words = mutableListOf<LyricsWord>()
        var offset = 0
        var previous = line.start
        for ((i, part) in parts.withIndex()) {
            require(part.start >= previous && line.text.startsWith(part.text, offset))
            previous = part.start
            val end = part.end ?: parts.getOrNull(i + 1)?.start ?: line.end
            require(line.end == null || (part.start < line.end && (end == null || end <= line.end)))
            val first = part.text.indexOfFirst { !it.isWhitespace() }
            if (first >= 0) {
                require(end == null || end > part.start)
                // Kotlin String indices are UTF-16, just like Android spans and LyricsWord.
                words.add(LyricsWord(part.start, offset + first, offset + part.text.trimEnd().length, end))
            }
            offset += part.text.length
        }
        require(offset == line.text.length)
        return words
    }

    private fun number(raw: String): Long {
        require(raw.length in 1..10 && raw.all { it in '0'..'9' })
        return raw.toLong().also { require(it <= track.duration + 1_500L) }
    }

    private fun scalar(raw: String): String {
        require(raw.isNotEmpty())
        val decoded = when (val quote = raw.first()) {
            '\'', '"' -> {
                require(raw.length >= 2 && raw.last() == quote)
                var i = 1
                buildString {
                    while (i < raw.lastIndex) {
                        val c = raw[i++]
                        when {
                            c == quote -> {
                                require(quote == '\'' && i < raw.lastIndex && raw[i++] == quote)
                                append(quote)
                            }
                            quote == '"' && c == '\\' -> {
                                require(i < raw.lastIndex)
                                when (val esc = raw[i++]) {
                                    '\\', '"', '/' -> append(esc)
                                    'u' -> {
                                        require(i + 4 <= raw.lastIndex)
                                        val hex = raw.substring(i, i + 4)
                                        require(hex.all { it.isDigit() || it in 'A'..'F' || it in 'a'..'f' })
                                        append(hex.toInt(16).toChar())
                                        i += 4
                                    }
                                    else -> throw IllegalArgumentException()
                                }
                            }
                            else -> append(c)
                        }
                    }
                }
            }
            else -> {
                require(quote !in "!&*[]{}|>%@#" && ": " !in raw && " #" !in raw && raw != "~")
                raw
            }
        }
        require(decoded.none { it.isISOControl() || it == '\uFFFD' })
        decoded.forEachIndexed { index, c ->
            if (c.isHighSurrogate()) require(decoded.getOrNull(index + 1)?.isLowSurrogate() == true)
            if (c.isLowSurrogate()) require(decoded.getOrNull(index - 1)?.isHighSurrogate() == true)
        }
        return decoded
    }
}
