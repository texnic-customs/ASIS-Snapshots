package music.tune.android

import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

/** Clock and geometry shared by the watch player and the phone remote. */
internal class WatchRing {
    companion object {
        const val START = 128f
        const val SWEEP = 284f
        const val RADIUS = 95f
        const val TAIL = 23f
        // Wave samples use cycles, not radians. The phase wraps every 24 s.
        private val sine = FloatArray(1024) { sin(2 * PI * it / 1024).toFloat() }
        fun wave(cycles: Float) = sine[(cycles * 1024).roundToInt() and 1023]
    }

    private var position = 0L
    private var length = 0L
    private var sampledAt = 0L
    private var previousFrame = -1L
    private var phaseMs = 0L
    private var playing = false
    val seconds get() = phaseMs / 1000f

    fun update(pos: Long, length: Long, playing: Boolean, now: Long) {
        this.length = length.coerceAtLeast(0)
        position = pos.coerceIn(0, this.length)
        this.playing = playing && position < this.length
        sampledAt = now
        if (!this.playing) hold()
    }

    fun hold() { previousFrame = -1L }

    /** Stop when the once-a-second media updates dry up. Never poll a player from a frame. */
    fun advance(now: Long, visible: Boolean): Boolean {
        if (!playing || !visible || now - sampledAt > 1_500L) {
            hold()
            return false
        }
        if (previousFrame >= 0L) phaseMs = (phaseMs + (now - previousFrame).coerceIn(0L, 80L)) % 24_000L
        previousFrame = now
        return true
    }

    fun sweep(now: Long): Float {
        if (length == 0L) return 0f
        val elapsed = if (playing) (now - sampledAt).coerceIn(0L, 1000L) else 0L
        return SWEEP * ((position + minOf(length - position, elapsed)).toFloat() / length)
    }

    // Both strands land exactly on the marker and start. Keep room for the stroke at the edge.
    fun ribbon(x: Float, played: Float, back: Boolean): Float {
        val phase = if (back) x / 32f - seconds * .5f + .5f else x / 30f - seconds * .75f
        val swell = .82f + .18f * wave(x / 88f - seconds * .25f)
        return RADIUS + 3.65f * scaleEnvelope(x, played, 9f) * wave(phase) * swell
    }

    fun comet(x: Float, played: Float): Float {
        val start = (played - TAIL).coerceAtLeast(0f)
        return RADIUS + 3.1f * scaleEnvelope(x - start, played - start, 7f) * wave((x - played) / 12f - seconds)
    }
}
