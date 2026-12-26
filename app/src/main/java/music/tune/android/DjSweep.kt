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
    val live = DjLiveGrid()
    @Volatile var followBeats = false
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
    private val bass = FloatArray(channels)
    private val bassAlpha = (1 - exp(-2 * PI * 165 / rate)).toFloat()
    private var cut = 0f
    private var amount = 0f
    private var alpha = 1f
    private var active = false

    fun reset() {
        low.fill(0f)
        bass.fill(0f)
        cut = 0f
        active = false
        amount = 0f
    }

    // Incoming highs open up while the outgoing bass is removed. Limit coefficient
    // calculation to once per 32 frames with a smoothstep wet envelope.
    fun tune(phase: Float, bassTransfer: Float? = null) {
        val x = phase.coerceIn(0f,1f)
        val wet = if (incoming) 1f - x else x
        amount = wet * wet * (3f - 2f * wet)
        val hz = if (incoming) 420.0 * exp(3.55 * x) else 32.0 * exp(3.8 * x)
        alpha = (1 - exp(-2 * PI * minOf(rate * .44, hz) / rate)).toFloat()
        cut = 0f
        if (bassTransfer != null) {
            val p = bassTransfer.coerceIn(0f,1f)
            val handoff = p * p * (3f - 2f * p)
            cut = if (incoming) 1f - handoff else handoff
            // Leave the outgoing midrange intact, open the new highs gradually.
            if (!incoming) amount = 0f
        }
        active = amount > .0001f
    }

    fun sample(channel: Int, x: Float): Float {
        val filtered = low[channel] + alpha * (x - low[channel])
        low[channel] = filtered
        val wet = if (incoming) filtered else x - filtered
        val value = if (active) x + (wet - x) * amount else x
        if (cut <= 0f) return value
        bass[channel] += bassAlpha * (value - bass[channel])
        return value - cut * bass[channel]
    }
}

// Use the very same incoming beat on both decks. Spread the bass change
// over part of a beat, including when a short manual fade starts off-grid.
internal data class BassTransfer(val centre: Float, val width: Float) {
    fun at(phase: Float) = ((phase - centre) / width + .5f).coerceIn(0f,1f)
}

internal fun FadeWindow.bassTransfer(): BassTransfer? {
    if (effect != DjEffect.BASS_SWAP) return null
    val plan = mixPlan ?: return null
    val span = (incomingEnd - incomingStart).toDouble()
    if (span < 500 || plan.targetBeat !in 200.0..1200.0) return null
    val first = plan.targetPhase - incomingStart
    val nearest = first + kotlin.math.round((span * .5 - first) / plan.targetBeat) * plan.targetBeat
    val fraction = nearest / span
    if (fraction !in .22.. .78) return null
    return BassTransfer(fraction.toFloat(), (.48 * plan.targetBeat / span).toFloat().coerceIn(.005f,.36f))
}

@OptIn(UnstableApi::class)
internal class DjTransitionProcessor(
    private val bus: DjBus,
    private val boostEnabled: () -> Boolean,
    private val clockUs: () -> Long,
) : BaseAudioProcessor() {
    private var filter: DjSweep? = null
    private var tail: DjTail? = null
    private var last: FadeWindow? = null
    private var transfer: BassTransfer? = null
    private var positionUs = -1L
    private var hint = -1L
    private var seam: DjSeam? = null

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat =
        if (inputAudioFormat.encoding == C.ENCODING_PCM_16BIT &&
            inputAudioFormat.sampleRate > 0 && inputAudioFormat.channelCount in 1..8) inputAudioFormat
        else AudioFormat.NOT_SET

    override fun onFlush() {
        bus.live.reset()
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

    private val boost = OutputBoost()

    private fun finish(output: ByteBuffer) {
        output.flip()
        if (!BuildConfig.IS_WATCH) {
            // Reserve headroom while Android mixes two independent AudioTracks.
            boost.process(output, inputAudioFormat.sampleRate, inputAudioFormat.channelCount,
                boostEnabled() && bus.window == null)
        }
        if (!BuildConfig.IS_WATCH && bus.foreground) {
            PlayedSpectrum.sampleDeck(output, inputAudioFormat.sampleRate, inputAudioFormat.channelCount, bus)
        }
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        if (!inputBuffer.hasRemaining()) return
        val output = replaceOutputBuffer(inputBuffer.remaining())
        if (bus.foreground && bus.followBeats) {
            bus.live.consume(inputBuffer,inputAudioFormat.sampleRate,inputAudioFormat.channelCount,clockUs())
        }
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
            transfer = window.bassTransfer()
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
            }, transfer?.at(phase))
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
