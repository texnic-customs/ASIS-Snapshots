package music.tune.android

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.roundToInt

/** One bus per playback service. The auxiliary and main decoders have independent media clocks. */
internal class DjBus {
    @Volatile var window: FadeWindow? = null
    @Volatile var incomingArmed = false
}

/** Half-beat echo and a fractional-delay slowdown on the outgoing deck only.
 * By the final beat this deck is already very quiet. The delay grows smoothly
 * to avoid discrete pitch changes, and nothing carries over into the new track. */
internal class DjTail(rate: Int, private val channels: Int, beatMs: Double, spanMs: Long) {
    private val echoFrames = (rate * beatMs / 2000).roundToInt().coerceIn(2,rate / 2)
    private val ring = FloatArray((echoFrames+2) * channels)
    private val rampFrames = minOf(4 * echoFrames * 2, (rate * spanMs / 6000L).toInt()).coerceAtLeast(1)
    private val spanFrames = rate * spanMs / 1000f
    private var frame = 0
    private var remaining = 0f
    private var echo = 0f
    private var delay = 0
    private var frac = 0f

    fun tune(phase: Float) {
        remaining = (1f - phase) * spanFrames
        val x = ((phase - .64f) / .30f).coerceIn(0f,1f)
        echo = .12f * x * x * (3f - 2f * x)
    }

    fun sample(channel: Int, input: Float): Float {
        if (channel == 0) {
            val x = (1f - remaining / rampFrames).coerceIn(0f,1f)
            // Integral of a 0..4% linear decrease in speed.
            val back = .02f * x * x * rampFrames
            delay = back.toInt()
            frac = back - delay
            remaining -= 1f
        }
        val index = frame * channels + channel
        ring[index] = input
        val hi = (index - delay * channels).let { if (it < 0) it + ring.size else it }
        val lo = if (hi < channels) hi + ring.size - channels else hi - channels
        val dry = ring[hi] + (ring[lo] - ring[hi]) * frac
        val past = (index - echoFrames * channels).let { if (it < 0) it + ring.size else it }
        val value = dry + (ring[past] - dry) * echo
        if (channel == channels - 1 && ++frame == echoFrames + 2) frame = 0
        return value
    }
}

/** State is kept separately for each channel. Only the fading portion is wet. */
internal class DjSweep(private val rate: Int, channels: Int, private val incoming: Boolean) {
    private val low = FloatArray(channels)
    private var amount = 0f
    private var alpha = 1f
    private var active = false

    fun reset() {
        low.fill(0f)
        active = false
        amount = 0f
    }

    // Incoming highs open up while the outgoing bass is removed. Limit coefficient
    // calculation to once per 32 frames with a smoothstep wet envelope.
    fun tune(phase: Float) {
        val x = phase.coerceIn(0f,1f)
        val wet = if (incoming) 1f - x else x
        amount = wet * wet * (3f - 2f * wet)
        val hz = if (incoming) 420.0 * exp(3.55 * x) else 32.0 * exp(3.8 * x)
        alpha = (1 - exp(-2 * PI * minOf(rate * .44, hz) / rate)).toFloat()
        active = amount > .0001f
    }

    fun sample(channel: Int, x: Float): Float {
        val filtered = low[channel] + alpha * (x - low[channel])
        low[channel] = filtered
        if (!active) return x
        val wet = if (incoming) filtered else x - filtered
        return x + (wet - x) * amount
    }
}

@OptIn(UnstableApi::class)
internal class DjTransitionProcessor(
    private val bus: DjBus,
    private val incoming: Boolean,
    private val clockUs: () -> Long,
) : BaseAudioProcessor() {
    private var filter: DjSweep? = null
    private var tail: DjTail? = null
    private var last: FadeWindow? = null
    private var positionUs = -1L
    private var hint = -1L

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat =
        if (inputAudioFormat.encoding == C.ENCODING_PCM_16BIT &&
            inputAudioFormat.sampleRate > 0 && inputAudioFormat.channelCount in 1..8) inputAudioFormat
        else AudioFormat.NOT_SET

    override fun onFlush() {
        positionUs = -1L
        hint = -1L
        last = null
        filter = null
        tail = null
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        if (!inputBuffer.hasRemaining()) return
        val output = replaceOutputBuffer(inputBuffer.remaining())
        val window = bus.window
        // On a short song the current position may still overlap the next
        // intro's time range while the outgoing copy is being prepared.
        if (window == null || incoming && !bus.incomingArmed) {
            last = null
            tail = null
            output.put(inputBuffer).flip()
            return
        }
        val rate = inputAudioFormat.sampleRate
        val channels = inputAudioFormat.channelCount
        if (last !== window) {
            filter = DjSweep(rate, channels, incoming)
            tail = window.mixPlan?.takeIf { !incoming && it.tailEffect }?.let {
                DjTail(rate,channels,it.sourceBeat,window.end-window.start)
            }
            last = window
            positionUs = -1
            hint = -1
        }
        val now = clockUs()
        if (now >= 0 && now != hint) {
            positionUs = now
            hint = now
        }
        val frames = inputBuffer.remaining() / (2 * channels)
        val start = 1000L * if (incoming) window.incomingStart else window.start
        val end = 1000L * if (incoming) window.incomingEnd else window.end
        val first = positionUs
        if (first >= 0) positionUs += frames * 1_000_000L / rate
        if (first < 0 || first >= end || positionUs <= start || end <= start) {
            output.put(inputBuffer).flip()
            return
        }
        val dsp = requireNotNull(filter)
        var frame = 0
        while (frame < frames) {
            val time = first + frame * 1_000_000L / rate
            val count = minOf(32, frames - frame)
            val phase = (time - start).toFloat() / (end - start)
            dsp.tune(phase)
            val exit = tail
            exit?.tune(phase)
            repeat(count) {
                for (ch in 0 until channels) {
                    val x = inputBuffer.short
                    if (time < start || time >= end) output.putShort(x)
                    else {
                        val filtered = dsp.sample(ch, x.toFloat())
                        val result = exit?.sample(ch, filtered) ?: filtered
                        output.putShort(result.roundToInt().coerceIn(-32768,32767).toShort())
                    }
                }
            }
            frame += count
        }
        output.put(inputBuffer).flip()
    }
}
