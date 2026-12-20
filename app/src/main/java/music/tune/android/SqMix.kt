package music.tune.android

import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

// Gains are relative amplitudes, normalized for equal power. LC and RC
// follow the reference recording's measured 7.85 dB channel difference.
private val sideRatio = 10.0.pow(-7.85 / 20).toFloat()
// The same LC/RC ratio as the reference sweep, without summing stereo to mono.
private fun balanceGain(percent: Int): Float = when {
    percent <= 0 -> 1f
    percent < 50 -> 1f + (sideRatio - 1f) * (percent / 50f)
    else -> sideRatio * ((100 - percent) / 50f)
}
private val dominant = 1f / sqrt(1f + sideRatio * sideRatio)
private val middle = 1f / sqrt(2f)
internal const val SQ_MIN_LEVEL = -120 // Tenths of a decibel. Never boost the source.
private val amplitudes = FloatArray(1 - SQ_MIN_LEVEL) { 10.0.pow(-it / 200.0).toFloat() }

internal fun sqLevelText(level: Int): String {
    val n = kotlin.math.abs(level)
    return (if (level < 0) "−" else "") + (n / 10) + "," + (n % 10) + " дБ"
}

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
    val invertRight: Boolean = false,
    private val fine: Int? = null,
    val leftLevel: Int = 0,
    val rightLevel: Int = 0,
    val eq: SqEqualizer? = null,
    val lcShift: Int = 0,
    val rcShift: Int = 0,
    val balance: Int = 0
) {
    // 0, 500, 1000, 1500, 2000 coincide exactly with the five measured points.
    val position = point?.let { it.ordinal * 500 } ?: fine
    val speaker get() = 1000 - delay
    fun stageAt(position: Int) = at(null).copy(delay = 1000 - position.coerceIn(0,2000), invertRight = false)
    val hasLevels get() = leftLevel != 0 || rightLevel != 0
    val calibration get() = position != null || delay != 0 || invertRight
    val hasImages get() = lcShift != 0 || rcShift != 0
    val active get() = calibration || hasImages || hasLevels || balance != 0 || eq?.active == true
    val gainL: Float
    val gainR: Float
    val directL: Float
    val directR: Float
    val sumL: Float
    val sumR: Float
    init {
        val limit = SqImageScale.CENTER
        require(lcShift in -limit..limit && rcShift in -limit..limit)
        require(leftLevel in SQ_MIN_LEVEL..0 && rightLevel in SQ_MIN_LEVEL..0)
        require(balance in -100..100)
        val pos = position ?: 1000
        val a = SqPoint.entries[pos / 500]
        val b = SqPoint.entries[(pos / 500 + 1).coerceAtMost(4)]
        val t = (pos % 500) / 500f
        val l = a.left + (b.left - a.left) * t
        val r = a.right + (b.right - a.right) * t
        val norm = if (t == 0f) 1f else sqrt(l*l + r*r)
        gainL = l / norm
        gainR = r / norm
        // Apply each output trim after the pan law. A trim alone never folds stereo.
        val left = amplitudes[-leftLevel] * balanceGain(balance)
        val right = amplitudes[-rightLevel] * balanceGain(-balance) * if (invertRight) -1f else 1f
        directL = if (position == null) left else 0f
        directR = if (position == null) right else 0f
        sumL = if (position == null) 0f else gainL * .5f * left
        sumR = if (position == null) 0f else gainR * .5f * right
    }
    fun at(pos: Int?): SqMix {
        val n = pos?.coerceIn(0,2000)
        return if (n == null) copy(point=null,fine=null)
            else if(n % 500 == 0) copy(point=SqPoint.entries[n/500],fine=null)
            else copy(point=null,fine=n)
    }
    fun describe(): String {
        point?.let { return it.title }
        val diff = (position ?: return "Стерео") - 1000
        return String.format(java.util.Locale.forLanguageTag("ru"), "%s · %.1f%%",
            if (diff < 0) "Влево" else "Вправо", kotlin.math.abs(diff)/10f)
    }
    fun levelsText() = "L " + sqLevelText(leftLevel) + " · R " + sqLevelText(rightLevel)

    fun encode(): String {
        if (hasLevels) return "v4:" + listOf(position ?: "-", delay, if (invertRight) 1 else 0,
            leftLevel, rightLevel).joinToString(",")
        if (point == null && fine != null) return "v3:$fine,$delay," + if(invertRight) "1" else "0"
        val body = listOf(point?.name ?: "-", delay, if (invertRight) 1 else 0).joinToString(",")
        return "v2:$body"
    }
    companion object {
        fun decode(text: String?): SqMix? {
            val raw = text ?: return null
            val v4 = raw.startsWith("v4:")
            val v3 = raw.startsWith("v3:")
            val precise = raw.startsWith("v2:") || v3 || v4
            val body = if (precise) raw.substring(3) else raw
            val parts = body.split(',')
            if (parts.size != (if (v4) 5 else 3) || parts[2] !in listOf("0","1")) return null
            val rawDelay = parts[1].toIntOrNull() ?: return null
            val delay = if (precise) rawDelay.takeIf { it in -1000..1000 } ?: return null
                else (rawDelay.takeIf { it in -100..100 } ?: return null) * 10
            val position = when {
                !v3 && parts[0] == "-" -> null
                v3 || v4 -> parts[0].toIntOrNull()?.takeIf { it in 0..2000 } ?: return null
                else -> (SqPoint.entries.find { it.name == parts[0] } ?: return null).ordinal * 500
            }
            fun level(index: Int) = if (v4) parts[index].toIntOrNull()?.takeIf { it in SQ_MIN_LEVEL..0 } else 0
            return SqMix(delay = delay, invertRight = parts[2] == "1",
                leftLevel = level(3) ?: return null, rightLevel = level(4) ?: return null).at(position)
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
    private val images = SqImages(rate)
    private val length = rate / 100 + 3
    private val l = FloatArray(length)
    private val r = FloatArray(length)
    private var cursor = 0
    private val window = (rate / 25).coerceAtLeast(1)
    private var transition = 0
    // Retarget from the actual current matrix, even during a rapid drag.
    private var dryL = initial.directL
    private var dryR = initial.directR
    private var monoL = initial.sumL
    private var monoR = initial.sumR
    private var delayTransition = 0
    private var leavingCalibration = false
    private var previousDelay = initial.delay
    private var current = initial
    val active get() = transition > 0 || current.active
    val calibrating get() = current.calibration || (transition > 0 && leavingCalibration)

    fun configure(next: SqMix) {
        if (next == current) return
        if (!active) {
            // The renderer bypasses this stage between tests.
            l.fill(0f)
            r.fill(0f)
        }
        if (next.delay != current.delay) {
            previousDelay = current.delay
            delayTransition = window
        }
        leavingCalibration = calibrating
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

    private fun channel(data: FloatArray, offset: Int, old: Int, t: Float): Float {
        val x = read(data, offset)
        if (offset == old || t == 0f) return x
        return x + (read(data, old) - x) * t
    }

    fun process(frame: FloatArray) {
        if (current.position == null) images.process(frame, current.lcShift, current.rcShift)
        else images.process(frame, 0, 0)
        l[cursor] = frame[0]
        r[cursor] = frame[1]
        val m = current
        val t = if (delayTransition > 0) (delayTransition--).toFloat() / window else 0f
        if (transition > 0) {
            val step = 1f / transition
            dryL += (m.directL - dryL) * step
            dryR += (m.directR - dryR) * step
            monoL += (m.sumL - monoL) * step
            monoR += (m.sumR - monoR) * step
            if (--transition == 0) {
                dryL = m.directL
                dryR = m.directR
                monoL = m.sumL
                monoR = m.sumR
            }
        }
        val x = channel(l, -m.delay, -previousDelay, t)
        val y = channel(r, m.delay, previousDelay, t)
        frame[0] = x * dryL + (x + channel(r, -m.delay, -previousDelay, t)) * monoL
        frame[1] = y * dryR + (y + channel(l, m.delay, previousDelay, t)) * monoR
        if (delayTransition == 0) previousDelay = m.delay
        if (++cursor == length) cursor = 0
    }
}

internal enum class SqSignal(val label: String) {
    TONE("Тон"), PINK("Розовый"), WHITE("Белый"), SWEEP("20 Гц → 20 кГц"), IMAGES("Проверка LC и RC");

    val seconds get() = when (this) {
        SWEEP -> 12
        IMAGES -> SqPoint.entries.size * 2
        else -> 6
    }
}

internal class SqGenerator(val type: SqSignal, hz: Int, private val random: Random = Random.Default,
                           imageSource: SqSignal = SqSignal.IMAGES) {
    companion object {
        const val RATE = 48000
        private const val STEP = 2.0 * PI / RATE
        private const val RAMP = RATE / 12
        private const val POSITION = 2 * RATE
        private const val SOUND = POSITION - RATE * 35 / 100
        private const val FADE = RATE * 15 / 100
        // One 480 Hz period. Same quiet, gently harmonized tone for all five positions.
        private val reference = FloatArray(100) {
            val a = it * (2.0 * PI / 100)
            (.44 * sin(a) + .21 * sin(2*a) + .10 * sin(3*a) + .05 * sin(5*a)).toFloat()
        }

        /** Null during the 350 ms silence after each position and outside this test. */
        fun imagePoint(playedFrames: Int): SqPoint? {
            if (playedFrames < 0 || playedFrames % POSITION >= SOUND) return null
            return SqPoint.entries.getOrNull(playedFrames / POSITION)
        }
    }

    val frames = RATE * type.seconds
    private val source = if (type == SqSignal.IMAGES) imageSource else type
    private val sweep = 1000.0.pow(1.0 / ((if (type == SqSignal.IMAGES) SOUND else frames) - 1))
    private var frequency = if (source == SqSignal.SWEEP) 20.0 else hz.coerceIn(20, 20000).toDouble()
    private var phase = 0.0
    private var frame = 0
    private var a = 0f
    private var b = 0f
    private var c = 0f

    // Built on the SQ worker before playback. Replay the very same noise or
    // chirp at each position so changes in texture cannot mimic a shift.
    private val testCycle = if (type == SqSignal.IMAGES && source != SqSignal.IMAGES)
        FloatArray(SOUND) { sample() } else reference

    /** The stereo reference is panned *before* the same live corrections used for music. */
    fun nextStereo(output: FloatArray) {
        if (type == SqSignal.IMAGES) {
            val position = imagePoint(frame)
            val sample = next()
            output[0] = sample * (position?.left ?: 0f)
            output[1] = sample * (position?.right ?: 0f)
        } else {
            val sample = next()
            output[0] = sample
            output[1] = sample
        }
    }

    // Fixed low peak, no loudness compensation. Never changes system volume.
    fun next(): Float {
        if (frame >= frames) return 0f
        if (type == SqSignal.IMAGES) {
            val local = frame++ % POSITION
            if (local >= SOUND) return 0f
            val t = minOf(local,SOUND - 1 - local,FADE).toFloat() / FADE
            val envelope = t*t*(3f - 2f*t)
            return testCycle[local % testCycle.size] * .05f * envelope
        }
        val level = minOf(frame, frames - frame - 1, RAMP).toFloat() / RAMP
        frame++
        return sample() * .05f * level
    }

    private fun sample(): Float = when (source) {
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
            if (source == SqSignal.SWEEP) frequency *= sweep
            value
        }
    }.coerceIn(-1f,1f)
}
