package music.tune.android

/** A token identifies one insertion, never a recording. Adjacent marked rows form
 * the FIFO. A normal row (including "append") is always a boundary. */
internal class PlayNextOrder {
    // Both the in-app controller and playback service use the process main looper.
    private val consumed = HashSet<String>()

    fun insertionIndex(current: Int, size: Int, tokenAt: (Int) -> String?): Int {
        var index = (current + 1).coerceIn(0, size)
        while (index < size) {
            val token = tokenAt(index)
            if (token.isNullOrEmpty() || token in consumed) break
            index++
        }
        return index
    }

    /** Reconcile with the actual playlist, not an incremented cursor. Removal, moving
     * items across the playhead and switching playlists cannot leave phantom slots. */
    fun reconcile(current: Int, tokens: List<String?>) {
        val live = HashSet<String>()
        tokens.forEachIndexed { i, token ->
            if (!token.isNullOrEmpty()) {
                live.add(token)
                if (i <= current) consumed.add(token)
            }
        }
        consumed.retainAll(live)
    }

    // Empty means a former manual insertion. Keep its origin for station continuation,
    // but never re-queue it on restore, Previous, or a repeat-all loop.
    fun stored(token: String?): String? = if (token != null && token in consumed) "" else token
}

/** Pin only the requested block in Media3's shuffle permutation. Existing shuffled
 * history and the remainder keep their relative order. Null avoids a timeline loop. */
internal fun pinNextInShuffle(order: IntArray, current: Int, end: Int): IntArray? {
    if (current !in order.indices || end !in (current + 2)..order.size) return null
    val slot = order.indexOf(current)
    if (slot < 0) return null
    val block = current + 1 until end
    if (block.all { order.getOrNull(slot + it - current) == it }) return null
    val result = IntArray(order.size)
    var cursor = 0
    for (index in order) {
        if (index in block) continue
        result[cursor++] = index
        if (index == current) for (pinned in block) result[cursor++] = pinned
    }
    return result
}
