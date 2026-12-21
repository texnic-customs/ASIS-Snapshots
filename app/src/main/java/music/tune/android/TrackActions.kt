package music.tune.android

import android.content.SharedPreferences

/** The history is per account and never contains titles, catalogue IDs or file paths. */
internal enum class TrackAction(val base: Int) {
    RADIO(60), ALBUM(58), DOWNLOAD(56), NEXT(54), LAST(52), REPORT(50),
    FILE(44), PLAYLIST(42), SHARE(40), LOSSLESS(38), ARTIST(36), VERSION(34),
    OTHER(26), RECORDING(28), LOCAL(24), CLOUD(25), LYRICS(20), SOURCE(18),
    LIKE(10), DISLIKE(8), DEVICES(6), ADMIN(1), REMOVE(0);

    // Keep adaptive ordering inside each group. Repeated downloads should
    // never push playback controls or album links out of the first group.
    val group: Int get() = when (this) {
        RADIO, NEXT, LAST, PLAYLIST, SHARE, LIKE, DISLIKE, VERSION -> 0
        ALBUM, ARTIST -> 1
        LOCAL, CLOUD, DOWNLOAD, FILE, LOSSLESS -> 3
        ADMIN -> 4
        REMOVE -> 5
        else -> 2
    }

    fun score(history: List<String>): Int {
        if (this == REMOVE) return Int.MIN_VALUE
        val hits = history.count { it == name }
        return base + minOf(hits, 2) * 5 + (hits - 2).coerceIn(0, 10) * 4
    }

    fun remember(history: List<String>) = (listOf(name) + history.take(39)).joinToString(",")
}

internal fun rankTrackActions(prefs: SharedPreferences, uid: String?, actions: List<MenuAction>): List<MenuAction> {
    val key = uid?.let { "track.actions.1." + digest(it) }
    fun history() = key?.let { prefs.getString(it, "") }?.takeIf { it.isNotEmpty() }?.split(',').orEmpty()
    val recent = history()
    val scores = TrackAction.entries.associateWith { it.score(recent) }
    return actions.sortedWith(compareBy<MenuAction> { if (it.destructive) TrackAction.REMOVE.group else it.usage.group }
        .thenByDescending { scores.getValue(if (it.destructive) TrackAction.REMOVE else it.usage) })
        .map { row ->
            if (key == null || row.destructive || row.usage == TrackAction.OTHER) row
            else row.copy(run = {
                prefs.edit().putString(key, row.usage.remember(history())).apply()
                row.run()
            })
        }
}
