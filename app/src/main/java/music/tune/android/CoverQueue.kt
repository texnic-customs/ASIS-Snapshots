package music.tune.android

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** All calls are on the UI thread. Only pending work is retained, Coil owns the cache. */
internal class CoverQueue<K, V>(
    private val scope: CoroutineScope,
    private val limit: Int = 6,
    private val load: suspend (K) -> V?
) {
    private inner class Request(var priority: Boolean) {
        val observers = mutableSetOf<(V?) -> Unit>()
        var job: Job? = null
    }

    private val requests = linkedMapOf<K, Request>()
    private var running = 0

    fun enqueue(key: K, priority: Boolean, receive: (V?) -> Unit): () -> Unit {
        val item = requests.getOrPut(key) { Request(priority) }
        if (priority) item.priority = true
        item.observers.add(receive)
        pump()
        return {
            if (item.observers.remove(receive) && item.observers.isEmpty() && requests[key] === item) {
                requests.remove(key)
                item.job?.let { it.cancel(); running-- }
                pump()
            }
        }
    }

    private fun pump() {
        while (running < limit) {
            val (key, item) = requests.entries.firstOrNull { it.value.job == null && it.value.priority }
                ?: requests.entries.firstOrNull { it.value.job == null } ?: return
            running++
            val job = scope.launch(start = CoroutineStart.LAZY) {
                val value = try {
                    load(key)
                } catch (_: Exception) {
                    null
                }
                if (requests[key] !== item) return@launch
                requests.remove(key)
                running--
                try {
                    item.observers.toList().forEach { it(value) }
                } finally {
                    pump()
                }
            }
            item.job = job
            job.start()
        }
    }
}
