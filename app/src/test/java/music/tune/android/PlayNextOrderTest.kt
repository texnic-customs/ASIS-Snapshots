package music.tune.android

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlayNextOrderTest {
    private data class Row(val id: String, val token: String? = null)
    private val queue = mutableListOf(Row("before"), Row("now"), Row("radio-1"), Row("radio-2"))
    private var order = PlayNextOrder()
    private var current = 1
    private var serial = 0

    private fun insert(vararg ids: String): Int {
        order.reconcile(current, queue.map { it.token })
        val at = order.insertionIndex(current, queue.size) { queue[it].token }
        queue.addAll(at, ids.map { Row(it, (++serial).toString()) })
        return at - current - 1 + ids.size
    }

    private fun upcoming() = queue.drop(current + 1).map { it.id }

    @Test fun individualAndBatchRequestsAreFifoAndNeverDeduplicated() {
        assertEquals(1, insert("A"))
        queue.add(Row("ordinary append"))
        assertEquals(3, insert("B", "A"))
        assertEquals(4, insert("now"))
        assertEquals(listOf("A","B","A","now","radio-1","radio-2","ordinary append"), upcoming())
        current++
        assertEquals(4, insert("C"))
        assertEquals(listOf("B","A","now","C","radio-1","radio-2","ordinary append"), upcoming())
    }

    @Test fun repeatOneDoesNotConsumeTheNextBlockButPreviousDoesNotResurrectPlayedRequests() {
        insert("same", "same", "C")
        assertEquals(4, insert("D")) // repeating the current track
        current += 2
        assertEquals(3, insert("E"))
        assertEquals(listOf("C","D","E","radio-1","radio-2"), upcoming())
        current--
        assertEquals(1, insert("X"))
        assertEquals(listOf("X","same","C","D","E","radio-1","radio-2"), upcoming())
    }

    @Test fun removalAndReorderRespectTheVisibleBlockAndExplicitOverrides() {
        insert("A","B","C")
        queue.removeAt(3)
        queue.add(2, queue.removeAt(3))
        assertEquals(3, insert("D"))
        assertEquals(listOf("C","A","D","radio-1","radio-2"), upcoming())
        queue.add(queue.removeAt(4)) // deliberate move past ordinary rows
        assertEquals(3, insert("E"))
        assertEquals(listOf("C","A","E","radio-1","radio-2","D"), upcoming())
        queue.subList(2, queue.size).clear()
        assertEquals(1, insert("F"))
        assertEquals(listOf("F"), upcoming())
    }

    @Test fun waveRefillAndHistoryTrimKeepRequestsButAReplacementQueueStartsFresh() {
        insert("A", "B")
        queue.addAll(listOf(Row("more-1"), Row("more-2")))
        queue.removeAt(0)
        current--
        assertEquals(3, insert("C"))
        assertEquals(listOf("A","B","C","radio-1","radio-2","more-1","more-2"), upcoming())
        queue.clear()
        queue.addAll(listOf(Row("now"), Row("A"), Row("B")))
        assertEquals(1, insert("C"))
        assertEquals(listOf("C","A","B"), upcoming())
    }

    @Test fun recreationPersistsOnlyOutstandingInsertionsAndRepeatAllStartsClean() {
        insert("A","B")
        current++
        order.reconcile(current, queue.map { it.token })
        for (i in queue.indices) queue[i] = queue[i].copy(token = order.stored(queue[i].token))
        order = PlayNextOrder()
        assertEquals("", queue[current].token)
        assertEquals(2, insert("C"))
        assertEquals(listOf("B","C","radio-1","radio-2"), upcoming())
        current = queue.lastIndex
        order.reconcile(current, queue.map { it.token })
        current = 1
        assertEquals(1, insert("X"))
        assertEquals(listOf("X","A","B","C","radio-1","radio-2"), upcoming())
    }

    @Test fun shufflePinsOnlyThePendingRangeAfterTheActualPlayingIndex() {
        val initial = intArrayOf(4, 5, 0, 3, 1, 6, 2)
        val pinned = requireNotNull(pinNextInShuffle(initial, 1, 5))
        assertArrayEquals(intArrayOf(5, 0, 1, 2, 3, 4, 6), pinned)
        assertNull(pinNextInShuffle(pinned, 1, 5))
        assertNull(pinNextInShuffle(pinned, 2, 5))
        assertNull(pinNextInShuffle(initial, 1, 2))
        assertNull(pinNextInShuffle(intArrayOf(), -1, 0))
        assertArrayEquals(intArrayOf(2, 0, 1), pinNextInShuffle(intArrayOf(1, 2, 0), 0, 2))
    }

    @Test fun shufflePreservesEveryOtherPositionAcrossDifferentQueueSizes() {
        val random = kotlin.random.Random(44)
        for (size in 2..70) {
            val before = (0 until size).shuffled(random)
            val at = random.nextInt(size - 1)
            val end = random.nextInt(at + 2, size + 1)
            val after = pinNextInShuffle(before.toIntArray(), at, end)?.toList() ?: before
            val block = at + 1 until end
            assertEquals(before.filterNot { it in block }, after.filterNot { it in block })
            assertEquals(block.toList(), after.drop(after.indexOf(at) + 1).take(block.count()))
        }
    }
}
