package music.tune.android

// Before the new queue is installed, READY/playing belongs to the old track.
internal enum class HomeReturnPhase {
    IDLE, REQUESTING, BUFFERING;
    enum class Event { WAIT, READY, FAILED, SUPERSEDED }
    fun audioEvent(trackChanged: Boolean, ready: Boolean, failed: Boolean) = when {
        this == REQUESTING && trackChanged -> Event.SUPERSEDED
        this != BUFFERING -> Event.WAIT
        failed -> Event.FAILED
        ready -> Event.READY
        else -> Event.WAIT
    }
}

/** Only a recently interrupted home session can supply a ready-to-play queue.
 * Store metadata in memory only. The media service resolves quality and audio again. */
internal class WaveReturn {
    data class Key(val uid: String, val seeds: Set<String>, val tuning: String?,
                   val route: String?, val group: Boolean, val hidden: Set<String>,
                   val personal: Boolean, val restored: Boolean, val uploads: Boolean,
                   val catalog: String, val format: String = "any",
                   val pure: Boolean = false, val dj: Boolean = false, val blend: WaveBlend? = null)
    private data class Tail(val key: Key, val at: Long, val wave: Wave)
    private var tail: Tail? = null
    private var active: Pair<String, Key>? = null

    fun clear() {
        tail = null
        active = null
    }

    fun started(session: String, key: Key) {
        clear()
        if (session.isNotBlank() && key.uid.isNotBlank()) active = session to key
    }

    fun leave(source: PlayContext, now: Long, upcoming: () -> List<Track>) {
        val (session, key) = active ?: return
        active = null
        if (source.kind != "radio" || source.item != HOME_SEED || source.wave != session) return
        // The private library can be edited independently during a detour.
        // Never keep a local file, one-shot URI, personal upload or private cover.
        val tracks = upcoming().asSequence().filter { track ->
            track.id.isNotBlank() && !track.unavailable && !track.isPodcastEpisode &&
                !PersonalSongs.personalId(track.id) && !track.uploaded &&
                track.album?.id?.let(PersonalSongs::privateAlbum) != true &&
                track.artists.none { PersonalSongs.privateArtist(it.id) } &&
                (key.restored || !(track.catalog || AlternateVersions.isSyntheticTrackId(track.id)))
        }.distinctBy { it.id }.take(LIMIT).toList()
        if (tracks.isNotEmpty()) tail = Tail(key, now, Wave(session, tracks))
    }

    /** A search or playlist can play several songs before the user returns.
     * Remove only those that actually became current, without extending expiry. */
    fun played(id: String) {
        val snapshot = tail ?: return
        if (snapshot.wave.tracks.none { it.id == id }) return
        val rest = snapshot.wave.tracks.filterNot { it.id == id }
        tail = if (rest.isEmpty()) null else snapshot.copy(wave = snapshot.wave.copy(tracks = rest))
    }

    fun take(key: Key, now: Long, current: String?, allowed: (Track) -> Boolean): Wave? {
        val snapshot = tail ?: return null
        tail = null
        if (snapshot.key != key || now - snapshot.at !in 0L until MAX_AGE) return null
        val ready = snapshot.wave.tracks.filter { it.id != current && it.id !in key.hidden && allowed(it) }
        return if (ready.isEmpty()) null else snapshot.wave.copy(tracks = ready)
    }

    companion object {
        const val LIMIT = 8
        const val MAX_AGE = 5 * 60_000L
    }
}

internal fun MusicStore.waveReturnKey(uid: String): WaveReturn.Key {
    val route = tasteRoute(uid)
    fun option(key: String) = preferences.getStringSet(key, emptySet()).orEmpty().toSet()
    return WaveReturn.Key(uid, option("waveSettings"), preferences.getString("tuning:" + digest(uid), null)?.let(::digest),
        route, route != null && preferences.getBoolean(route + ":company", false),
        if (route != null) option(route + ":skip") else emptySet(),
        preferences.getBoolean("personalWave", true), preferences.getBoolean("restoredInWave", true),
        preferences.getBoolean("uploadsInWave", false), versions.catalogSignature(),
        waveFormatMode, preferences.getBoolean("pureAudio", false), djEnabled(preferences), WaveMoodPrefs.get(preferences))
}
