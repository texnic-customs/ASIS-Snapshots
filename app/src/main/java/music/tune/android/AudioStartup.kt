package music.tune.android

import java.io.InterruptedIOException
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask

/** In-memory metadata only. DJ analysis, downloads and the decks may ask for the
 * same signed URL simultaneously. Never hold the cache lock while doing IO. */
internal class StreamLookup(private val clock: () -> Long) {
    private data class Key(val uid: String, val track: String, val quality: String, val cap: Int?)
    private data class Entry(val at: Long, val source: Stream)
    private val ready = LinkedHashMap<Key, Entry>(32, .75f, true)
    private val loading = mutableMapOf<Key, FutureTask<Stream>>()

    @Synchronized fun clear() {
        ready.clear()
        loading.clear()
    }

    fun get(uid: String, track: String, quality: String, cap: Int?, load: () -> Stream): Stream {
        // A cap requests all permitted tiers regardless of normal quality.
        val key = Key(uid, track, if (cap == null) quality else "", cap)
        val job = synchronized(this) {
            ready[key]?.let {
                if (clock() - it.at in 0L until 90_000L) return it.source
                ready.remove(key)
            }
            loading.getOrPut(key) { FutureTask<Stream> { load() } }
        }
        // Exactly one caller performs the request. A cancelled waiter must not
        // cancel the owner or start a second request for the same key.
        job.run()
        val source = try {
            job.get()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException("Ожидание ссылки прервано").apply { initCause(e) }
        } catch (e: ExecutionException) {
            synchronized(this) { if (loading[key] === job) loading.remove(key) }
            throw e.cause ?: e
        }
        synchronized(this) {
            // A late response cannot repopulate a cleared cache or overwrite a newer lookup.
            if (loading[key] === job) {
                loading.remove(key)
                ready[key] = Entry(clock(), source)
                if (ready.size > 32) ready.remove(ready.keys.first())
            }
        }
        return source
    }
}

/** Additional early-start path only. Keep the existing Media3 thresholds for
 * rebuffering and for weak or unknown throughput. No bandwidth probes. */
internal fun canStartAudioEarly(bufferedUs: Long, speed: Float, rebuffering: Boolean, bitsPerSecond: Long): Boolean {
    if (rebuffering || speed <= 0f || bitsPerSecond < 2_500_000L) return false
    val targetUs = if (bitsPerSecond >= 5_000_000L) 1_200_000L else 1_800_000L
    return bufferedUs >= targetUs * speed
}

/** Playback and DJ may resolve the same complete file. Never retain a completed
 * file here: the disk cache owns eviction and the edition is checked on every open. */
internal class PlaybackTransfers {
    private data class Key(val path: java.io.File, val encrypted: Boolean, val codec: String?)
    private val active = java.util.concurrent.ConcurrentHashMap<Key, FutureTask<java.io.File>>()

    fun clear() = active.clear()

    fun load(path: java.io.File, stream: Stream, fetch: () -> java.io.File): java.io.File {
        val key = Key(path, stream.key != null, stream.codec)
        val candidate = FutureTask<java.io.File> { fetch() }
        val task = active.putIfAbsent(key, candidate) ?: candidate
        try {
            if (task === candidate) task.run()
            return task.get()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException("Ожидание записи прервано").apply { initCause(e) }
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        } finally {
            if (task.isDone) active.remove(key, task)
        }
    }
}

/** Per deck. A high historical bandwidth estimate alone cannot justify an earlier start. */
internal class CarStreamStart {
    private var since = -1L
    private var firstUs = 0L
    private var lastUs = 0L

    fun reset() { since = -1L }

    fun ready(nowMs: Long, bufferedUs: Long, speed: Float, retry: Boolean, bps: Long): Boolean {
        if (retry || bps < 5_000_000L || speed !in 0.5f..2f || bufferedUs <= 0L) {
            reset()
            return false
        }
        if (since < 0L || bufferedUs < lastUs || nowMs - since > 1_000L) {
            since = nowMs
            firstUs = bufferedUs
        }
        lastUs = bufferedUs
        val elapsed = nowMs - since
        return elapsed >= 100L && bufferedUs >= 800_000L * speed &&
            bufferedUs - firstUs >= elapsed * 2_000L * speed
    }
}
