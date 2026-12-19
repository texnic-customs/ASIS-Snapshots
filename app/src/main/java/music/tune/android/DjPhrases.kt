package music.tune.android

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sqrt

internal enum class DjEffect { CLEAN, FILTER, BASS_SWAP, ECHO, TAPE, ROOM, DROP }
internal val TAIL_EFFECTS = setOf(DjEffect.ECHO, DjEffect.TAPE, DjEffect.ROOM, DjEffect.DROP)

/** A 24-bin streaming pitch-class histogram. Runs only during the background
 * edge scan. Downmix and decimate before the Goertzel bank to bound CPU. */
internal class DjPitch(rate: Int) {
    private val stride = (rate / 2100).coerceAtLeast(1)
    private val hz = rate.toDouble() / stride
    private val period = (hz * .32).roundToInt()
    private val coeff = FloatArray(24) {
        (2 * cos(2 * PI * 110 * 2.0.pow(it / 12.0) / hz)).toFloat()
    }
    private val prev = FloatArray(24)
    private val prev2 = FloatArray(24)
    private val score = FloatArray(12)
    private var sum = 0f
    private var n = 0
    private var count = 0
    private var votes = 0

    fun push(x: Float) {
        sum += x
        if (++n < stride) return
        val input = sum / n
        sum = 0f
        n = 0
        for (i in coeff.indices) {
            val value = input + coeff[i] * prev[i] - prev2[i]
            prev2[i] = prev[i]
            prev[i] = value
        }
        if (++count < period) return
        var max = 0f
        var total = 0f
        var winner = 0
        for (i in coeff.indices) {
            val a = prev[i]
            val b = prev2[i]
            val power = (a*a + b*b - coeff[i]*a*b).coerceAtLeast(0f)
            if (power > max) { max = power; winner = i }
            total += power
        }
        if (max > 1f && max > total * .23f) {
            score[winner % 12] += max / total
            votes++
        }
        prev.fill(0f)
        prev2.fill(0f)
        count = 0
    }

    fun finish(): FloatArray? {
        if (votes < 8) return null
        val norm = sqrt(score.sumOf { (it * it).toDouble() }).toFloat()
        if (norm < .01f) return null
        return FloatArray(12) { score[it] / norm }
    }
}

internal class DjPhrases(
    private val origin: Double, private val step: Double,
    private val rms: FloatArray, private val low: FloatArray,
    private val voice: FloatArray, private val pitch: FloatArray?
) {
    private val gate = maxOf(.004f, (rms.maxOrNull() ?: 0f) * .055f)

    private fun index(ms: Long) = ((ms - origin) / step).roundToInt().coerceIn(0, rms.size)
    private fun average(series: FloatArray, from: Long, until: Long): Float {
        val a = index(from)
        val b = index(until)
        if (b <= a) return 0f
        var total = 0f
        for (i in a until b) total += series[i]
        return total / (b - a)
    }

    /** Conservative vocal risk rather than claiming speech recognition. */
    fun voiced(from: Long, until: Long): Float {
        val a = index(from)
        val b = index(until)
        if (b <= a) return 0f
        var hits = 0
        for (i in a until b) {
            if (voice[i] > gate && voice[i] > rms[i] * .46f && voice[i] > low[i] * .68f) hits++
        }
        return hits.toFloat() / (b - a)
    }

    /** Reject a skip even if a short vocal would disappear in an average. */
    fun safe(from: Long, until: Long): Boolean {
        var t = from
        while (t < until) {
            if (voiced(t, minOf(until, t + 200)) > .47f) return false
            t += 150
        }
        return true
    }

    fun harmonicFit(other: DjPhrases): Float? {
        val a = pitch ?: return null
        val b = other.pitch ?: return null
        var dot = 0f
        for (i in a.indices) dot += a[i] * b[i]
        return dot.coerceIn(0f,1f)
    }

    fun attack(ms: Long, beat: Long): Float {
        val before = average(low, ms - beat, ms - 30L)
        val after = average(low, ms - 20L, ms + beat / 3)
        return ((after - before) / (before + 2 * gate)).coerceIn(0f, 1f)
    }

    fun quietAt(ms: Long, beat: Long): Float {
        val prev = average(rms, ms - beat * 2, ms - beat)
        val now = average(rms, ms - beat, ms)
        return ((prev - now) / (prev + gate)).coerceIn(0f, 1f)
    }

    fun levels(other: DjPhrases, w: FadeWindow, outPeak: Float, inPeak: Float): DjLevelMatch {
        var a = 0.0
        var b = 0.0
        var aa = 0.0
        var bb = 0.0
        var ab = 0.0
        val n = 64
        for (i in 0 until n) {
            val x = average(rms,w.start + i*(w.end-w.start)/n,
                w.start + (i+1)*(w.end-w.start)/n).toDouble()
            val y = other.average(other.rms,w.incomingStart + i*(w.incomingEnd-w.incomingStart)/n,
                w.incomingStart + (i+1)*(w.incomingEnd-w.incomingStart)/n).toDouble()
            a += x
            b += y
            aa += x*x
            bb += y*y
            ab += x*y
        }
        val variance = (n*aa - a*a) * (n*bb - b*b)
        val linked = if (variance > 1e-8) (n*ab - a*b) / sqrt(variance) else 0.0
        val skew = ((a - b) / (a + b + .01)).coerceIn(-.45,.45)
        return DjLevelMatch(outPeak,inPeak,linked.toFloat().coerceIn(0f,1f),skew.toFloat())
    }

    fun cutPoints(edgeMs: Long, grid: DjGrid, span: Long, head: Boolean): List<Long> {
        val values = mutableListOf(edgeMs)
        if (grid.confidence < .24 || span < 3400L) return values
        val direction = if (head) 1 else -1
        val beat = grid.beatMs
        val index = kotlin.math.round((edgeMs - grid.phaseMs) / beat)
        for (i in 1..16) {
            val ms = (grid.phaseMs + (index + i * direction) * beat).roundToLong()
            val skip = abs(ms - edgeMs)
            if (skip > span * .48) break
            if (ms < 0 || !safe(minOf(edgeMs,ms), maxOf(edgeMs,ms))) break
            if (i % 4 == 0 || attack(ms,beat.roundToLong()) > .55f ||
                quietAt(ms,beat.roundToLong()) > .40f) values.add(ms)
        }
        return values
    }
}

/** Shift the balance towards the quieter deck, without changing either
 * endpoint. Correlated envelopes need less midpoint gain than unrelated ones. */
internal data class DjLevelMatch(val outPeak: Float, val inPeak: Float, val correlation: Float, val skew: Float) {
    fun balance(t: Float) = t + skew * t * (1f - t)
    fun scale(a: Float, b: Float): Float {
        val limit = crossfadeScale(a*(outPeak*1.12f).coerceIn(.1f,1f), b*(inPeak*1.12f).coerceIn(.1f,1f))
        val power = sqrt(a*a + b*b + 2f*correlation*a*b)
        return minOf(limit, 1f / maxOf(1f, power))
    }
}

/** Compare independent entry/exit candidates. Skipping is opt-in per transition:
 * a pair must substantially improve separation or beat alignment to beat zero cuts. */
internal fun phraseMix(raw: FadeWindow, tail: DjEdge?, head: DjEdge?, automatic: Boolean): FadeWindow {
    val a = tail?.phrases
    val b = head?.phrases
    val left = tail?.grid
    val right = head?.grid
    val span = raw.end - raw.start
    if (a == null || b == null) {
        return timeDjMix(raw, tail, head, automatic)
    }
    if (left == null || right == null || minOf(left.confidence,right.confidence) < .24 || span < 1800) {
        val w = timeDjMix(raw,tail,head,automatic)
        return w.copy(levels=a.levels(b,w,tail.peak,head.peak))
    }
    val dissonant = (a.harmonicFit(b) ?: 1f) < .14f
    var best = timeDjMix(raw,tail,head,automatic)
    var bestCost = Double.MAX_VALUE
    val exits = a.cutPoints(raw.end,left,span,false)
    val entries = b.cutPoints(raw.incomingStart,right,span,true)
    for (end in exits) for (entry in entries) {
        val maxLength = minOf(end - raw.start, raw.incomingEnd - entry, if (dissonant) 4200L else span)
        if (maxLength < 1400L) continue
        val candidate = raw.copy(start=end-maxLength,end=end,incomingStart=entry,incomingEnd=entry+maxLength)
        val w = timeDjMix(candidate,tail,head,automatic)
        val outLength = w.end-w.start
        val inLength = w.incomingEnd-w.incomingStart
        var clash = 0f
        for (i in 1..6) {
            clash += a.voiced(w.start+i*outLength/8,w.start+(i+1)*outLength/8) *
                b.voiced(entry+i*inLength/8,entry+(i+1)*inLength/8)
        }
        val attack = b.attack(entry+inLength*3/4,right.beatMs.roundToLong())
        val breakBefore = a.quietAt(w.start+outLength*3/4,left.beatMs.roundToLong())
        val secondsCut = (raw.end-end+entry-raw.incomingStart)/1000.0
        val risk = a.voiced(end-350,end) + b.voiced(entry,entry+350)
        val cost = clash + risk*.32 + secondsCut*.085 + (if (secondsCut > 0) .17 else 0.0) -
            attack*breakBefore*.46 - if (w.mixPlan != null) .20 else 0.0
        if (cost < bestCost) {
            bestCost = cost
            val drop = attack > .56f && breakBefore > .28f && clash < .28f && risk < .48f &&
                !dissonant && minOf(left.confidence,right.confidence) >= .31 && w.mixPlan != null
            val effect = when {
                drop -> DjEffect.DROP
                clash > .6f || dissonant -> DjEffect.CLEAN
                w.mixPlan != null && clash < .25f && (tail.profile?.bass ?: 0f) > .35f &&
                    (head.profile?.bass ?: 0f) > .35f -> DjEffect.BASS_SWAP
                w.mixPlan?.tailEffect == true -> DjEffect.TAPE
                else -> DjEffect.FILTER
            }
            best = w.copy(effect = effect)
        }
    }
    return best.copy(levels=a.levels(b,best,tail.peak,head.peak))
}

internal fun FadeWindow.withVariation(last: DjEffect): FadeWindow {
    if (!dj || albumOverlap != null || join) return this
    if (mixPlan == null && effect in TAIL_EFFECTS) return copy(effect=DjEffect.CLEAN)
    val style = when {
        effect == DjEffect.DROP && last != DjEffect.DROP -> effect
        effect in TAIL_EFFECTS && last == DjEffect.TAPE -> DjEffect.ROOM
        effect in TAIL_EFFECTS && last == DjEffect.ROOM -> DjEffect.ECHO
        effect in TAIL_EFFECTS && last == DjEffect.ECHO -> DjEffect.FILTER
        effect in TAIL_EFFECTS && last == DjEffect.DROP -> DjEffect.ROOM
        effect == DjEffect.FILTER && last == DjEffect.FILTER -> DjEffect.CLEAN
        else -> effect
    }
    return copy(effect = style)
}

internal fun djFaderPhase(progress: Float, locked: Boolean, effect: DjEffect): Float {
    if (!locked) return progress
    val p = if (effect == DjEffect.DROP) ((progress - .38f) / .40f).coerceIn(0f,1f) else progress
    return p * p * (3f - 2f * p)
}
