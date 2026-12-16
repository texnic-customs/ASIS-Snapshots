package music.tune.android

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.nio.ByteOrder
import kotlin.math.abs

/** Pull just enough local audio to feed Vosk. Never buffer a full decoded track. */
internal class VocalFileDecoder private constructor(
    private val reader: MediaExtractor,
    private val decoder: MediaCodec,
    private val duration: Long,
) : AutoCloseable {
    companion object {
        fun open(file: File, duration: Long): VocalFileDecoder {
            val reader = MediaExtractor()
            var decoder: MediaCodec? = null
            try {
                reader.setDataSource(file.absolutePath)
                val index = (0 until reader.trackCount).first {
                    reader.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
                }
                reader.selectTrack(index)
                val format = reader.getTrackFormat(index)
                if (format.containsKey(MediaFormat.KEY_DURATION)) {
                    val actual = format.getLong(MediaFormat.KEY_DURATION) / 1000
                    require(actual > 0 && abs(actual - duration) <= maxOf(1500L, duration / 100))
                }
                decoder = MediaCodec.createDecoderByType(requireNotNull(format.getString(MediaFormat.KEY_MIME)))
                decoder.configure(format, null, null, 0)
                decoder.start()
                return VocalFileDecoder(reader, decoder, duration)
            } catch (error: Throwable) {
                optional { decoder?.release() }
                optional { reader.release() }
                throw error
            }
        }
    }

    private val info = MediaCodec.BufferInfo()
    private var inputDone = false
    private var outputDone = false
    private var rate = 0
    private var channels = 0
    private var decodedUs = 0L

    suspend fun next(clock: LocalWordClock): LocalWordClock.Chunk? {
        val context = currentCoroutineContext()
        val started = System.nanoTime()
        while (true) {
            context.ensureActive()
            clock.poll()?.let { return it }
            if (outputDone) {
                check(decodedUs / 1000 >= duration - maxOf(2000L, duration / 100))
                return null
            }
            // A broken codec or a file with a false duration must not monopolize the worker.
            check(System.nanoTime() - started < 5_000_000_000L && decodedUs / 1000 <= duration + 12_000)
            if (!inputDone) {
                val input = decoder.dequeueInputBuffer(4_000)
                if (input >= 0) {
                    val buffer = requireNotNull(decoder.getInputBuffer(input))
                    val size = reader.readSampleData(buffer, 0)
                    if (size < 0) {
                        decoder.queueInputBuffer(input, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        decoder.queueInputBuffer(input, 0, size, reader.sampleTime, 0)
                        reader.advance()
                    }
                }
            }
            val output = decoder.dequeueOutputBuffer(info, 4_000)
            if (output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val format = decoder.outputFormat
                rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                require(!format.containsKey(MediaFormat.KEY_PCM_ENCODING) ||
                    format.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_16BIT)
            } else if (output >= 0) {
                try {
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        val pcm = requireNotNull(decoder.getOutputBuffer(output)).order(ByteOrder.nativeOrder())
                        pcm.position(info.offset)
                        pcm.limit(info.offset + info.size)
                        clock.fileSamples(pcm, rate, channels, info.presentationTimeUs.coerceAtLeast(0L))
                        decodedUs += info.size.toLong() * 1_000_000 / (channels * 2 * rate)
                    }
                    outputDone = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                } finally {
                    decoder.releaseOutputBuffer(output, false)
                }
            }
        }
    }

    override fun close() {
        optional { decoder.stop() }
        optional { decoder.release() }
        optional { reader.release() }
    }
}
