package music.tune.android

/** Media IDs survive a car reconnect. Keep the original tune: paths addressable. */
internal object AutoMenu {
    const val ROOT = "tune:root"
    const val COMPACT = "tune:compact"
    const val COMPACT_HOME = "tune:compact-home"
    const val HOME = "tune:home"
    const val COLLECTION = "tune:collection"
    const val PLAYLISTS = "tune:playlists"
    const val FILES = "tune:files"
    const val LIKES = "tune:likes"
    const val RECENT = "tune:recent"
    const val DOWNLOADS = "tune:downloads"
    const val PERSONAL = "tune:personal"
    const val ALBUMS = "tune:albums"
    const val ARTISTS = "tune:artists"
    const val WAVE = "tune:wave"
    const val RESUME = "tune:resume"
    const val RANDOM_LIKES = "tune:random-likes"
    const val RANDOM_LOCAL = "tune:random-local"

    data class Entry(val id: String, val title: String, val icon: String, val folder: Boolean = true)
    val tabs = listOf(
        Entry(HOME,"Главная","media_home"),
        Entry(COLLECTION,"Коллекция","media_library"),
        Entry(PLAYLISTS,"Плейлисты","media_lists"),
        Entry(FILES,"Офлайн","media_files")
    )
    val compactHome = tabs.first().copy(id = COMPACT_HOME)
    val collection = listOf(
        Entry(LIKES,"Мне нравится","auto_likes"),
        Entry(RECENT,"Недавние","auto_recent"),
        Entry(ALBUMS,"Альбомы","auto_album"),
        Entry(ARTISTS,"Исполнители","auto_artist")
    )
    val local = listOf(
        Entry(DOWNLOADS,"Загрузки","auto_download"),
        Entry(PERSONAL,"Мои записи","auto_personal")
    )
    val actions = listOf(
        Entry(WAVE,"Моя волна","auto_wave",false),
        Entry(RESUME,"Продолжить","auto_resume",false),
        Entry(RANDOM_LIKES,"Микс любимых","auto_likes",false),
        Entry(RANDOM_LOCAL,"Микс офлайн","auto_shuffle",false)
    )
    val entries = (tabs + collection + local + actions).associateBy { it.id }

    fun root(limit: Int) = if (limit in 1..3) COMPACT else ROOT
    fun shortcuts(resume: Boolean, liked: Boolean, offline: Boolean, local: Boolean) = buildList {
        if (resume) add(RESUME)
        if (!offline || local) add(WAVE)
        if (liked && !offline) add(RANDOM_LIKES)
        if (local) add(RANDOM_LOCAL)
    }

    /** Match whole requests only so songs containing words like «любимые» stay searchable. */
    fun voice(query: String): String? {
        val phrase = query.trim().lowercase().replace('ё','е').replace(Regex("\\s+")," ")
            .removePrefix("включи ").removePrefix("поставь ")
        return when {
            mediaWaveRequest(query) || phrase in setOf("мою волну","моя волна") -> WAVE
            phrase in setOf("любимые треки","мои любимые треки","плейлист мне нравится","мои треки") -> LIKES
            phrase in setOf("перемешай любимые","перемешай мои треки","любимые вперемешку") -> RANDOM_LIKES
            phrase in setOf("скачанные треки","скачанную музыку","загрузки") -> DOWNLOADS
            phrase == "музыку офлайн" -> FILES
            phrase in setOf("мои записи","личные записи") -> PERSONAL
            phrase in setOf("недавние треки","недавно слушал") -> RECENT
            phrase in setOf("продолжи воспроизведение","продолжить воспроизведение") -> RESUME
            else -> null
        }
    }

    fun playlistId(card: Card) = "tune:playlist:${card.owner}:${card.id}"
    fun playlists(own: List<Card>, saved: List<Card>): List<Pair<Card,String>> {
        val seen = hashSetOf<String>()
        return buildList {
            for (card in own) if (seen.add(playlistId(card))) add(card to "Мои плейлисты")
            for (card in saved) if (seen.add(playlistId(card))) add(card to "Сохранённые")
        }
    }
}
