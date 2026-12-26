package music.tune.android

internal data class WatchEngineState(
    val ready: Boolean = false,
    val signedIn: Boolean = false,
    val busy: Boolean = false,
    val playing: Boolean = false,
    val buffering: Boolean = false,
    val track: Track? = null,
    val source: String = "",
    val liked: Boolean = false,
    val disliked: Boolean = false,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val economy: Boolean = true,
)

/** Bound lists at the edge of the player. A watch doesn't need a full library in its session. */
internal object WatchEnginePolicy {
    const val TRACK_LIMIT = 40
    const val LIST_LIMIT = 32
    const val STATION = "user:onyourwave"
    const val WAVE = "Моя волна"

    fun quality(economy: Boolean) = if (economy) "lq" else "nq"

    fun releaseController(visible: Boolean, requested: Boolean, playing: Boolean, ended: Boolean) =
        !visible && !requested && (!playing || ended)

    fun tileDelay(phone: Boolean, playing: Boolean) = when {
        !playing -> 12_000L
        phone -> 8_000L
        else -> 6_000L
    }

    fun lyricsDelay(playing: Boolean, live: Boolean, nextLineMs: Long?) = when {
        !playing -> 1000L
        live -> 90L
        nextLineMs == null -> 500L
        // Keep the 200 ms visual lead used by visualLine().
        else -> (nextLineMs - 200L).coerceIn(90L, 500L)
    }

    // At most one animation frame per interval. Respect the system's disabled setting.
    fun ringDelay(system: Long) = when {
        system <= 0L -> 0L
        system >= 48L -> maxOf(75L, system)
        else -> maxOf(48L, system)
    }

    private fun usable(track: Track, allowed: (Track) -> Boolean) = track.id.isNotBlank() && allowed(track)

    fun playable(tracks: List<Track>, allowed: (Track) -> Boolean) = tracks.asSequence()
        .filter { usable(it, allowed) }.distinctBy { it.id }.take(TRACK_LIMIT).toList()

    fun playlists(mine: List<Card>, saved: List<Card>): List<Card> {
        // Keep liked playlists discoverable even if the user has many playlists of their own.
        val seen = hashSetOf<String>()
        val result = mutableListOf<Card>()
        for (i in 0 until maxOf(mine.size, saved.size)) {
            for (list in listOf(mine, saved)) {
                val card = list.getOrNull(i) ?: continue
                if (card.kind == Kind.PLAYLIST && !card.owner.isNullOrBlank() && card.id.isNotBlank() &&
                    seen.add(card.key)) result.add(card)
                if (result.size >= LIST_LIMIT) return result
            }
        }
        return result
    }

    /** Keep the selected song when a preceding item becomes unavailable or the input is large. */
    fun queue(tracks: List<Track>, index: Int, allowed: (Track) -> Boolean): Pair<List<Track>, Int>? {
        val selected = tracks.getOrNull(index) ?: return null
        if (!usable(selected, allowed)) return null
        val first = (index - TRACK_LIMIT / 4).coerceIn(0, (tracks.size - TRACK_LIMIT).coerceAtLeast(0))
        val head = tracks.subList(first, index).filter { usable(it, allowed) }
        val tail = tracks.subList(index + 1, (first + TRACK_LIMIT).coerceAtMost(tracks.size)).filter { usable(it, allowed) }
        return (head + selected + tail) to head.size
    }

    fun duration(playerMs: Long, metadataMs: Long) =
        playerMs.takeIf { it > 0 } ?: metadataMs.coerceAtLeast(0L)

    fun position(ms: Long, duration: Long) =
        ms.coerceIn(0L, duration.takeIf { it > 0 } ?: Long.MAX_VALUE)

    fun error(cause: Throwable): String = when {
        cause is MusicError && cause.status == 401 -> "Повторите вход с телефона"
        cause is MusicError && cause.status == 429 -> "Повторите чуть позже"
        cause is MusicError && cause.status == 403 -> "Проверьте доступ к записи"
        cause is MusicError && cause.status == 404 -> "Запись не найдена"
        cause is MusicError && cause.status in 500..599 -> "Сервис временно недоступен"
        cause is java.io.IOException -> "Проверьте сеть часов"
        else -> "Не удалось выполнить действие"
    }
}
