package music.tune.android

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.round
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

class DjLiveGridTest {
    private val rate = 48_000
    private val channels = 2
    private val chunkMs = 25
    private val chunkSamples = rate * chunkMs / 1000
    private val beatMs = 500.0
    private val pulseMs = 40
    private val firstKickMs = 250.0

    private fun chunk(startUs: Long, silent: Boolean = false): ByteBuffer {
        val buf = ByteBuffer.allocate(chunkSamples * channels * 2).order(ByteOrder.LITTLE_ENDIAN)
        val startMs = startUs / 1000.0
        for (i in 0 until chunkSamples) {
            val t = startMs + i * 1000.0 / rate
            val phase = (t - firstKickMs + beatMs) % beatMs
            val v = if (!silent && phase < pulseMs)
                (0.8 * Short.MAX_VALUE * sin(2 * PI * 220 * phase / 1000)).toInt().toShort()
            else 0.toShort()
            buf.putShort(v)
            buf.putShort(v)
        }
        buf.flip()
        return buf
    }

    private fun feed(grid: DjLiveGrid, fromMs: Int, toMs: Int, silent: Boolean = false) {
        var t = fromMs
        while (t < toMs) {
            val pcm = chunk(t * 1000L, silent)
            grid.consume(pcm, rate, channels, t * 1000L)
            assertEquals(0, pcm.position())
            t += chunkMs
        }
    }

    private fun assertLocked(grid: DjLiveGrid, atMs: Long) {
        val g = requireNotNull(grid.grid(atMs))
        assertEquals(120.0, g.bpm.toDouble(), 1.0)
        val cycles = (firstKickMs - g.phaseMs) / g.beatMs
        val error = abs(cycles - round(cycles)) * g.beatMs
        assertTrue("phase error $error ms at $atMs ms", error < 32)
    }

    @Test fun positionsUnchangedAcrossChunks() {
        val grid = DjLiveGrid()
        feed(grid, 0, 12_000)
        for (at in listOf(9_000L, 11_000L)) assertLocked(grid, at)
    }

    @Test fun seekDiscontinuityAndSilenceReject() {
        val seeked = DjLiveGrid()
        feed(seeked, 0, 12_000)
        // Position jumps forward 2 s while the audio stream continues.
        feed(seeked, 14_000, 14_500)
        assertNull(seeked.grid(14_400))

        val quiet = DjLiveGrid()
        feed(quiet, 0, 12_000, silent = true)
        assertNull(quiet.grid(11_000))
    }

    @Test fun staleCursorAndReset() {
        val grid = DjLiveGrid()
        feed(grid, 0, 6_000)
        assertNull(grid.grid(11_000))
        feed(grid, 6_000, 12_000)
        assertLocked(grid, 9_000)
        grid.reset()
        assertNull(grid.grid(9_000))
    }
}
