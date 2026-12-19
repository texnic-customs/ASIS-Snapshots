package music.tune.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import kotlin.concurrent.thread
import kotlin.math.roundToInt

// Local competition references never go through catalog resolution, EQ or normalization.
@OptIn(UnstableApi::class)
internal fun hqRenderers(context: Context): DefaultRenderersFactory =
    object : DefaultRenderersFactory(context) {
        override fun buildAudioSink(context: Context, enableFloatOutput: Boolean,
                                    enableAudioTrackPlaybackParams: Boolean): AudioSink {
            val dry = PcmTuning()
            return DefaultAudioSink.Builder(context)
                .setEnableFloatOutput(false)
                .setAudioProcessors(arrayOf(SoundProcessor { dry }))
                .build()
        }
    }

internal fun MusicStore.disableHqAudio() {
    SqScene.restore(SqMix(), true)
    SqRouteDisplay.value = null
    preferences.edit().putBoolean("pureAudio", false).apply()
}

/** Bounded, low-level generator. Playback is explicit, never resumes after an interruption. */
internal class SqOutput(context: Context, private val onEnd: (Boolean) -> Unit) {
    private val app = context.applicationContext
    private val audio = app.getSystemService(AudioManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) stop()
        }
    }
    private var registered = false
    private var focus: AudioFocusRequest? = null
    @Volatile private var generation = 0
    val active get() = focus != null
    var playing: SqSignal? = null
        private set
    @Volatile var playedFrames = 0
        private set

    fun play(signal: SqSignal, hz: Int, imageSource: SqSignal = SqSignal.IMAGES) {
        if (active) return
        val id = ++generation
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attributes).setOnAudioFocusChangeListener({ value ->
                if (value < 0 && generation == id) stop()
            }, main).build()
        try {
            if (audio.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                onEnd(true)
                return
            }
            focus = request
            playedFrames = 0
            playing = signal
            ContextCompat.registerReceiver(app, receiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                ContextCompat.RECEIVER_NOT_EXPORTED)
            registered = true
            thread(name = "ASIS SQ", isDaemon = true) {
                val failed = try { render(id, SqGenerator(signal, hz, imageSource = imageSource)); false }
                    catch (_: Exception) { true }
                main.post { if (generation == id) stop(failed) }
            }
        } catch (_: Exception) {
            if (active) stop(true) else onEnd(true)
        }
    }

    fun stop(failed: Boolean = false) {
        val request = focus ?: return
        generation++
        focus = null
        playing = null
        if (registered) {
            app.unregisterReceiver(receiver)
            registered = false
        }
        audio.abandonAudioFocusRequest(request)
        onEnd(failed)
    }

    private fun render(id: Int, source: SqGenerator) {
        val mask = AudioFormat.CHANNEL_OUT_STEREO
        val bits = AudioFormat.ENCODING_PCM_16BIT
        val minimum = AudioTrack.getMinBufferSize(SqGenerator.RATE, mask, bits)
        check(minimum > 0)
        val output = AudioTrack.Builder().setAudioAttributes(attributes)
            .setAudioFormat(AudioFormat.Builder().setSampleRate(SqGenerator.RATE)
                .setEncoding(bits).setChannelMask(mask).build())
            .setBufferSizeInBytes(maxOf(minimum, 3840)).setTransferMode(AudioTrack.MODE_STREAM).build()
        try {
            if (generation != id) return
            val mixer = SqMixer(SqGenerator.RATE, SqScene.mix)
            val frame = FloatArray(2)
            val packet = ShortArray(960)
            output.play()
            var left = source.frames
            while (left > 0 && generation == id) {
                mixer.configure(SqScene.mix)
                val count = minOf(left, packet.size / 2)
                repeat(count) { index ->
                    source.nextStereo(frame)
                    mixer.process(frame)
                    packet[index * 2] = (frame[0] * 32767f).roundToInt().toShort()
                    packet[index * 2 + 1] = (frame[1] * 32767f).roundToInt().toShort()
                }
                var sent = 0
                while (sent < count * 2 && generation == id) {
                    val written = output.write(packet, sent, count * 2 - sent, AudioTrack.WRITE_BLOCKING)
                    check(written > 0)
                    sent += written
                }
                left -= count
                // Follow the output clock, not the queued frames or a wall timer.
                if (source.type == SqSignal.IMAGES && generation == id)
                    playedFrames = output.playbackHeadPosition.coerceIn(0,source.frames)
            }
            if (generation != id) {
                output.pause()
                output.flush()
            }
            output.stop()
        } finally {
            output.release()
        }
    }
}
