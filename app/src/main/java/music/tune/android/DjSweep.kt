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

/** Each deck owns a DSP chain and a clock. Only the foreground deck publishes measurements. */
internal class DjBus {
    @Volatile var window: FadeWindow? = null
    @Volatile var incoming = true
    @Volatile var foreground = false
    @Volatile var clock: AudioClockSink? = null
}

/** Half-beat echo and a fractional-delay slowdown on the outgoing deck only.
 * By the final beat this deck is already very quiet. The delay grows smoothly
 * to avoid discrete pitch changes, and nothing carries over into the new track. */
internal class DjTail(rate: Int, private val channels: Int, beatMs: Double, spanMs: Long,
                      private val effect: DjEffect = DjEffect.TAPE) {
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
        val x = if (effect == DjEffect.DROP) ((phase - .4f) / .26f).coerceIn(0f,1f)
            else ((phase - .58f) / .34f).coerceIn(0f,1f)
        echo = (if (effect == DjEffect.DROP) .21f else .12f) * x * x * (3f - 2f * x)
    }

    fun sample(channel: Int, input: Float): Float {
        if (channel == 0) {
            val x = (1f - remaining / rampFrames).coerceIn(0f,1f)
            // Integral of a 0..4% linear decrease in speed.
            val back = if (effect == DjEffect.TAPE) .02f * x * x * rampFrames else 0f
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
        val delayed = if (effect == DjEffect.ROOM) {
            val a = index - (echoFrames * 13 / 100) * channels
            val b = index - (echoFrames * 23 / 100) * channels
            val c = index - (echoFrames * 39 / 100) * channels
            (ring[if (a < 0) a + ring.size else a] +
                ring[if (b < 0) b + ring.size else b] +
                ring[if (c < 0) c + ring.size else c]) / 3f
        } else ring[past]
        val value = dry + (delayed - dry) * echo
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
    private val clockUs: () -> Long,
) : BaseAudioProcessor() {
    private var filter: DjSweep? = null
    private var tail: DjTail? = null
    private var last: FadeWindow? = null
    private var positionUs = -1L
    private var hint = -1L
    private var seam: DjSeam? = null

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat =
        if (inputAudioFormat.encoding == C.ENCODING_PCM_16BIT &&
            inputAudioFormat.sampleRate > 0 && inputAudioFormat.channelCount in 1..8) inputAudioFormat
        else AudioFormat.NOT_SET

    override fun onFlush() {
        // A gapless renderer may flush between two compatible input streams.
        // Keep only a pending spill for the same authored transition.
        if (last?.join == true && last === bus.window &&
            seam?.accepts(inputAudioFormat.sampleRate, inputAudioFormat.channelCount) == true) return
        positionUs = -1L
        hint = -1L
        last = null
        filter = null
        tail = null
        seam = null
    }

    private fun finish(output: ByteBuffer) {
        output.flip()
        if (!BuildConfig.IS_WATCH && bus.foreground) {
            PlayedSpectrum.sampleDeck(output, inputAudioFormat.sampleRate, inputAudioFormat.channelCount, bus)
        }
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        if (!inputBuffer.hasRemaining()) return
        val output = replaceOutputBuffer(inputBuffer.remaining())
        val window = bus.window
        val incoming = bus.incoming
        if (window == null) {
            last = null
            tail = null
            seam = null
            finish(output.put(inputBuffer))
            return
        }
        val rate = inputAudioFormat.sampleRate
        val channels = inputAudioFormat.channelCount
        if (last !== window) {
            seam = if (window.join) DjSeam(rate, channels, window.end) else null
            filter = DjSweep(rate, channels, incoming)
            tail = window.mixPlan?.takeIf { !incoming && window.effect in TAIL_EFFECTS }?.let {
                DjTail(rate,channels,it.sourceBeat,window.end-window.start,window.effect)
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
        seam?.let {
            it.process(first, inputBuffer, output)
            finish(output)
            return
        }
        if (first < 0 || first >= end || positionUs <= start || end <= start) {
            finish(output.put(inputBuffer))
            return
        }
        val dsp = requireNotNull(filter)
        var frame = 0
        while (frame < frames) {
            val time = first + frame * 1_000_000L / rate
            val count = minOf(32, frames - frame)
            val phase = (time - start).toFloat() / (end - start)
            dsp.tune(when (window.effect) {
                DjEffect.CLEAN -> if (incoming) 1f else 0f
                DjEffect.DROP -> ((phase - .52f) / .32f).coerceIn(0f,1f)
                else -> phase
            })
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
        finish(output.put(inputBuffer))
    }
}
