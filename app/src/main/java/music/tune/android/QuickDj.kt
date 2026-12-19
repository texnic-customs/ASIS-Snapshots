package music.tune.android

import kotlin.math.abs
import kotlin.math.roundToLong

/** Manual changes use only measurements already tied to the playing editions.
 * The automatic DJ can wait for a decoder, a tap must not. */
internal data class QuickDj(
    val entryMs: Long,
    val spanMs: Long,
    val timing: DjPlan?,
    val effect: DjEffect
) {
    fun holdMs(position: Long, speed: Float): Long {
        val plan = timing ?: return 0
        val delta = plan.phaseError(position, entryMs)
        val wait = if (delta < -1.0) delta + plan.sourceBeat else delta
        return (wait / speed.coerceIn(.5f, 2f)).roundToLong().takeIf { it in 1..120 } ?: 0
    }
}

internal fun quickDjCues(current: Track, next: Track, position: Long,
                         outgoing: DjEdge?, incoming: DjEdge?): QuickDj {
    fun DjEdge.usableGrid() = grid?.takeIf { activeRatio >= .55f && it.confidence >= .3 &&
        it.beatMs in 250.0..1_000.0 && it.phaseMs.isFinite() }
    val outgoingGrid = outgoing?.usableGrid()
    val incomingGrid = incoming?.usableGrid()
    val voice = incoming?.phrases
    // Never trust a stale metadata cue for a different edition. Only skip
    // confirmed initial quiet, with a small guard in front of the first attack.
    val limit = minOf(2_500L, (next.duration.coerceAtLeast(0L) / 8))
    val trim = (incoming?.trimMs ?: 0L).coerceIn(0L, limit)
    val entry = if (voice != null && !voice.safe(0L,trim)) 0L else trim
    val incomingVoice = voice?.voiced(entry,entry+600L) ?: incoming?.profile?.vocal ?: 0f
    val outgoingVoice = outgoing?.phrases?.voiced(position,position+600L) ?: outgoing?.profile?.vocal ?: 0f
    val span = quickDjSpan(outgoingGrid?.bpm ?: current.waveBpm, incomingGrid?.bpm ?: next.waveBpm)
    val clashes = incomingVoice > .35f && outgoingVoice > .35f
    val duration = when {
        clashes -> 340L
        incomingVoice > .35f -> minOf(480L, span)
        else -> span
    }
    val timing = if (outgoingGrid != null && incomingGrid != null && !clashes &&
        abs(outgoingGrid.beatMs / incomingGrid.beatMs - 1) <= .025)
        DjPlan(outgoingGrid.beatMs, incomingGrid.beatMs, outgoingGrid.phaseMs,
            incomingGrid.phaseMs, outgoing?.peak ?: 1f, incoming?.peak ?: 1f, false) else null
    val effect = if (timing != null && incomingVoice < .15f && duration >= 800L &&
        (outgoing?.profile?.bass ?: 0f) > .25f && (incoming?.profile?.bass ?: 0f) > .25f)
        DjEffect.FILTER else DjEffect.CLEAN
    return QuickDj(entry,duration,timing,effect)
}
