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
