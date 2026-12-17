package music.tune.android

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.round
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sqrt

/** Only consecutive, unshuffled album playback in automatic Smart DJ. Queue
 * insertions, curated mixes and explicit crossfade lengths keep their policy. */
internal fun isDjAlbumPair(a: Track, b: Track, from: PlayContext, to: PlayContext,
                           consecutive: Boolean, setting: Int): Boolean =
    consecutive && setting == DJ_AUTO_SECONDS && a.id != b.id && from.kind == "album" &&
        to.kind == "album" && !from.item.isNullOrBlank() && from.item == to.item &&
        a.album?.id == from.item && b.album?.id == from.item

internal fun allowDjScan(local: Boolean, offline: Boolean, limited: Boolean, metered: Boolean) =
    local || (!offline && !limited && !metered)

private const val STEP = 5 // milliseconds
private const val BINS = 8_000 / STEP
private const val BANDS = 3

/** A polarity fingerprint refines a high-confidence duplicate to a sample
 * offset. Store a single bit per frame in RAM, no audio buffers or files. */
internal class DjPolarity(private val rate: Int) {
    private val capacity = rate * 8
    private val bits = IntArray((capacity + 31) / 32)
    private var n = 0
    fun push(x: Float) {
        val i = n++ % capacity
        val mask = 1 shl (i and 31)
        val slot = i ushr 5
        bits[slot] = if (x > 0) bits[slot] or mask else bits[slot] and mask.inv()
    }

    private fun sign(i: Int): Int {
        val p = i % capacity
        return (bits[p ushr 5] ushr (p and 31)) and 1
    }

    fun match(other: DjPolarity, ms: Int): Int? {
        if (rate != other.rate) return null
        val nominal = (ms * rate / 1000.0).roundToInt()
        val radius = rate * 6 / 1000
        val limit = minOf(n, other.n, capacity, nominal + radius)
        var best = 0
        var bestScore = .90
        // Evenly distributed probes across the entire passage, not a local kick.
        for (samples in nominal-radius..limit) {
            var matches = 0
            var positive = 0
            for (p in 0 until 1536) {
                val j = (samples * p.toLong() / 1536).toInt()
                val bit = sign(n - samples + j)
                positive += bit
                if (bit == other.sign(j)) matches++
            }
            val score = matches / 1536.0
            if (positive in 340..1196 && score > bestScore) { bestScore = score; best = samples }
        }
        return best.takeIf { it > 0 }
    }
}

/** Downsample the existing edge decoder's three filter outputs. */
internal class DjEnvelope(private val rate: Int, private val head: Boolean) {
    private val polarity = if (rate in 8000..48000) DjPolarity(rate) else null
    private val bins = ByteArray(BINS * BANDS)
    private var count = 0
    private var phase = 0
    private var n = 0
    private var bass = 0f
    private var mid = 0f
    private var treble = 0f

    fun push(low: Float, voice: Float, high: Float, signal: Float) {
        if (head && count >= BINS) return
        polarity?.push(signal)
        bass += low * low
        mid += voice * voice
        treble += high * high
        n++
        phase += 1000 / STEP
        if (phase < rate) return
        phase -= rate
        val i = (count++ % BINS) * BANDS
        bins[i] = level(bass)
        bins[i + 1] = level(mid)
        bins[i + 2] = level(treble)
        bass = 0f
        mid = 0f
        treble = 0f
        n = 0
    }

    private fun level(sum: Float) = (70 + 10 * log10(maxOf(1e-7f, sum / n))).toInt().coerceIn(0, 80).toByte()

    fun finish(): DjSignature {
        val start = (count - BINS).coerceAtLeast(0) * BANDS
        return DjSignature(ByteArray(minOf(count, BINS) * BANDS) { bins[(it + start) % bins.size] },polarity,rate)
    }
}

internal class DjSignature(private val bins: ByteArray, private val polarity: DjPolarity? = null,
                           private val rate: Int = 0) {
    val size = bins.size / BANDS
    operator fun get(i: Int, band: Int) = bins[i * BANDS + band].toInt()

    private fun mean(band: Int, start: Int, length: Int): Float {
        var sum = 0
        for (i in start until start + length) sum += get(i, band)
        return sum.toFloat() / length
    }

    fun continuesWith(other: DjSignature, toleranceDb: Float): Boolean {
        // Check the actual join as well as a wider neighbourhood. A silent
        // breakdown elsewhere in a 45-second profile is not evidence here.
        for (length in intArrayOf(55, 260)) {
            if (minOf(size, other.size) < length) return false
            var audible = 0
            for (band in 0 until BANDS) {
                val a = mean(band, size - length, length)
                val b = other.mean(band, 0, length)
                if (maxOf(a, b) < 14) continue
                if (abs(a - b) > toleranceDb) return false
                audible++
            }
            if (audible < 2) return false
        }
        return true
    }

    /** Normalized cross-correlation of non-constant, audible bands. Compare
     * only a suffix to a prefix. A similar kick pattern alone is insufficient. */
    private fun correlation(other: DjSignature, length: Int, begin: Int, end: Int): Double {
        var total = 0.0
        var valid = 0
        val n = end - begin
        for (band in 0 until BANDS) {
            var a = 0L
            var b = 0L
            var aa = 0L
            var bb = 0L
            var ab = 0L
            for (i in begin until end) {
                val x = get(size - length + i, band)
                val y = other[i, band]
                a += x
                b += y
                aa += x * x
                bb += y * y
                ab += x * y
            }
            if (abs(a - b) > n * 5) return 0.0
            val va = aa * n - a * a
            val vb = bb * n - b * b
            if (minOf(a, b) < 14 * n || minOf(va, vb) < 4L * n * n) continue
            val r = (ab * n - a * b) / sqrt(va.toDouble() * vb)
            if (r < .79) return 0.0
            total += r
            valid++
        }
        return if (valid < 2) 0.0 else total / valid
    }

    fun duplicate(other: DjSignature): AlbumOverlap? {
        val min = 1_600 / STEP
        val max = minOf(size, other.size)
        if (max < min) return null
        val scores = DoubleArray(max + 1)
        var best = min
        for (length in min..max) {
            scores[length] = correlation(other, length, 0, length)
            if (scores[length] > scores[best]) best = length
        }
        // Veto ambiguous repeated bars and a hit shared by just one half.
        if (scores[best] < .91 || (min..max).any { abs(it - best) > 16 && scores[it] > scores[best] - .065 } ||
            correlation(other, best, 0, best / 2) < .85 ||
            correlation(other, best, best / 2, best) < .85) return null
        // A brief new vocal on an otherwise identical backing must still
        // be heard. Veto local deviations after compensating master gain.
        for (band in 0 until BANDS) {
            val gain = mean(band, size - best, best) - other.mean(band, 0, best)
            for (start in 0 until best step 20) {
                var error = 0f
                val count = minOf(20, best - start)
                for (i in start until start + count) {
                    error += abs(get(size - best + i, band) - other[i, band] - gain)
                }
                if (error > maxOf(8, count) * 5.5f) return null
            }
        }
        // Hand off in a local dip, well after the silent player's startup.
        val cue = (best / 2..best * 4 / 5).minBy { i ->
            var power = 0
            for (j in i - 4..i + 19) for (band in 0 until BANDS) power += other[j, band]
            power
        }
        val samples = if (other.polarity != null) polarity?.match(other.polarity,best * STEP) else null
        val spanMs = samples?.let { (it * 1000.0 / rate).roundToLong() } ?: best * STEP.toLong()
        return AlbumOverlap(spanMs, cue * STEP.toLong(), samples)
    }
}

internal sealed interface AlbumJoin {
    data object Native : AlbumJoin
    data object Regular : AlbumJoin
}

internal data class AlbumOverlap(val spanMs: Long, val cueMs: Long, val samples: Int? = null) : AlbumJoin

internal fun albumLockRate(errorMs: Long): Float =
    if (abs(errorMs) <= 8L) 1f else 1f + (errorMs / 280f).coerceIn(-.15f, .15f)

/** Require a sustained lock at normal playback rate, never just one lucky poll. */
internal class AlbumClockLock(private val cueMs: Long) {
    private var stableSince = -1L
    fun ready(elapsed: Long, error: Long, playingAtTargetRate: Boolean): Boolean {
        if (!playingAtTargetRate || abs(error) > 8) {
            stableSince = -1L
            return false
        }
        if (stableSince < 0L) stableSince = elapsed
        return elapsed in cueMs..cueMs + 24L && elapsed - stableSince >= 70L
    }
}

internal fun albumJoin(tail: DjEdge?, head: DjEdge?, duration: Long): AlbumJoin {
    // When the next recording isn't available (e.g. data saver), do not
    // manufacture a 40-second overlap over a possibly continuous recording.
    val a = tail?.signature ?: return AlbumJoin.Native
    val b = head?.signature ?: return AlbumJoin.Native
    if (abs(tail.durationMs - duration) > 40L) return AlbumJoin.Native
    if (tail.trimMs > 80 || head.trimMs > 80) return AlbumJoin.Regular
    a.duplicate(b)?.let { return it }
    val out = tail.grid
    val incoming = head.grid
    if (out != null && incoming != null && minOf(out.confidence, incoming.confidence) >= .26) {
        val beat = out.beatMs
        val other = incoming.beatMs
        val ratio = beat / other
        val harmonic = listOf(.5, 1.0, 2.0).minBy { abs(ratio - it) }
        val period = minOf(beat, other)
        val cycles = (duration - out.phaseMs + incoming.phaseMs) / period
        val offsetMs = abs(cycles - round(cycles)) * period
        if (abs(ratio / harmonic - 1) <= .012 && offsetMs <= 35.0 &&
            a.continuesWith(b, 6f)) return AlbumJoin.Native
    } else {
        val similarity = head.profile?.let { tail.profile?.timbreSimilarity(it) }
        if (similarity != null && similarity >= .965f && a.continuesWith(b, 3f)) return AlbumJoin.Native
    }
    return AlbumJoin.Regular
}
