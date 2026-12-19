package music.tune.android

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.round
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt

internal const val DJ_AUTO_SECONDS = 40
internal const val DJ_SCAN_SECONDS = 45L

// Do not turn timestamp jitter around a half-beat into an abrupt tempo jump.
internal fun slewDjRate(previous: Float, target: Float) = target.coerceIn(previous - .005f, previous + .005f)

// Keep the current track intact if there is not enough runway for a mix.
// Count only bytes decoded/buffered for the actual incoming item.
internal fun readyForMix(remaining: Long, outgoingBuffer: Long, incomingBuffer: Long, speed: Float): Boolean =
    remaining >= (300 * speed).toLong().coerceAtLeast(250) &&
        outgoingBuffer >= minOf((2500 * speed).toLong(), remaining - 80) &&
        incomingBuffer >= (2500 * speed).toLong()

// Both faders use one phase. A late decoder cannot turn down the old track
// before the new playhead moves, even for asymmetric intro/outro markers.
internal fun mixProgress(played: Long, remaining: Long, intro: Long, rate: Float,
                         previous: Float, playing: Boolean, dj: Boolean): Float {
    if (!playing || played <= 0) return previous
    val phase = djProgress(played, remaining.coerceAtLeast(0), rate, previous, true)
    if (dj) return phase
    return maxOf(phase, (played.toFloat() / intro.coerceAtLeast(1)).coerceAtMost(1f))
}

// A seek can land inside the original scan or mix. Give a cold pair a
// bounded chance to produce a grid, reserving time for the muted renderer.
internal fun djScanWaitMs(window: FadeWindow, position: Long, speed: Float): Long {
    val early = (window.start - position - 5_000L) / speed
    val left = (window.end - position) / speed
    val late = ((left - 3_000f) * .16f).coerceIn(0f, 4_000f)
    return maxOf(early, late).toLong().coerceIn(0L, 15_500L)
}

// Never rewind the current track or skip the beginning of the next one.
// Rebuild both envelopes together so DSP and the player use the same timeline.
internal fun FadeWindow.fitDjWindow(position: Long, speed: Float): FadeWindow? {
    if (!dj) return this
    val left = end - position
    val lead = (left * .30f).coerceIn(900f * speed, 3_000f * speed).roundToLong().coerceAtLeast(750L)
    val earliest = position + lead
    if (earliest <= start) return this
    // A duplicated passage has exactly one valid offset. After a late seek
    // let the original timeline run instead of shifting its alignment.
    if (albumOverlap != null) return null
    if (end - earliest < maxOf(500L, (750f * speed).roundToLong())) return null
    val plan = mixPlan
    if (plan != null) {
        val bar = plan.sourceBeat * 4
        val bars = kotlin.math.ceil((earliest - start) / bar)
        val cue = start + (bars * bar).roundToLong()
        val intro = ((end - cue) / plan.speed).roundToLong()
        if (minOf(end - cue, intro) >= 6_000L && incomingStart + intro <= incomingEnd) {
            return copy(start = cue, incomingEnd = incomingStart + intro)
        }
    }
    // A very short tail has no time for tempo correction or a full phrase.
    return limitMix(end - earliest).copy(mixPlan = null)
}

// Some sinks keep reporting PLAYING at a position just short of EOF.
// Only infer completion near the end, after the clock has stopped moving.
internal fun djTailDrained(remaining: Long, stalledMs: Long) =
    remaining <= 150L && stalledMs >= 300L

internal fun djProgress(played: Long, remaining: Long, rate: Float, previous: Float, playing: Boolean): Float {
    if (!playing || played <= 0L) return previous
    val left = remaining / rate.coerceIn(.97f,1.03f)
    return (played / (left + played).coerceAtLeast(1f)).coerceIn(previous, 1f)
}

internal data class DjGrid(val beatMs: Double, val phaseMs: Double, val confidence: Double) {
    val bpm: Float get() = (60_000.0 / beatMs).toFloat()
}

// Find periodic transients across the whole edge. Comparing adjacent frames alone
// resolves 119 and 120 BPM to the same lag at 40 fps. Accumulate both quadratures
// with a rotating unit vector so we get a fractional period and an absolute phase.
internal fun detectDjGrid(rms: FloatArray, bass: FloatArray?, stepMs: Double, originMs: Double): DjGrid? {
    if (rms.size < 400 || stepMs !in 20.0..30.0) return null
    val flux = DoubleArray(rms.size)
    val floor = maxOf(.0005f, (rms.maxOrNull() ?: 0f) * .018f)
    var total = 0.0
    for (i in 1 until rms.size) {
        val kick = if (bass != null) (bass[i] - bass[i-1]).coerceAtLeast(0f) else 0f
        val attack = (rms[i] - rms[i-1]).coerceAtLeast(0f) + 1.2f * kick - floor
        if (attack > 0) {
            flux[i] = attack.toDouble()
            total += flux[i]
        }
    }
    if (total <= 0 || flux.count { it > 0 } < 12) return null
    var bestScore = 0.0
    var bestPeriod = 0.0
    var bestPhase = 0.0
    val half = flux.size / 2
    val first = (0 until half).sumOf { flux[it] }
    val second = total - first
    if (minOf(first, second) < total * .15) return null

    fun probe(bpm: Double) {
        val period = 60_000.0 / bpm
        val angle = 2 * PI * stepMs / period
        val ca = cos(angle)
        val sa = sin(angle)
        var c = 1.0
        var s = 0.0
        var xc = 0.0
        var xs = 0.0
        var frontC = 0.0
        var frontS = 0.0
        for (i in flux.indices) {
            if (i == half) { frontC = xc; frontS = xs }
            xc += flux[i] * c
            xs += flux[i] * s
            val next = c * ca - s * sa
            s = s * ca + c * sa
            c = next
        }
        val x = xc - frontC
        val y = xs - frontS
        val consistent = minOf(sqrt(frontC*frontC + frontS*frontS)/first, sqrt(x*x+y*y)/second)
        val strength = sqrt(xc*xc + xs*xs) / total
        // Discourage harmonics without forcing a tempo on unmetered material.
        val score = (.65 * strength + .35 * consistent) * (1.0 - .0018 * abs(bpm - 118.0))
        if (score > bestScore) {
            bestScore = score
            bestPeriod = period
            bestPhase = originMs + atan2(xs,xc) * period / (2 * PI)
        }
    }
    for (i in 260..760) probe(i * .25)
    if (bestScore < .19) return null
    val coarse = 60_000.0 / bestPeriod
    for (i in -12..12) probe(coarse + i * .02)
    return DjGrid(bestPeriod, bestPhase, bestScore)
}

internal fun closestDjPeriod(source: Double, target: Double) =
    listOf(target, target * .5, target * 2).minBy { abs(it - source) }

internal data class DjPlan(
    val sourceBeat: Double,
    val targetBeat: Double,
    val sourcePhase: Double,
    val targetPhase: Double,
    val peakOut: Float,
    val peakIn: Float,
    val tailEffect: Boolean,
) {
    val speed: Float get() = (sourceBeat / targetBeat).toFloat()

    // Positive means the departing recording needs to advance. Never seek an
    // audible stream. Use a small pitch-preserving correction after buffering.
    fun phaseError(outMs: Long, inMs: Long): Double {
        val delta = (inMs-targetPhase)/targetBeat - (outMs-sourcePhase)/sourceBeat
        return (delta - round(delta)) * sourceBeat
    }

    // Retain equal power when there is measured headroom. For hotter sources
    // reserve a margin for the filters and never boost either deck.
    fun mixScale(out: Float, incoming: Float): Float =
        crossfadeScale(out * (peakOut * 1.12f).coerceIn(.1f, 1f),
                       incoming * (peakIn * 1.12f).coerceIn(.1f, 1f))

    fun rateAt(outMs: Long, inMs: Long, progress: Float): Float {
        if (progress >= .60f) return speed
        val error = phaseError(outMs, inMs)
        if (abs(error) < 18) return speed
        val correction = (error / 3600).coerceIn(-.018,.018)
        return (speed + correction).toFloat().coerceIn(.97f,1.03f)
    }
}

private fun FadeWindow.limitMix(ms: Long): FadeWindow {
    val span = minOf(ms, end - start, incomingEnd - incomingStart)
    return copy(start = end - span, incomingEnd = incomingStart + span)
}

// With slightly different tempos, align one real transient near the centre
// instead of trying to force two incompatible clocks to run at the same speed.
private fun alignCrossover(base: FadeWindow, a: DjGrid, b: DjGrid): FadeWindow {
    val available = minOf(base.end - base.start, base.incomingEnd - base.incomingStart)
    val start = base.end - available
    val first = round((base.incomingStart + available * .5 - b.phaseMs) / b.beatMs)
    var best = base
    var cost = Double.MAX_VALUE
    for (offset in -2..2) {
        val inBeat = b.phaseMs + (first + offset) * b.beatMs - base.incomingStart
        val outBeat = a.phaseMs + kotlin.math.ceil((start + inBeat - a.phaseMs) / a.beatMs) * a.beatMs
        val shift = (outBeat - start - inBeat).roundToLong()
        val span = available - shift
        if (shift !in 0..750L || span < 2_400L || inBeat / span !in 0.39..0.61) continue
        val score = abs(inBeat - span / 2.0) + .22 * shift
        if (score < cost) {
            cost = score
            best = base.copy(start = start + shift, incomingEnd = base.incomingStart + span)
        }
    }
    return best
}

// After silence and vocals shrink an automatic mix, it can be shorter than
// the manual limit. Still align the attack on compatible grids, moving only
// the outgoing cue later. Do not cut into the incoming phrase.
private fun alignShortMix(base: FadeWindow, tail: DjEdge?, head: DjEdge?): FadeWindow {
    val a = tail?.grid ?: return base
    val b = head?.grid ?: return base
    if (minOf(a.confidence,b.confidence) < .26 ||
        minOf(tail.activeRatio,head.activeRatio) < .6f) return base
    val vocal = maxOf(tail.profile?.vocal ?: 0f,head.profile?.vocal ?: 0f) > .70f
    val period = closestDjPeriod(a.beatMs,b.beatMs)
    val drift = abs(a.beatMs / period - 1.0)
    if (drift > .105 || minOf(tail.audibleMs,head.audibleMs) < base.end - base.start) return base
    val tolerance = if (minOf(a.confidence,b.confidence) >= .42 && !vocal) .022 else .012
    if (vocal || drift > tolerance || minOf(a.confidence,b.confidence) < .30) return alignCrossover(base,a,b)
    val plan = DjPlan(a.beatMs,period,a.phaseMs,b.phaseMs,tail.peak,head.peak,false)
    val start = maxOf(base.start,base.end - ((base.incomingEnd-base.incomingStart)*plan.speed).toLong())
    val error = plan.phaseError(start,base.incomingStart)
    val aligned = start + (if (error < -.5) error + a.beatMs else error).roundToLong().coerceAtLeast(0L)
    val span = base.end - aligned
    val incoming = (span / plan.speed.toDouble()).roundToLong()
    if (span < maxOf(2400.0,4*a.beatMs) || incoming > base.incomingEnd - base.incomingStart ||
        aligned - base.start > 850L || minOf(tail.audibleMs,head.audibleMs) < maxOf(span,incoming)) return base
    return base.copy(start=aligned,incomingEnd=base.incomingStart+incoming,mixPlan=plan)
}

internal fun timeDjMix(base: FadeWindow, tail: DjEdge?, head: DjEdge?, automatic: Boolean = false): FadeWindow {
    val limit = base.end - base.start
    if (limit <= 15_000L) return if (automatic) alignShortMix(base,tail,head) else base
    if (tail == null || head == null) return base.limitMix(12_000)
    val a = tail.grid
    val b = head.grid
    val voice = maxOf(tail.profile?.vocal ?: 0f, head.profile?.vocal ?: 0f)
    val crowded = (tail.profile?.vocal ?: 0f) > .5f && (head.profile?.vocal ?: 0f) > .5f
    if (crowded) {
        val short = base.limitMix(7_500)
        return if (automatic) alignShortMix(short,tail,head) else short
    }
    val usable = minOf(limit, tail.audibleMs, head.audibleMs)
    if (a == null || b == null) return base.limitMix(minOf(usable, if (voice < .5f) 18_000L else 10_000L))
    val targetBeat = closestDjPeriod(a.beatMs,b.beatMs)
    val drift = abs(a.beatMs / targetBeat - 1)
    if (drift > .02) {
        val short = base.limitMix(if (drift > .06) 6_000 else 9_000)
        return if (automatic) alignShortMix(short,tail,head) else short
    }
    val confidence = minOf(a.confidence,b.confidence)
    if (confidence < .24 || minOf(tail.activeRatio,head.activeRatio) < .55f)
        return base.limitMix(minOf(usable,9_000L))
    val maxSpan = minOf(usable, when {
        voice >= .75f -> 16_000L
        confidence < .30 || voice >= .52f || abs(tail.rmsDb-head.rmsDb) > 6f -> 24_000L
        else -> DJ_AUTO_SECONDS * 1000L
    })
    val plan = DjPlan(a.beatMs,targetBeat,a.phaseMs,b.phaseMs,tail.peak,head.peak,
        voice < .50f && confidence >= .30)
    // Reserve the same number of beats on both decks, in groups of four bars.
    // Offset the start by at most half a beat to line up the transients.
    for (beats in intArrayOf(64, 48, 32, 16)) {
        val candidate = base.end - (beats * a.beatMs).roundToLong()
        val outStart = candidate + plan.phaseError(candidate,base.incomingStart).roundToLong()
        val outSpan = base.end - outStart
        val inSpan = (outSpan / plan.speed).roundToLong()
        if (maxOf(outSpan,inSpan) > maxSpan || minOf(outSpan,inSpan) < 6000L) continue
        return base.copy(start=outStart, incomingEnd=base.incomingStart + inSpan, mixPlan=plan)
    }
    return base.limitMix(minOf(usable,10_000L))
}
