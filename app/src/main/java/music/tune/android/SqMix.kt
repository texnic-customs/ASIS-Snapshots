package music.tune.android

import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

// Gains are relative amplitudes, normalized for equal power. LC and RC
// follow the reference recording's measured 7.85 dB channel difference.
private val sideRatio = 10.0.pow(-7.85 / 20).toFloat()
private val dominant = 1f / sqrt(1f + sideRatio * sideRatio)
private val middle = 1f / sqrt(2f)

internal enum class SqPoint(val title: String, val left: Float, val right: Float) {
    L("Левое зеркало", 1f, 0f),
    LC("Перед водителем", dominant, dominant * sideRatio),
    C("Центр торпеды", middle, middle),
    RC("Перед пассажиром", dominant * sideRatio, dominant),
    R("Правое зеркало", 0f, 1f)
}

internal data class SqMix(
    val point: SqPoint? = null,
    // Positive delays the right channel, negative delays the left. Unit 0.01 ms.
    val delay: Int = 0,
    val invertRight: Boolean = false
) {
    val active get() = point != null || delay != 0 || invertRight
    fun encode(): String {
        val body = listOf(point?.name ?: "-", delay, if (invertRight) 1 else 0).joinToString(",")
        return "v2:$body"
    }
    companion object {
        fun decode(text: String?): SqMix? {
            val raw = text ?: return null
            val v2 = raw.startsWith("v2:")
            val body = if (v2) raw.substring(3) else raw
            val parts = body.split(',')
            if (parts.size != 3 || parts[2] !in listOf("0","1")) return null
            val point = if (parts[0] == "-") null else SqPoint.entries.find { it.name == parts[0] } ?: return null
            val rawDelay = parts[1].toIntOrNull() ?: return null
            val delay = if (v2) rawDelay.takeIf { it in -1000..1000 } ?: return null
                else (rawDelay.takeIf { it in -100..100 } ?: return null) * 10
            return SqMix(point, delay, parts[2] == "1")
        }
    }
}

// Only one live, transient mix. Every renderer owns its own delay lines.
internal object SqScene {
    @Volatile var saved = SqMix()
    @Volatile var mix = saved
    fun restore(next: SqMix, force: Boolean = false) {
        if (force || mix === saved) mix = next
        saved = next
    }
}

internal class SqMixer(private val rate: Int, initial: SqMix = SqMix()) {
    private val length = rate / 100 + 3
    private val l = FloatArray(length)
    private val r = FloatArray(length)
    private var cursor = 0
    private val window = (rate / 25).coerceAtLeast(1)
    private var transition = 0
    private var previous = initial
    private var current = initial
    val active get() = transition > 0 || current.active

    fun configure(next: SqMix) {
        if (next == current) return
        if (!active) {
            // The renderer bypasses this stage between tests.
            l.fill(0f)
            r.fill(0f)
        }
        previous = current
        current = next
        transition = window
    }

    private fun read(data: FloatArray, offset: Int): Float {
        if (offset <= 0) return data[cursor]
        val frames = offset.coerceAtMost(1000) * rate / 100000f
        val whole = frames.toInt()
        var a = cursor - whole
        if (a < 0) a += length
        val b = if (a == 0) length - 1 else a - 1
        return data[a] + (data[b] - data[a]) * (frames - whole)
    }

    private fun left(mix: SqMix): Float {
        val x = read(l, -mix.delay)
        return if (mix.point == null) x else (x + read(r, -mix.delay)) * (.5f * mix.point.left)
    }

    private fun right(mix: SqMix): Float {
        val y = read(r, mix.delay)
        val value = if (mix.point == null) y else (y + read(l, mix.delay)) * (.5f * mix.point.right)
        return if (mix.invertRight) -value else value
    }

    // Equal-power pan for a mono fold-down. Stereo bypass retains the original channels.
    fun process(frame: FloatArray) {
        l[cursor] = frame[0]
        r[cursor] = frame[1]
        val x = left(current)
        val y = right(current)
        if (transition > 0) {
            val t = (transition--).toFloat() / window
            frame[0] = x + (left(previous) - x) * t
            frame[1] = y + (right(previous) - y) * t
        } else {
            frame[0] = x
            frame[1] = y
        }
        if (++cursor == length) cursor = 0
    }
}

internal enum class SqSignal(val label: String) {
    TONE("Тон"), PINK("Розовый"), WHITE("Белый"), SWEEP("20 Гц → 20 кГц")
}

internal class SqGenerator(val type: SqSignal, hz: Int, private val random: Random = Random.Default) {
    companion object {
        const val RATE = 48000
        private const val STEP = 2.0 * PI / RATE
        private const val RAMP = RATE / 12
    }

    val frames = RATE * if (type == SqSignal.SWEEP) 12 else 6
    private val sweep = 1000.0.pow(1.0 / (frames - 1))
    private var frequency = if (type == SqSignal.SWEEP) 20.0 else hz.coerceIn(20, 20000).toDouble()
    private var phase = 0.0
    private var frame = 0
    private var a = 0f
    private var b = 0f
    private var c = 0f

    // Fixed low peak, no loudness compensation. Never changes system volume.
    fun next(): Float {
        if (frame >= frames) return 0f
        val level = minOf(frame, frames - frame - 1, RAMP).toFloat() / RAMP
        frame++
        val sample = when (type) {
            SqSignal.WHITE -> random.nextFloat() * 2f - 1f
            SqSignal.PINK -> {
                val white = random.nextFloat() * 2f - 1f
                a = .99765f * a + .099046f * white
                b = .963f * b + .2965164f * white
                c = .57f * c + 1.0526913f * white
                (a + b + c + .1848f * white) * .14f
            }
            else -> {
                val value = sin(phase).toFloat()
                phase += STEP * frequency
                if (type == SqSignal.SWEEP) frequency *= sweep
                value
            }
        }
        return sample.coerceIn(-1f,1f) * .05f * level
    }
}
