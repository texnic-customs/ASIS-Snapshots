package music.tune.android

import androidx.media3.common.Player

/** Continue only an album queue at its actual playback boundary (including shuffle).
 * A track in a playlist, search or radio can reference the same album. */
internal object AlbumContinuation {
    private val albumId = Regex("[1-9][0-9]{0,17}")

    fun seed(
        source: PlayContext, hasNext: Boolean, repeatMode: Int, manual: Boolean,
        offline: Boolean, sleeping: Boolean, podcast: Boolean,
    ): String? {
        if (hasNext || offline || sleeping || podcast || source.kind != "album" || source.wave != null) return null
        if (repeatMode != Player.REPEAT_MODE_OFF && !(manual && repeatMode == Player.REPEAT_MODE_ONE)) return null
        return source.item?.takeIf(albumId::matches)?.let { "album:$it" }
    }

    data class Ready(val source: PlayContext, val tracks: List<Track>)

    suspend fun prepare(
        seed: String, name: String, lastId: String, current: () -> Boolean,
        start: suspend (String) -> Wave, more: suspend (Wave) -> List<Track>, allowed: (Track) -> Boolean,
    ): Ready? {
        if (!current()) return null
        val wave = start(seed)
        if (!current()) return null
        fun songs(items: List<Track>) = items.filter { it.id != lastId && !it.isPodcastEpisode && allowed(it) }.distinctBy { it.id }
        val tracks = songs(wave.tracks).ifEmpty { songs(more(wave)) }
        if (!current()) return null
        if (tracks.isEmpty()) throw MusicError("Волна по альбому пока не предложила новых треков")
        val title = if (name.isBlank()) "Волна по альбому" else "Волна по альбому «$name»"
        return Ready(PlayContext("radio", seed, title, wave.session), tracks)
    }
}
