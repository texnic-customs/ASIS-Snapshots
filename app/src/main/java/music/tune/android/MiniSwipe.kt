package music.tune.android

import kotlin.math.abs

/** Positions are in the pager's coordinates. Each neighboring card peeks out beyond the gutter. */
internal object MiniSwipe {
    fun stride(width: Int, inset: Int, gutter: Int) = (width - 2 * inset + gutter).coerceAtLeast(1).toFloat()

    fun fraction(positionMs: Long, durationMs: Long): Float = if (durationMs <= 0L) 0f
        else (positionMs.toDouble() / durationMs).coerceIn(0.0, 1.0).toFloat()

    fun offset(dx: Float, step: Float, neighbor: Boolean): Float =
        (dx * if (neighbor) 1f else .18f).coerceIn(-step, step)

    /** Positive selects the next queue item. Short reverse releases should snap home. */
    fun direction(dx: Float, speed: Float, step: Float, slop: Float, density: Float): Int {
        if (abs(dx) <= slop || step <= 1f) return 0
        val moved = abs(dx) >= minOf(step * .27f, 78f * density)
        val flick = abs(speed) >= 540f * density && dx * speed > 0f && abs(dx) >= slop * 1.4f
        if (!moved && !flick) return 0
        return if (dx < 0) 1 else -1
    }

    fun rotation(before: String?, current: String?, after: String?, newId: String?, requested: Int,
                 oldIndex: Int, newIndex: Int): Int {
        if (current == null || newId == null || current == newId && oldIndex == newIndex) return 0
        if (after == newId && before == newId) {
            if (requested != 0) return requested
            return if (newIndex < oldIndex) -1 else 1
        }
        return when (newId) {
            after -> 1
            before -> -1
            else -> 0
        }
    }
}
