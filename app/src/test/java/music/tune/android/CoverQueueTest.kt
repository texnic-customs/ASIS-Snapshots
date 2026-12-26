package music.tune.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class CoverQueueTest {
    @Test fun shareWorkAndCancelOnlyDetachedRecipient() = runBlocking {
        var fetches = 0
        val queue = CoverQueue<String, String>(this) { fetches++; it }
        val results = mutableListOf<String?>()
        val release = queue.enqueue("art", false) { fail("Detached receiver") }
        queue.enqueue("art", true) { results.add(it) }
        release()
        yield()
        assertEquals(1, fetches)
        assertEquals(listOf("art"), results)
    }

    @Test fun playerJumpsAheadAndFailureDoesNotStallList() = runBlocking {
        val order = mutableListOf<String>()
        val queue = CoverQueue<String, String>(this, 1) {
            order.add(it)
            if (it == "first") throw java.io.IOException()
            it
        }
        val results = mutableListOf<String?>()
        for (key in listOf("first", "list", "player")) {
            queue.enqueue(key, key == "player") { results.add(it) }
        }
        repeat(4) { yield() }
        assertEquals(listOf("first", "player", "list"), order)
        assertEquals(listOf(null, "player", "list"), results)
    }

    @Test fun cancelOldRequestAndReuseSameKeyWithoutStaleResult() = runBlocking {
        val blocked = CompletableDeferred<String>()
        var count = 0
        val queue = CoverQueue<String, String>(this, 1) {
            if (++count == 1) blocked.await() else "new"
        }
        val results = mutableListOf<String?>()
        val release = queue.enqueue("A", true) { results.add(it) }
        yield()
        release()
        queue.enqueue("A", true) { results.add(it) }
        blocked.complete("old")
        repeat(3) { yield() }
        assertEquals(listOf("new"), results)
    }
}
