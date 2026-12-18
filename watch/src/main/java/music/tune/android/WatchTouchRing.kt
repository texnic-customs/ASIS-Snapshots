package music.tune.android

import kotlin.math.*

/** Coordinates in radii, with screen y increasing downwards. Positive angles are clockwise. */
internal class WatchTouchRing {
    companion object { const val KEY = "watch.bezel.touch" }

    var role: BezelRole? = null
        private set
    // Route a complete touch sequence to a single receiver, even when a
    // radial move cancels the ring before the first tick.
    var contentGesture = false
        private set
    var captured = false
        private set
    private var angle = 0.0
    private var remainder = 0.0
    private var startRadius = 0.0
    private var lastTime = 0L

    fun reset() {
        role = null
        contentGesture = false
        captured = false
        remainder = 0.0
    }

    fun cancelSelection() {
        role = null
        captured = contentGesture
        remainder = 0.0
    }

    fun begin(x: Double, y: Double, time: Long) {
        reset()
        startRadius = hypot(x,y)
        // Keep the left edge for Back and the centre for controls and horizontal swipes.
        if (!startRadius.isFinite() || abs(y) < .055 || startRadius !in .69..1.04 || x < -.90 || (x < -.80 && abs(y)<.21)) return
        contentGesture = true
        role = if (y < 0) BezelRole.VOLUME else BezelRole.SEEK
        angle = atan2(y,x)
        lastTime = time
    }

    fun move(x: Double, y: Double, time: Long): Int {
        val mode = role ?: return 0
        val radius = hypot(x,y)
        val next = atan2(y,x)
        val delta = Math.toDegrees(atan2(sin(next-angle),cos(next-angle)))
        if (!radius.isFinite() || radius !in .55..1.06 || (!captured && abs(radius-startRadius) > .18)
            || abs(delta) > 65.0 || time-lastTime !in 0L..650L) {
            // If already claimed, continue swallowing events until UP to prevent a click.
            role = null
            return 0
        }
        angle = next
        lastTime = time
        if (abs(delta) > 2.0 && delta * remainder < 0 && captured) remainder = 0.0
        remainder += delta
        val step = if (mode == BezelRole.VOLUME) 20.0 else 15.0
        val ticks = (remainder / step).toInt()
        if (ticks == 0) return 0
        captured = true
        remainder -= step * ticks
        return ticks.coerceIn(-4,4)
    }
}

