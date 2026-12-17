package music.tune.android

/** Materialize only the next few valid recommendations from a watch MediaController. */
internal fun WaveReturn.leaveWatchQueue(source: PlayContext, now: Long, upcoming: Sequence<Track>) {
    leave(source, now) {
        upcoming.filter { it.id.isNotBlank() }.distinctBy { it.id }.take(WaveReturn.LIMIT).toList()
    }
}
