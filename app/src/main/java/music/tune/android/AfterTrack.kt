package music.tune.android

/** One outstanding station per queue entry. All decisions run on the player thread. */
internal class AfterTrack(private val seed: String) {
    companion object {
        fun fromSearch(source: PlayContext, track: Track): Boolean =
            source.kind == "search" && !track.isPodcastEpisode && track.publicLink() != null
    }

    enum class Action { KEEP, NEXT, PLAY_NEXT, RESUME }
    var loading = true
        private set
    private var next = false
    private var atEnd = false

    fun requestNext(): Boolean {
        if (loading) next = true
        return loading
    }

    fun ended() { if (loading) atEnd = true }
    fun repositioned() { atEnd = false; next = false }
    fun recommendations(tracks: List<Track>) = tracks.filterNot { it.id == seed }.distinctBy { it.id }

    fun finish(success: Boolean): Action {
        if (!loading) return Action.KEEP
        loading = false
        return when {
            atEnd && success -> Action.PLAY_NEXT
            atEnd -> Action.RESUME
            next && success -> Action.NEXT
            else -> Action.KEEP
        }
    }
}
