package music.tune.android

import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

class DjAlbumTest {
    private val source = Card(Kind.ALBUM, "42", "Record")
    private val a = Track("1", "A", album = source, duration = 180_000)
    private val b = Track("2", "B", album = source, duration = 180_000)
    private val context = PlayContext("album", "42")
    private val grid = DjGrid(500.0, 7.0, .9)

    @Test fun onlyAutomaticOrderedAlbumPlaybackCanChangePlans() {
        assertTrue(isDjAlbumPair(a, b, context, context, true, DJ_AUTO_SECONDS))
        assertFalse(isDjAlbumPair(a, b, context, context, false, DJ_AUTO_SECONDS))
        assertFalse(isDjAlbumPair(a, a, context, context, true, DJ_AUTO_SECONDS))
        assertFalse(isDjAlbumPair(a, b, context, context.copy(item = "Other"), true, DJ_AUTO_SECONDS))
        assertFalse(isDjAlbumPair(a, b, context, PlayContext("radio","42"), true, DJ_AUTO_SECONDS))
        for (manual in listOf(-1, 0, 1, 6, 12, 15)) {
            assertFalse(isDjAlbumPair(a, b, context, context, true, manual))
        }
        assertTrue(skipAlbumBlend(a, b, gapless = true))
        assertEquals(0, djFadeSetting(-1, dj = true, pure = true))
    }

    @Test fun restrictedNetworksOnlyAllowAlreadyLocalAudio() {
        for (mask in 0..7) {
            fun allowed(local: Boolean) = allowDjScan(local, mask and 1 != 0, mask and 2 != 0, mask and 4 != 0)
            assertTrue(allowed(true))
            assertEquals(mask == 0, allowed(false))
        }
    }

    // Real mono/stereo PCM through the existing analysis filters. Random,
    // repeatable note changes prevent mistaking a metronome for a duplicate.
    private fun edge(head: Boolean, startMs: Int, gain: Float, rate: Int): DjEdge {
        val pcm = StreamingAudioAnalyzer(2, rate, head)
        val start = startMs * rate / 1_000
        repeat(12 * rate) { frame ->
            val t = (frame + start).toDouble() / rate
            val note = (t * 13).toInt()
            val envelope = .19 + .16 * sin(note * note * 1.723)
            val x = (gain * envelope * (sin(2 * PI * t * (70 + note % 31)) +
                .44 * sin(2 * PI * t * (450 + note % 5 * 76)) +
                .18 * sin(2 * PI * t * (2210 + note % 7 * 234)))).toFloat()
            pcm.pushSample(x)
            pcm.pushSample(x)
        }
        return requireNotNull(pcm.edge(head, 180_000))
    }

    @Test fun aUniqueRepeatedRecordingLocksAtItsActualOffsetEvenAtDifferentGain() {
        for (rate in listOf(16_000, 44_100)) {
            val left = edge(false, 0, 1f, rate)
            val right = edge(true, 8_530, .8f, rate)
            val result = albumJoin(left, right, 180_000)
            assertTrue("Unexpected join at $rate Hz: $result", result is AlbumOverlap)
            val match = result as AlbumOverlap
            assertEquals(3_470, match.spanMs)
            assertTrue(match.cueMs in 1_735..2_776)
            // A stale duration must never seek into a different edition.
            assertEquals(AlbumJoin.Native, albumJoin(left, right, 177_000))
        }
    }

    private fun periodic(level: Int = 0): DjEdge {
        val sig = DjSignature(ByteArray(1600 * 3) { i ->
            (44 + level + i % 3 + if ((i / 3) % 100 < 25) 13 else 0).toByte()
        })
        return DjEdge(null, 0, 1f, -15f, 180_000, grid, signature = sig)
    }

    @Test fun sharedGrooveNeedsMatchingBeatPhaseAndLevelsAndNeverRemovesRepeatedBars() {
        val first = periodic()
        val second = periodic(-1)
        assertNull(first.signature!!.duplicate(second.signature!!))
        assertEquals(AlbumJoin.Native, albumJoin(first, second, 180_000))
        assertEquals(AlbumJoin.Regular, albumJoin(first, second.copy(grid = grid.copy(phaseMs = 121.0)), 180_000))
        assertEquals(AlbumJoin.Regular, albumJoin(first, periodic(-12), 180_000))
        assertEquals(AlbumJoin.Regular, albumJoin(first, second.copy(trimMs = 900), 180_000))
        assertEquals(AlbumJoin.Native, albumJoin(first, null, 180_000))
    }

    @Test fun aLateSeekCannotShiftARepeatAndOnlyTheMutedClockGetsANudge() {
        val original = FadeWindow(176_500,180_000,0,3500,dj = true, albumOverlap = AlbumOverlap(3500,2000))
        assertEquals(original, original.fitDjWindow(150_000, 1f))
        assertNull(original.fitDjWindow(176_700, 1f))
        assertEquals(1f, albumLockRate(7), 0f)
        assertEquals(.85f, albumLockRate(-300), .00001f)
        assertEquals(1.15f, albumLockRate(300), .00001f)
    }

    @Test fun bufferingOrDriftVetoesALastSecondSwitch() {
        val stable = AlbumClockLock(1500)
        val buffered = AlbumClockLock(1500)
        val drift = AlbumClockLock(1500)
        for (ms in 1380L..1500L step 10) {
            assertEquals(ms == 1500L, stable.ready(ms, 2, true))
            assertFalse(buffered.ready(ms, 2, ms != 1470L))
            assertFalse(drift.ready(ms, if (ms == 1470L) 21 else 2, true))
        }
        assertFalse(stable.ready(1560L, 3, true))
    }

    @Test fun aNewVocalOverAnOtherwiseIdenticalBackingMustNotBeHidden() {
        val random = kotlin.random.Random(2027)
        val encoded = ByteArray(1600 * 3) { random.nextInt(20, 54).toByte() }
        val changed = encoded.copyOf()
        for (i in 600..640) changed[3 * i + 1] = (encoded[3 * i + 1] + 10).toByte()
        assertNotNull(DjSignature(encoded).duplicate(DjSignature(encoded)))
        assertNull(DjSignature(encoded).duplicate(DjSignature(changed)))
    }
}
