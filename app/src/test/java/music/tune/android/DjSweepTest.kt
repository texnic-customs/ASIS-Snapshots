package music.tune.android

import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.*
import org.junit.Test

class DjSweepTest {
    private val a = Track("1","One", duration=160_000L, fade=FadePoints(0.0,0.12,158.6,159.0))
    private val b = Track("2","Two", duration=180_000L, fade=FadePoints(.6,.9,179.1,180.0))

    @Test fun djAutoUsesAudibleOverlapInsteadOfSilenceTrim() {
        val plain = fadeWindow(a,b,160_000,djFadeSetting(-1,false,false),false)!!
        val mixed = fadeWindow(a,b,160_000,djFadeSetting(-1,true,false),false)!!
        assertEquals(400L, plain.end - plain.start)
        assertEquals(40_000L, mixed.end - mixed.start)
        assertEquals(600L, mixed.incomingStart)
        assertEquals(159_000L, mixed.end)
        assertEquals(40_000L, mixed.incomingEnd - mixed.incomingStart)
        assertEquals(DJ_AUTO_SECONDS, djFadeSetting(3,true,false))
        assertEquals(DJ_AUTO_SECONDS, djFadeSetting(0,true,false))
        assertEquals(0, djFadeSetting(0,false,false))
        assertEquals(3, djFadeSetting(3,false,false))
        assertEquals(FadeWindow(159_600L,160_000L,0,400L), ordinaryWindow(plain,160_000,b.duration,-1))
        assertEquals(FadeWindow(145_000L,160_000L,0,15_000L), ordinaryWindow(plain,160_000,b.duration,15))
        assertEquals(0, djFadeSetting(-1,true,true))
    }

    @Test fun sameAlbumIsNeverBlendedWhenGaplessIsOn() {
        val album = Card(Kind.ALBUM, "record","Record")
        assertTrue(skipAlbumBlend(a.copy(album = album),b.copy(album = album),true))
        assertFalse(skipAlbumBlend(a.copy(album = album),b.copy(album = album),false))
        assertFalse(skipAlbumBlend(a.copy(album = album),b.copy(album = album.copy(id="other")),true))
        assertFalse(skipAlbumBlend(a,b,true))
    }

    @Test fun delayedDecoderReachesFullVolumeAtTheCueNotSecondsLater() {
        assertEquals(0f, djOverlap(0, 1200, 5000), 0f)
        assertEquals(.5f, djOverlap(1900, 3100, 5000), 1e-5f)
        assertEquals(1f, djOverlap(3800, 5000, 5000), 0f)
        assertEquals(1f, djOverlap(300, 9000, 5000), 0f)
        assertEquals(0f, djOverlap(0, 0, 0), 0f)
    }

    private fun response(incoming: Boolean, progress: Float, hz: Double): Double {
        val filter = DjSweep(48_000, 2, incoming)
        filter.tune(progress)
        var energy = 0.0
        repeat(24_000) { i ->
            val x = sin(2 * PI * i * hz / 48_000.0).toFloat()
            val out = filter.sample(0,x)
            if (i >= 12_000) energy += out * out
            assertEquals(0f, filter.sample(1,0f), 0f)
        }
        return sqrt(energy / 6000)
    }

    @Test fun incomingOpensHighsAndOutgoingDropsBass() {
        assertTrue(response(true,0f,60.0) > .9)
        assertTrue(response(true,0f,8000.0) < .1)
        assertEquals(1.0, response(true,1f,8000.0), .001)
        assertEquals(1.0, response(false,0f,60.0), .001)
        assertTrue(response(false,1f,60.0) < .1)
        assertTrue(response(false,1f,8000.0) > .8)
    }

    @Test fun resettingASeekRemovesTheTailAndReturnsToDrySamples() {
        val sweep = DjSweep(44_100,1,true)
        sweep.tune(.05f)
        repeat(100) { sweep.sample(0,20_000f) }
        sweep.reset()
        assertEquals(0f, sweep.sample(0,0f),0f)
        assertEquals(-1300f, sweep.sample(0,-1300f),0f)
    }
}
