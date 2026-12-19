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

/** Screen pixels relative to the actual player bounds, independent of density and font size. */
internal class RingSpace(width:Int, height:Int) {
    private val cx = width / 2.0
    private val cy = height / 2.0
    private val radius = min(cx, cy)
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

    fun reset() {
        role = null
        contentGesture = false
        captured = false
        native = false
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
        // Protect taps, the ambiguous equator and the actual Back edge.
        if (!startRadius.isFinite() || abs(y) < .025 ||
            startRadius !in sensitivity.inner..1.06 || (x < -.80 && abs(y)<.21)) return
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
            (!captured && abs(radius-startRadius) > .14 && abs(remainder+delta) < abs(radius-startRadius)*68.0)) {
            role = null
            return 0
        }
        angle = next
        val pause = time-lastTime
        lastTime = time
        if (pause > 650L) {
            // A pause or a late sample cannot turn into a sudden volume jump.
            remainder = 0.0
            return 0
        }
        if (abs(delta) > 2.0 && delta * remainder < 0 && captured) remainder = 0.0
        remainder += delta
        val step = (if (mode == BezelRole.VOLUME) 20.0 else 15.0) * sensitivity.scale
        // Make a short intentional arc responsive. Following steps keep their
        // regular spacing and small reversals cannot trigger a second action.
        val trigger = if (captured) step else step * .60
        if (abs(remainder) + 1e-8 < trigger) return 0
        val direction = if (remainder > 0) 1 else -1
        val extra = ((abs(remainder) + 1e-8 - trigger) / step).toInt()
        captured = true
        remainder -= direction * (trigger + extra * step)
        return direction * (1 + extra).coerceAtMost(4)
    }
}
