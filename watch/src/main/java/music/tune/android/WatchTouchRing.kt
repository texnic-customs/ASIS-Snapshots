package music.tune.android

import kotlin.math.*

/** Coordinates in radii, with screen y increasing downwards. Positive angles are clockwise. */
internal enum class RingSensitivity(val title:String, val scale:Double, val inner:Double) {
    SOFT("Низкая", 1.3, .70),
    NORMAL("Обычная", 1.0, .62),
    HIGH("Высокая", .75, .57);
    companion object {
        const val KEY = "watch.bezel.sensitivity"
        fun read(name:String?) = entries.firstOrNull { it.name == name } ?: NORMAL
    }
}

/** Raw pixels relative to the dial, not the inset content or its dp size. */
internal class RingSpace(width:Int, height:Int, left:Int=0, top:Int=0) {
    private val cx = left + width / 2.0
    private val cy = top + height / 2.0
    private val radius = min(width, height) / 2.0
    fun x(px:Float) = (px - cx) / radius
    fun y(py:Float) = (py - cy) / radius
}

internal class WatchTouchRing {
    companion object { const val KEY = "watch.bezel.touch" }
    var sensitivity = RingSensitivity.NORMAL
    var role: BezelRole? = null
        private set
    var contentGesture = false
        private set
    var captured = false
        private set
    private var angle = 0.0
    private var remainder = 0.0
    private var startRadius = 0.0
    private var lastTime = 0L
    private var native = false
    private var steadySamples = 0
    private var handoff: BezelRole? = null
    private var handoffTime = 0L
    private var suppressUntil = 0L

    fun reset() {
        role = null
        contentGesture = false
        captured = false
        native = false
        remainder = 0.0
        steadySamples = 0
        handoff = null
        suppressUntil = 0L
    }

    fun cancelSelection() {
        role = null
        captured = contentGesture
        remainder = 0.0
    }

    fun begin(x: Double, y: Double, time: Long) {
        reset()
        startRadius = hypot(x,y)
        // Protect taps, the ambiguous equator and the actual Back edge.
        if (!startRadius.isFinite() || startRadius !in sensitivity.inner..1.06 ||
            abs(y) < startRadius * (if (x < 0) .21 else .025)) return
        contentGesture = true
        role = if (y < 0) BezelRole.VOLUME else BezelRole.SEEK
        angle = atan2(y,x)
        lastTime = time
    }

    // Galaxy Watch may stop emitting AXIS_SCROLL part way around the dial.
    // Keep ownership while ticks arrive, then re-anchor the touch stream once.
    fun claimRotary(time:Long=lastTime): Boolean {
        if (role == null || (captured && !native) || time<lastTime) return false
        lastTime=time
        captured = true
        native = true
        return true
    }

    // At the outer rim the OS can take the finger stream (CANCEL) and
    // immediately emit scroll events instead. Only hand off a known start.
    // A real UP, new DOWN, page change or multi-touch must end ownership.
    fun finish(time: Long, cancelled: Boolean) {
        val selected = if (cancelled && time >= lastTime) role else null
        val quiet = when {
            captured && selected == null -> 160L
            captured && !native -> 75L
            else -> 0L
        }
        reset()
        handoff = selected
        handoffTime = time
        suppressUntil = time + quiet
    }

    fun rotaryRole(time: Long): BezelRole? {
        if (claimRotary(time)) return role
        val pending = handoff ?: return null
        if (time < handoffTime) return null
        if (time - handoffTime > 220L) {
            handoff = null
            return null
        }
        handoffTime = time
        return pending.takeIf { time >= suppressUntil }
    }

    fun blocksFallback(time: Long) = contentGesture || handoff != null || time < suppressUntil

    fun move(x: Double, y: Double, time: Long): Int {
        val mode = role ?: return 0
        if (native && time-lastTime<=220L) return 0
        val radius = hypot(x,y)
        val next = atan2(y,x)
        if (native) {
            native=false
            lastTime=time
            angle=next
            remainder=0.0
            if (!radius.isFinite() || radius !in .44..1.10) role=null
            return 0
        }
        val delta = Math.toDegrees(atan2(sin(next-angle),cos(next-angle)))
        if (!radius.isFinite() || radius !in .44..1.10 || abs(delta) > 95.0 || time < lastTime ||
            (!captured && radius < sensitivity.inner && abs(radius-startRadius) > .14 &&
                abs(remainder+delta) < abs(radius-startRadius)*68.0)) {
            role = null
            return 0
        }
        angle = next
        val pause = time-lastTime
        lastTime = time
        if (pause > 650L && (captured || abs(delta) > 30.0)) {
            // A pause or a late sample cannot turn into a sudden volume jump.
            remainder = 0.0
            steadySamples = 0
            return 0
        }
        if (!captured && abs(delta) >= .5) {
            steadySamples = if (delta * remainder < 0 || pause > 150L) 1 else steadySamples + 1
        }
        if (abs(delta) > 2.0 && delta * remainder < 0 && captured) remainder = 0.0
        remainder += delta
        val step = (if (mode == BezelRole.VOLUME) 20.0 else 15.0) * sensitivity.scale
        // Make a short intentional arc responsive. Following steps keep their
        // regular spacing and small reversals cannot trigger a second action.
        val trigger = if (captured) step else step * .60
        // A short deliberate arc has several aligned samples. Keep the normal
        // threshold for a single jump, a tap or jitter, and keep the original
        // detent spacing after the first step.
        val first = if (!captured && steadySamples >= 3) step * .45 else trigger
        if (abs(remainder) + 1e-8 < first) return 0
        val direction = if (remainder > 0) 1 else -1
        val extra = ((abs(remainder) + 1e-8 - trigger) / step).toInt()
        captured = true
        remainder -= direction * (trigger + extra * step)
        return direction * (1 + extra).coerceAtMost(4)
    }
}
