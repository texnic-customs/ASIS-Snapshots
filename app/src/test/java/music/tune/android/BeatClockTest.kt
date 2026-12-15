package music.tune.android

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class BeatClockTest {
    @Test fun tempoOnPcmWithSplitBuffers() {
        for (rate in listOf(44100,48000)) for (period in listOf(400,500,750)) {
            val detector = PulseDetector(rate)
            val pcm = ByteBuffer.allocate(2048 * 4).order(ByteOrder.nativeOrder())
            for (chunk in 0 until rate * 8 / 2048) {
                pcm.clear()
                repeat(2048) { offset ->
                    val t = (chunk * 2048L + offset) * 1000 / rate
                    val value = if (t % period < 30) 18000 else 30
                    pcm.putShort(value.toShort()).putShort(value.toShort())
                }
                pcm.flip()
                detector.consume(pcm, 2)
                assertEquals(0, pcm.position())
            }
            assertEquals(60000 / period, detector.tempo)
        }
    }
    @Test fun noSpuriousTempoAndResetBetweenTracks() {
        BeatClock.setEnabled("track1")
        val silence = ByteBuffer.allocate(48000 * 2)
        repeat(10) { BeatClock.sample(silence, 48000, 1) }
        assertEquals(0,BeatClock.bpm())
        assertNull(BeatClock.lastBeatAgoMs())
        BeatClock.setEnabled("track2")
        assertNull(BeatClock.lastBeatAgoMs())
        BeatClock.setEnabled(null)
    }
}
