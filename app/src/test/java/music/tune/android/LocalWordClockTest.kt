package music.tune.android

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class LocalWordClockTest {
    private fun capture() = LocalWordClock(emptyList()).apply { start() }

    private fun samples(frames: Int, channels: Int = 1): ByteBuffer =
        ByteBuffer.allocateDirect(frames * channels * 2 + 4).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0x12345678)
            repeat(frames) {
                putShort(8_000)
                if (channels == 2) putShort(-2_000)
            }
            flip()
            position(4)
        }

    @Test fun resamplesAcrossOddBufferSizesAndPreservesPlaybackBytes() {
        for (rate in listOf(8_000, 16_000, 22_050, 44_100, 48_000, 96_000, 192_000)) {
            capture().use { clock ->
                var consumed = 0
                val pcm = samples(733, 2)
                while (consumed < rate) {
                    val frames = minOf(rate - consumed, 733)
                    pcm.limit(4 + frames * 4)
                    LocalWordClock.sample(pcm, rate, 2) { 37_500_000L + consumed * 1_000_000L / rate }
                    consumed += frames
                    assertEquals(4, pcm.position())
                    assertEquals(4 + frames * 4, pcm.limit())
                    assertEquals(ByteOrder.LITTLE_ENDIAN, pcm.order())
                    assertEquals(8_000, pcm.getShort(4).toInt())
                    assertEquals(-2_000, pcm.getShort(6).toInt())
                }
                repeat(5) { index ->
                    val chunk = requireNotNull(clock.poll())
                    assertEquals(37_500L + index * 200L, chunk.positionMs)
                    assertEquals(clock.generation, chunk.generation)
                    assertEquals(6400, chunk.pcm.size)
                    val mono = ByteBuffer.wrap(chunk.pcm).order(ByteOrder.LITTLE_ENDIAN)
                    while (mono.hasRemaining()) assertEquals(3_000, mono.short.toInt())
                }
                assertNull(clock.poll())
            }
        }
    }

    @Test fun absentTimestampIsNotAZeroTimeAndFlushDiscardsPartialSamples() {
        capture().use { clock ->
            val half = samples(1600)
            LocalWordClock.sample(half,16_000,1) { Long.MIN_VALUE + 1 }
            LocalWordClock.sample(half,16_000,1) { 5_000_000L }
            assertNull(clock.poll())
            val before = clock.generation
            LocalWordClock.flush()
            assertNotEquals(before,clock.generation)
            LocalWordClock.sample(half,16_000,1) { 57_000_000L }
            assertNull(clock.poll())
            LocalWordClock.sample(half,16_000,1) { Long.MIN_VALUE + 1 }
            assertEquals(57_000L,clock.poll()!!.positionMs)
        }
    }

    @Test fun seekFormatSwitchAndBackpressureBreakRecognitionContinuity() {
        capture().use { clock ->
            val data = samples(3200)
            LocalWordClock.sample(data,16_000,1) { 0 }
            val first = clock.generation
            LocalWordClock.sample(data,16_000,1) { 12_000_000 }
            assertNotEquals(first,clock.generation)
            assertEquals(12_000L,clock.poll()!!.positionMs)
            assertNull(clock.poll())
            val second = clock.generation
            LocalWordClock.sample(samples(9600),48_000,1) { 12_200_000 }
            assertNotEquals(second,clock.generation)
            val third = clock.generation
            repeat(15) { i -> LocalWordClock.sample(samples(9600),48_000,1) { 12_400_000L + i * 200_000L } }
            assertNotEquals(third,clock.generation)
            val latest = generateSequence { clock.poll() }.toList()
            assertTrue(latest.size in 1..12)
            assertTrue(latest.all { it.generation == clock.generation })
            assertEquals(15_200L,latest.last().positionMs)
        }
    }

    @Test fun closingAnOldSessionDoesNotStopANewSong() {
        val old = capture()
        val data = samples(3200)
        LocalWordClock.sample(data,16_000,1) { 0L }
        val gen = old.generation
        capture().use { fresh ->
            assertNotEquals(gen,old.generation)
            assertNull(old.poll())
            old.close()
            LocalWordClock.sample(data,16_000,1) { 1_000_000L }
            assertEquals(1_000L,fresh.poll()!!.positionMs)
        }
        LocalWordClock.sample(data,16_000,1) { fail("Timestamp requested without a listener"); 0L }
    }

    private fun words(phrase: String) = phrase.split(" ").mapIndexed { i, word -> word to (500L + i * 350L) }
    private fun song(vararg lines: String) = LocalWordClock(lines.map { LyricsLine(null,it) })

    @Test fun normalizesWordsAndAcceptsOnlyAnIdentifiableLineOnset() {
        val clock = song("[Припев]", "Тёмный город засыпает", "Тихо гаснут огни")
        assertEquals(1 to 850L,clock.match(words("шум темный город засыпает"), -1))
        assertEquals(1 to 500L,clock.match(words("темный горот засыпает"), 1))
        assertEquals(1 to 500L,clock.match(words("темный наш город засыпает"), 1))
        assertEquals(2 to 1550L,clock.match(words("ТЁМНЫЙ город засыпает, Тихо гаснут огни"), 1))
        assertNull(clock.match(words("город засыпает тихо"), 1))
        assertNull(clock.match(words("темный город"), 1))
        assertNull(clock.match(words("совсем другие слова"), 1))
        assertNull(song("Ла ла ла ла").match(words("ла ла ла ла"),0))
    }

    @Test fun repeatedChorusRequiresContextOrANearbyUnambiguousEstimate() {
        val hook = "Видишь синий горизонт"
        val clock = song("Рядом море",hook,"Первый рассвет","На закате","Улетает птица",hook)
        assertNull(clock.match(words(hook),-1))
        assertNull(clock.match(words(hook),3))
        assertEquals(1 to 500L,clock.match(words(hook),1))
        assertEquals(5 to 500L,clock.match(words(hook),4))
        assertEquals(5 to 1200L,clock.match(words("улетает птица $hook"),-1))
        assertNull(clock.match(words(hook).toMutableList().apply { set(2, "горизонт" to 12_000L) },4))
    }
}
