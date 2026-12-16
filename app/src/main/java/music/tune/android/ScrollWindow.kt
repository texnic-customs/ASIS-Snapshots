package music.tune.android

/** First item in a laid-out linear list whose trailing edge crosses the viewport. */
internal inline fun firstVisibleIndex(count: Int, start: Int, trailing: (Int) -> Int): Int {
    var low = 0
    var high = count
    while (low < high) {
        val mid = low + (high - low) / 2
        if (trailing(mid) <= start) low = mid + 1 else high = mid
    }
    return low
}
