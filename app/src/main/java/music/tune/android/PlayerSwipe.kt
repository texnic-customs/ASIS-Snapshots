package music.tune.android

import kotlin.math.abs

internal enum class PlayerDrag { VERTICAL, HORIZONTAL, CHILD }

/** The player surface owns horizontal drags. A row or scroll view keeps every other gesture. */
internal object PlayerSwipe {
    fun readingGesture(dx: Float, dy: Float, slop: Int, fingers: Int, hasLines: Boolean): Boolean =
        hasLines && fingers == 1 && abs(dy) > slop && abs(dy) > abs(dx) * 1.25f

    fun childOnly(onSeek: Boolean, inSidePanel: Boolean, inLyrics: Boolean): Boolean =
        onSeek || (inSidePanel && !inLyrics)

    fun axis(dx: Float, dy: Float, slop: Int, held: Boolean, canDismiss: Boolean): PlayerDrag? = when {
        maxOf(abs(dx), abs(dy)) <= slop -> null
        held -> PlayerDrag.CHILD
        abs(dx) > abs(dy) * 1.25f -> PlayerDrag.HORIZONTAL
        canDismiss && dy > abs(dx) * 1.25f -> PlayerDrag.VERTICAL
        else -> PlayerDrag.CHILD
    }

    /** Positive selects the next item. A short flick must end in the direction it started. */
    fun direction(dx: Float, speed: Float, density: Float, completed: Boolean): Int {
        if (!completed) return 0
        val moved = abs(dx) > 70f * density
        val flick = abs(dx) > 20f * density && dx * speed > 0f && abs(dx + speed * .18f) > 220f * density
        if (!moved && !flick) return 0
        return if (dx < 0f) 1 else -1
    }
}
