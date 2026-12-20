package music.tune.android

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class AudioStartupTest {
    @Test fun fastCarStreamStartsSoonerOnlyWithSustainedHeadroom() {
        fun start(car: CarStreamStart?, rate: Long, bps: Long, retry: Boolean = false, speed: Float = 1f) =
            (0L..3000L step 10).firstOrNull { ms ->
                val us = ms * rate
                canStartAudioEarly(us, speed, retry, bps) || car?.ready(ms, us, speed, retry, bps) == true
            }
        assertEquals(300L, start(null, 4000, 8_000_000))
        assertEquals(200L, start(CarStreamStart(), 4000, 8_000_000))
        assertEquals(400L, start(CarStreamStart(), 4000, 8_000_000, speed = 2f))
        assertEquals(1200L, start(CarStreamStart(), 1000, 8_000_000))
        assertEquals(450L, start(CarStreamStart(), 4000, 3_000_000))
        assertNull(start(CarStreamStart(), 4000, 8_000_000, retry = true))
        assertNull(start(CarStreamStart(), 4000, 0))
        val gate = CarStreamStart()
        assertFalse(gate.ready(0, 800_000, 1f, false, 8_000_000))
        assertFalse(gate.ready(200, 800_000, 1f, false, 8_000_000))
    }

    @Test fun playbackAndDjShareOnlyAnActiveTransfer() {
        val transfers = PlaybackTransfers()
        val path = java.io.File("account-a/track-quality")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val count = AtomicInteger()
        val pool = Executors.newSingleThreadExecutor()
        try {
            val first = pool.submit<java.io.File> {
                transfers.load(path, source) {
                    count.incrementAndGet()
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    path
                }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val other = java.io.File("account-b/track-quality")
            assertEquals(other, transfers.load(other, source) { other })
            val waiter = java.util.concurrent.FutureTask<java.io.File> { transfers.load(path, source) { count.incrementAndGet(); path } }
            val thread = Thread(waiter)
            thread.start()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (thread.state != Thread.State.WAITING && !waiter.isDone && System.nanoTime() < deadline) Thread.sleep(1)
            release.countDown()
            assertEquals(path, first.get(5, TimeUnit.SECONDS))
            assertEquals(path, waiter.get(5, TimeUnit.SECONDS))
            assertEquals(1, count.get())
            val error = java.io.IOException("network")
            assertSame(error, runCatching { transfers.load(path, source) { throw error } }.exceptionOrNull())
            assertEquals(path, transfers.load(path, source) { path })
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    private val source = Stream(listOf("https://example.invalid/audio"), codec = "flac-mp4")

    @Test fun startupKeepsSlowLinksRebufferingAndPlaybackSpeedSafe() {
        for (rate in listOf(-1L, 0L, 1_000_000L, 2_499_999L)) {
            assertFalse(canStartAudioEarly(2_999_999L, 1f, false, rate))
        }
        assertFalse(canStartAudioEarly(2_999_999L, 1f, true, 10_000_000L))
        assertFalse(canStartAudioEarly(1_799_999L, 1f, false, 2_500_000L))
        assertTrue(canStartAudioEarly(1_800_000L, 1f, false, 2_500_000L))
        assertFalse(canStartAudioEarly(1_199_999L, 1f, false, 5_000_000L))
        assertTrue(canStartAudioEarly(1_200_000L, 1f, false, 5_000_000L))
        assertFalse(canStartAudioEarly(2_399_999L, 2f, false, 5_000_000L))
        assertTrue(canStartAudioEarly(2_400_000L, 2f, false, 5_000_000L))
    }

    @Test fun sameTrackHasOneLookupWhileOtherTracksResolveIndependently() {
        val lookup = StreamLookup { 1L }
        val started = CountDownLatch(1)
        val ready = CountDownLatch(1)
        val waiters = CountDownLatch(3)
        val calls = AtomicInteger()
        val pool = Executors.newFixedThreadPool(5)
        fun get() = lookup.get("a","1","lossless",null) {
            calls.incrementAndGet()
            started.countDown()
            check(ready.await(5,TimeUnit.SECONDS))
            source
        }
        try {
            val first = pool.submit<Stream> { get() }
            assertTrue(started.await(5,TimeUnit.SECONDS))
            val more = List(3) { pool.submit<Stream> { waiters.countDown(); get() } }
            assertTrue(waiters.await(5,TimeUnit.SECONDS))
            val other = pool.submit<Stream> { lookup.get("a","2","lossless",null) { source } }
            assertSame(source, other.get(5,TimeUnit.SECONDS))
            ready.countDown()
            for (future in more + first) assertSame(source, future.get(5,TimeUnit.SECONDS))
            assertEquals(1,calls.get())
        } finally { ready.countDown(); pool.shutdownNow() }
    }

    @Test fun clearingWhileLookupRunsCannotReplaceNewSession() {
        val lookup = StreamLookup { 10L }
        val replacement = source.copy(codec="mp3")
        lookup.get("a","1","hq",null) {
            lookup.clear()
            lookup.get("a","1","hq",null) { replacement }
            source
        }
        assertSame(replacement,lookup.get("a","1","hq",null) { error("must retain new result") })
    }

    @Test fun urlCacheIsBoundedAndPartitionsUsersQualityAndCap() {
        var time = 0L
        var calls = 0
        val lookup = StreamLookup { time }
        fun get(uid:String="a", id:String="1", quality:String="hq", cap:Int?=null) =
            lookup.get(uid,id,quality,cap) { calls++; source }
        get()
        time=89_999L
        get()
        assertEquals(1,calls)
        time++
        get()
        get("b")
        get(quality="lossless")
        get(cap=128)
        get(quality="lossless",cap=128)
        get(cap=150)
        assertEquals(6,calls)
        for(i in 2..33) get(id=i.toString())
        get()
        assertEquals(39,calls)
    }

    @Test fun failedResponseKeepsHttpStatusAndCanRetry() {
        val lookup = StreamLookup { 0L }
        val error = MusicError("slow down",429)
        try {
            lookup.get("a","1","hq",null) { throw error }
            fail("expected failure")
        } catch(e:MusicError) { assertSame(error,e) }
        assertSame(source,lookup.get("a","1","hq",null) { source })
    }
}
