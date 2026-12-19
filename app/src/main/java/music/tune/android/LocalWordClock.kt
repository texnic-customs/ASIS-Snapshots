package music.tune.android

import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicReferenceArray
import kotlin.math.abs

/**
 * One explicitly opened lyric session, fed only by the primary player's PCM processor.
 * The decoder runs elsewhere. No file, network, microphone or recognizer in the audio callback.
 */
internal class LocalWordClock(lines: List<LyricsLine>, private val detached: Boolean = false) : AutoCloseable {
    data class Chunk(val pcm: ByteArray, val positionMs: Long, val generation: Int)

    companion object {
        private const val RATE = 16_000
        private const val PERIOD_MS = 200
        private const val CHUNK_BYTES = RATE * PERIOD_MS / 1000 * 2
        private val serial = AtomicInteger()
        private val current = AtomicReference<Session?>()

        fun flush() {
            current.get()?.stream = Stream()
        }

        fun sample(pcm: ByteBuffer, rate: Int, channels: Int, timestampUs: () -> Long) {
            val session = current.get() ?: return
            if (rate !in 8_000..384_000 || channels !in 1..32 || pcm.remaining() < channels * 2) return
            val stream = session.stream
            stream.consume(pcm, rate, channels, timestampUs())
        }
    }

    private class Session {
        @Volatile var stream = Stream()
    }

    private val session = AtomicReference<Session?>()
    private val matches by lazy(LazyThreadSafetyMode.NONE) { PhraseIndex(lines) }

    @Synchronized fun start() {
        val next = Session()
        session.set(next)
        if (!detached) current.set(next)
    }

    @Synchronized override fun close() {
        session.getAndSet(null)?.let { current.compareAndSet(it, null) }
    }

    private fun activeStream(): Stream? = session.get()?.takeIf { detached || it === current.get() }?.stream
    fun fileSamples(pcm: ByteBuffer, rate: Int, channels: Int, hintUs: Long) {
        check(detached)
        require(rate in 8_000..384_000 && channels in 1..8)
        activeStream()?.consume(pcm, rate, channels, hintUs)
    }
    val generation: Int get() = activeStream()?.queue?.generation ?: -1
    fun poll(): Chunk? = activeStream()?.queue?.poll()?.takeIf { it.generation == generation }
    fun match(words: List<Pair<String, Long>>, expectedLine: Int): Pair<Int, Long>? =
        matches.find(words, expectedLine)
    fun preview(partial: String, expectedLine: Int): Int? =
        matches.preview(partial, expectedLine)

    /** Single producer and single consumer. Abandon the entire old epoch on overrun. */
    private class Queue {
        val generation = serial.incrementAndGet()
        private val slots = AtomicReferenceArray<Chunk?>(12) // 2.4 s, less than 80 KiB of PCM
        private var write = 0
        private var read = 0

        fun offer(pcm: ByteArray, positionMs: Long): Boolean {
            if (slots.get(write) != null) return false
            slots.set(write, Chunk(pcm, positionMs, generation))
            write = (write + 1) % slots.length()
            return true
        }

        fun poll(): Chunk? {
            val chunk = slots.getAndSet(read, null) ?: return null
            read = (read + 1) % slots.length()
            return chunk
        }
    }

    /** All mutable PCM state belongs to this stream and its single audio-thread writer. */
    private class Stream {
        @Volatile var queue = Queue()
        private var rate = 0
        private var channels = 0
        private var originUs = 0L
        private var lastHintUs = -1L
        private var frames = 0L
        private var nextMs = 0L
        private var output = ByteArray(CHUNK_BYTES)
        private var offset = 0
        private var weight = 0
        private var sum = 0L

        fun consume(buffer: ByteBuffer, rate: Int, channels: Int, hintUs: Long) {
            val expected = if (this.rate > 0) originUs + frames * 1_000_000L / this.rate else 0L
            val valid = hintUs >= 0L
            if (this.rate == 0 && !valid) return // no media clock yet
            if (rate != this.rate || channels != this.channels ||
                (valid && hintUs != lastHintUs && abs(hintUs - expected) > 40_000L)) {
                if (this.rate > 0) queue = Queue()
                this.rate = rate
                this.channels = channels
                originUs = if (valid) hintUs else expected
                nextMs = originUs / 1000
                offset = 0
                frames = 0L
                sum = 0L
                weight = 0
            }
            if (valid) lastHintUs = hintUs
            val stride = channels * 2
            val count = buffer.remaining() / stride
            frames += count
            var pos = buffer.position()
            repeat(count) {
                var mono = buffer.getShort(pos).toInt()
                for (ch in 1 until channels) mono += buffer.getShort(pos + ch * 2)
                mono /= channels
                pos += stride
                // Integrate over the exact output interval, including fractional input frames.
                // The remainder carries across arbitrary buffer boundaries, even at 44.1 kHz.
                var left = RATE
                while (left > 0) {
                    val n = minOf(left, rate - weight)
                    sum += mono * n
                    weight += n
                    left -= n
                    if (weight == rate) {
                        val value = (sum / rate).toInt()
                        output[offset++] = value.toByte()
                        output[offset++] = (value shr 8).toByte()
                        sum = 0
                        weight = 0
                        if (offset == CHUNK_BYTES) emit()
                    }
                }
            }
        }

        private fun emit() {
            if (!queue.offer(output, nextMs)) {
                queue = Queue().also { it.offer(output, nextMs) }
            }
            nextMs += PERIOD_MS
            output = ByteArray(CHUNK_BYTES)
            offset = 0
        }
    }
}

/**
 * Match only a heard line onset. A recognizer can omit or invent one word, or miss a
 * single letter in a longer word. Never derive an onset from a lone word or filler.
 */
private class PhraseIndex(lines: List<LyricsLine>) {
    private val tokens = Regex("""[\p{L}\p{Nd}]+""")
    private val text = ArrayList<String>()
    private val starts = HashMap<String, MutableList<Pair<Int,Int>>>()
    private val second = HashMap<String, MutableList<Pair<Int,Int>>>()

    init {
        lines.forEachIndexed { index, line ->
            val raw = line.text.trim()
            if (raw.startsWith('[') && raw.endsWith(']')) return@forEachIndexed
            val begin = text.size
            for (token in tokens.findAll(normalize(raw))) text.add(token.value)
            if (text.size >= begin + 4) second.getOrPut(text[begin+1]) { mutableListOf() }.add(index to begin + 1)
            if (text.size > begin) starts.getOrPut(text[begin]) { mutableListOf() }.add(index to begin)
        }
    }

    private fun normalize(value: String) = value.lowercase().replace('ё', 'е')

    /**
     * The decoder's best path is available well before its timestamped lattice.
     * Treat only the newest exact suffix as a display hint for the next few rows.
     * Require two distinctive words and reject ambiguous refrain openings. The
     * end of the preceding line can disambiguate the first word of the next one.
     */
    fun preview(partial: String, expected: Int): Int? {
        val tail = normalize(partial.takeLast(320)).substringAfterLast("[unk]")
        val words = tokens.findAll(tail).map { it.value }.toList().takeLast(7)
        if (words.size < 2) return null
        for (i in words.indices.reversed()) {
            val candidates = starts[words[i]] ?: continue
            var found = -1
            for ((line, start) in candidates) {
                if (start + words.size - i > text.size ||
                    (i + 1 until words.size).any { text[start + it - i] != words[it] }) continue
                var from = i
                while (from > 0 && i - from < minOf(2, start) &&
                    text[start + from - i - 1] == words[from - 1]) from--
                if (i == words.lastIndex && (i - from < 2 || words[i].length < 3)) continue
                val evidence = words.subList(from, words.size)
                if (evidence.sumOf { it.length } < 10 ||
                    evidence.filter { it.length >= 3 }.distinct().size < 2) continue
                if (found >= 0) return null
                found = line
            }
            if (found >= 0) return found.takeIf { it > expected && it - expected <= 3 }
        }
        return null
    }

    fun find(words: List<Pair<String, Long>>, expected: Int): Pair<Int, Long>? {
        if (words.size < 3) return null
        val heard = ArrayList<String>()
        val times = ArrayList<Long>()
        for (i in maxOf(0, words.size - 24) until words.size) {
            val (word, at) = words[i]
            if (at < 0L) continue
            val last = times.lastOrNull()
            if (last != null && (at < last || at - last > 3_000L)) {
                heard.clear()
                times.clear()
            }
            for (token in tokens.findAll(normalize(word))) {
                heard.add(token.value)
                times.add(at)
            }
        }
        // Prefer the latest defensible onset, even if an earlier line has more words.
        for (i in (heard.size - 3) downTo 0) {
            // One swallowed opening syllable after a breath or a change of voice.
            // Accept only three exact, consecutive words in a single unique row.
              val candidates = starts[heard[i]].orEmpty()
            var best = -1
            var bestScore = 0
            var distance = Int.MAX_VALUE
            var other = Int.MAX_VALUE
            for ((line, start) in candidates) {
                val quality = score(heard, i, start)
                if (quality == 0 || quality < bestScore) continue
                val delta = if (expected >= 0) abs(expected - line) else 0
                if (quality > bestScore) {
                    bestScore = quality
                    best = line
                    distance = delta
                    other = Int.MAX_VALUE
                } else if (delta < distance) {
                    other = distance
                    best = line
                    distance = delta
                } else other = minOf(other, delta)
            }
              if (best < 0) {
                  // A second word can also begin an unrelated verse. Compare
                  // the complete triple before rejecting or extrapolating it.
                  val (line, _) = second[heard[i]]?.singleOrNull { (_, start) ->
                      (0..2).all { text[start + it] == heard[i + it] } && score(heard, i, start) >= 12
                  } ?: continue
                  if (expected >= 0 && abs(line - expected) > 6) continue
                  val first = times[i + 1] - times[i]
                  val last = times[i + 2] - times[i + 1]
                  if (first !in 80L..550L || last !in 80L..550L) continue
                  val step = (first + last) / 2
                  if (times[i] <= step) continue
                  return line to times[i] - step
              }
            // A repeated chorus needs context or a distinct, nearby timing estimate.
            if (other != Int.MAX_VALUE && (expected < 0 || distance > 4 || other <= distance)) continue
            return best to times[i]
        }
        return null
    }

    private fun score(heard: List<String>, at: Int, start: Int): Int {
        var i = at
        var j = start
        var exact = 0
        var letters = 0
        var content: String? = null
        var varied = false
        var fuzzy = false
        var skipped = false
        while (i < heard.size && j < text.size && i - at < 10) {
            val a = heard[i]
            val b = text[j]
            if (a == b) {
                exact++
                letters += a.length
                if (a.length >= 3) {
                    if (content == null) content = a else if (a != content) varied = true
                }
            } else if (fuzzy || skipped) break
            else if (oneEdit(a,b)) {
                fuzzy = true
                letters += minOf(a.length, b.length)
            } else if (text.getOrNull(j + 1) == a) {
                skipped = true
                j++
                continue
            } else if (heard.getOrNull(i + 1) == b) {
                skipped = true
                i++
                continue
            } else break
            i++
            j++
        }
        if (!varied || letters < 10 || exact < 2 || (exact < 3 && !fuzzy)) return 0
        var points = exact * 4 + if (fuzzy) 2 else if (skipped) -1 else 0
        // Previous words can distinguish identical refrain openings.
        for (k in 1..minOf(3, at, start)) {
            if (heard[at-k] != text[start-k]) break
            points++
        }
        return points
    }

    private fun oneEdit(a: String, b: String): Boolean {
        if (minOf(a.length, b.length) < 5 || abs(a.length - b.length) > 1) return false
        var i = 0
        var j = 0
        var changed = false
        while (i < a.length && j < b.length) {
            if (a[i] == b[j]) { i++; j++; continue }
            if (changed) return false
            changed = true
            if (a.length >= b.length) i++
            if (b.length >= a.length) j++
        }
        return !changed || (i == a.length && j == b.length)
    }
}
