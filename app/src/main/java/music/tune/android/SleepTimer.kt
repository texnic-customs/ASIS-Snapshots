package music.tune.android

import kotlin.math.roundToInt

/** All deadlines use the monotonic elapsed time, never the wall clock. */
internal object SleepTimer {
    const val MAX_MINUTES = 180
    const val START = 120f
    const val SWEEP = 300f
    const val MINUTES = "minutes"
    const val FINISH_ITEM = "finishItem"

    fun parse(value: String): Int? = value.toIntOrNull()?.takeIf { it in 1..MAX_MINUTES }

    fun angle(minutes: Int) = START + SWEEP * minutes.coerceIn(1, MAX_MINUTES) / MAX_MINUTES

    fun minutesAt(angle: Float, previous: Int): Int {
        val turn = ((angle - START) % 360f + 360f) % 360f
        if (turn > SWEEP) return if (previous <= MAX_MINUTES / 2) 1 else MAX_MINUTES
        return (turn * MAX_MINUTES / SWEEP).roundToInt().coerceIn(1, MAX_MINUTES)
    }

    fun start(minutes: Int, finishItem: Boolean, now: Long): SleepState {
        require(minutes in 1..MAX_MINUTES)
        return SleepState(stopAtMs = now + minutes * 60_000L, afterTrack = finishItem, minutes = minutes)
    }

    fun remaining(state: SleepState, now: Long): Long? = state.stopAtMs?.let { (it - now).coerceAtLeast(0L) }

    fun countdown(ms: Long): String {
        val seconds = (ms.coerceAtLeast(0L) + 999L) / 1_000L
        val minutes = (seconds / 60 % 60).toString().padStart(2, '0')
        val end = (seconds % 60).toString().padStart(2, '0')
        return (if (seconds >= 3_600) (seconds / 3_600).toString() + ":" else "") + minutes + ":" + end
    }

    enum class Action { NONE, STOP, FINISH_ITEM }

    fun action(state: SleepState, now: Long, playing: Boolean): Action = when {
        remaining(state, now) != 0L -> Action.NONE
        state.afterTrack && playing -> Action.FINISH_ITEM
        else -> Action.STOP
    }

    // A crossfade can hand off to the next song several seconds before the
    // natural boundary. Protect the current item if the deadline falls in it.
    fun blockFade(state: SleepState, now: Long, position: Long, duration: Long, speed: Float): Boolean {
        if (!state.afterTrack) return false
        val left = remaining(state, now) ?: return true
        if (left == 0L) return true
        return duration > 0 && speed > 0f && left * speed.toDouble() <= duration - position
    }
}
