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
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        if (!inputBuffer.hasRemaining()) return
        val output = replaceOutputBuffer(inputBuffer.remaining())
        val window = bus.window
        // On a short song the current position may still overlap the next
        // intro's time range while the outgoing copy is being prepared.
        if (window == null || incoming && !bus.incomingArmed) {
            last = null
            output.put(inputBuffer).flip()
            return
        }
        val rate = inputAudioFormat.sampleRate
        val channels = inputAudioFormat.channelCount
        if (last !== window) {
            filter = DjSweep(rate, channels, incoming)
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
            dsp.tune((time - start).toFloat() / (end - start))
            repeat(count) {
                for (ch in 0 until channels) {
                    val x = inputBuffer.short
                    output.putShort(if (time < start || time >= end) x else
                        dsp.sample(ch, x.toFloat()).roundToInt().coerceIn(-32768,32767).toShort())
                }
            }
            frame += count
        }
        output.put(inputBuffer).flip()
    }
}
