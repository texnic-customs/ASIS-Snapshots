package music.tune.android

import android.net.Uri
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.session.MediaConstants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** One catalogue per signed-in session. Only the player callback owns playback state. */
@androidx.media3.common.util.UnstableApi
internal class AutoLibrary(
    private val store: MusicStore, private val uid: String?, private val current: () -> Track?
) {
    private val searches = linkedMapOf<String, List<Track>>()
    private val cards = mutableMapOf<String, Card>()
    private fun playlists() = AutoMenu.playlists(store.ownPlaylists.value, store.savedPlaylists.value)

    private fun item(id: String, title: String, icon: Uri, folder: Boolean = false, subtitle: String? = null,
                     group: String? = null, grid: Boolean = true, explicit: Boolean = false, local: Boolean = false): MediaItem {
        val style = Bundle().apply {
            putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_SINGLE_ITEM, if (grid)
                MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM else MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM)
            if (group != null) putString(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE, group)
            if (explicit) putLong(MediaConstants.EXTRAS_KEY_IS_EXPLICIT, MediaConstants.EXTRAS_VALUE_ATTRIBUTE_PRESENT)
            if (local) putLong(MediaConstants.EXTRAS_KEY_DOWNLOAD_STATUS, MediaConstants.EXTRAS_VALUE_STATUS_DOWNLOADED)
        }
        val type = when {
            folder -> MediaMetadata.MEDIA_TYPE_FOLDER_MIXED
            id == AutoMenu.WAVE -> MediaMetadata.MEDIA_TYPE_RADIO_STATION
            else -> MediaMetadata.MEDIA_TYPE_MUSIC
        }
        return MediaItem.Builder().setMediaId(id).setMediaMetadata(MediaMetadata.Builder()
            .setTitle(title).setArtist(subtitle).setSubtitle(subtitle).setIsBrowsable(folder).setIsPlayable(!folder)
            .setMediaType(type).setExtras(style).setArtworkUri(icon).build()).build()
    }

    fun root(id: String) = item(id, store.context.getString(R.string.app_name), mediaIcon("asis_mark"), true)

    private fun entry(e: AutoMenu.Entry, group: String? = null): MediaItem {
        val playing = if (e.id == AutoMenu.RESUME) current() else null
        val subtitle = when (e.id) {
            AutoMenu.RESUME -> playing?.title
            AutoMenu.WAVE -> if (store.offline) "На устройстве" else "Для вас"
            AutoMenu.RANDOM_LIKES -> "Из коллекции"
            AutoMenu.RANDOM_LOCAL -> "Без интернета"
            else -> null
        }
        return item(e.id, e.title, AutoArt.uri(uid, watchLocalArtwork(playing), e.icon), e.folder, subtitle, group)
    }

    private fun cardId(card: Card) = when (card.kind) {
        Kind.ALBUM -> "tune:album:${card.id}"
        Kind.ARTIST -> "tune:artist:${card.id}"
        else -> AutoMenu.playlistId(card)
    }

    private fun cardItem(card: Card, group: String? = null): MediaItem {
        val icon = if (card.kind == Kind.ARTIST) "auto_artist" else "auto_album"
        return item(cardId(card), card.title, AutoArt.uri(uid, WatchArtwork(card.cover), icon), true,
            card.subtitle.takeIf { it.isNotBlank() }, group)
    }

    private fun song(parent: String, track: Track, group: String? = null) =
        item("$parent/${track.id}", track.title, AutoArt.uri(uid, watchLocalArtwork(track), "auto_album"),
            subtitle = track.artistText, group = group, grid = false, explicit = track.explicit,
            local = parent == AutoMenu.FILES || parent == AutoMenu.DOWNLOADS || parent == AutoMenu.PERSONAL)

    private suspend fun collection(kind: Kind): List<Card> {
        val result = store.collection(kind).distinctBy(::cardId)
        cards.entries.removeAll { it.value.kind == kind }
        result.associateByTo(cards, ::cardId)
        return result
    }

    private suspend fun card(id: String): Card? = when {
        id.startsWith("tune:playlist:") -> playlists().firstOrNull { cardId(it.first) == id }?.first
        id.startsWith("tune:album:") -> cards[id] ?: collection(Kind.ALBUM).find { cardId(it) == id }
        id.startsWith("tune:artist:") -> cards[id] ?: collection(Kind.ARTIST).find { cardId(it) == id }
        else -> null
    }

    suspend fun find(id: String): MediaItem? {
        if (id == AutoMenu.ROOT || id == AutoMenu.COMPACT) return root(id)
        if (uid == null) return null
        if (id == AutoMenu.COMPACT_HOME) return entry(AutoMenu.compactHome)
        AutoMenu.entries[id]?.let { return entry(it) }
        if ('/' !in id) return card(id)?.let { cardItem(it) }
        val parent = id.substringBefore('/')
        return tracks(parent).first.find { it.id == id.substringAfter('/') }?.let { song(parent, it) }
    }

    private suspend fun home(compact: Boolean): List<MediaItem> {
        val local = withContext(Dispatchers.IO) {
            store.files.downloaded().isNotEmpty() || store.personal.all().any(store::canPlay)
        }
        val shortcuts = AutoMenu.shortcuts(current() != null, store.likes.value.isNotEmpty(), store.offline, local)
        val recent = tracks(AutoMenu.RECENT).first
        return buildList {
            for (id in shortcuts) add(entry(AutoMenu.entries.getValue(id), "Быстрый старт"))
            if (compact) for (tab in AutoMenu.tabs.drop(1)) add(entry(tab, "Библиотека"))
            for (track in recent.take(5)) add(song(AutoMenu.RECENT, track, "Недавно слушали"))
        }
    }

    suspend fun children(parent: String, page: Int, size: Int): List<MediaItem> {
        val folders = when (parent) {
            AutoMenu.ROOT -> AutoMenu.tabs
            AutoMenu.COMPACT -> listOf(AutoMenu.compactHome)
            AutoMenu.COLLECTION -> AutoMenu.collection
            else -> null
        }
        if (folders != null) return folders.mediaPage(page, size).map { entry(it) }
        when (parent) {
            AutoMenu.HOME, AutoMenu.COMPACT_HOME -> return home(parent == AutoMenu.COMPACT_HOME).mediaPage(page, size)
            AutoMenu.PLAYLISTS -> return playlists().mediaPage(page, size).map { (c, group) -> cardItem(c, group) }
            AutoMenu.ALBUMS, AutoMenu.ARTISTS -> {
                val kind = if (parent == AutoMenu.ALBUMS) Kind.ALBUM else Kind.ARTIST
                return collection(kind).mediaPage(page, size).map { cardItem(it) }
            }
        }
        val songs = tracks(parent).first
        if (parent != AutoMenu.FILES) return songs.mediaPage(page, size).map { song(parent, it) }
        val top = buildList {
            if (songs.isNotEmpty()) add(entry(AutoMenu.entries.getValue(AutoMenu.RANDOM_LOCAL), "На устройстве"))
            for (e in AutoMenu.local) add(entry(e, "На устройстве"))
        }
        val merged = object : AbstractList<MediaItem>() {
            override val size = top.size + songs.size
            override fun get(index: Int) = top.getOrNull(index) ?: song(parent, songs[index - top.size], "Все треки")
        }
        return merged.mediaPage(page, size).toList()
    }

    fun invalidateSearch() = searches.clear()

    suspend fun search(query: String): List<MediaItem> {
        if (uid == null) return emptyList()
        val action = AutoMenu.voice(query)
        if (action == AutoMenu.RESUME && current() == null) return emptyList()
        if (action != null && !AutoMenu.entries.getValue(action).folder)
            return listOf(entry(AutoMenu.entries.getValue(action)))
        if (action != null) return tracks(action).first.map { song(action, it) }
        val key = "tune:search:" + digest(query.trim().take(256))
        val found = searches[key] ?: store.mediaSearch(query).also {
            if (searches.size >= 5) searches.remove(searches.keys.first())
            searches[key] = it
        }
        return found.map { song(key, it) }
    }

    suspend fun tracks(id: String): Pair<List<Track>, PlayContext> {
        if (uid == null || uid != store.profile.value?.uid) throw MusicError("Войдите через Яндекс")
        val (list, source) = when (id) {
            AutoMenu.LIKES, AutoMenu.RANDOM_LIKES -> store.likedTracks() to PlayContext("playlist", "$uid:3", "Мне нравится")
            AutoMenu.RECENT -> {
                val recent = store.listening.recentTracks(uid)
                (if (recent.isEmpty()) store.cachedHome().recent else recent) to PlayContext(name = "Недавние")
            }
            AutoMenu.FILES, AutoMenu.DOWNLOADS, AutoMenu.PERSONAL, AutoMenu.RANDOM_LOCAL -> withContext(Dispatchers.IO) {
                val songs = when (id) {
                    AutoMenu.DOWNLOADS -> store.files.downloaded()
                    AutoMenu.PERSONAL -> store.personal.all()
                    else -> (store.files.downloaded() + store.personal.all()).distinctBy { it.id }
                }
                songs to PlayContext(name = AutoMenu.entries.getValue(id).title)
            }
            else -> if (id.startsWith("tune:search:")) searches[id].orEmpty() to PlayContext("search", null, "Поиск")
            else {
                val card = card(id) ?: throw MusicError("Раздел недоступен")
                val page = store.details(card)
                val context = when (card.kind) {
                    Kind.ALBUM -> PlayContext("album", card.id, page.card.title)
                    Kind.ARTIST -> PlayContext("artist", card.id, page.card.title)
                    else -> PlayContext("playlist", "${card.owner}:${card.id}", page.card.title)
                }
                page.tracks to context
            }
        }
        return withContext(Dispatchers.IO) {
            val restrictToDevice = store.offline && id !in setOf(AutoMenu.FILES, AutoMenu.DOWNLOADS, AutoMenu.PERSONAL, AutoMenu.RANDOM_LOCAL)
            val personal = if (restrictToDevice) store.personal.all().mapTo(hashSetOf()) { it.id } else emptySet()
            val playable = list.filter { store.canPlay(it) && (!restrictToDevice || it.id in personal ||
                store.files.has(it) || store.files.hasReplacement(it)) }
            (if (id == AutoMenu.RANDOM_LIKES || id == AutoMenu.RANDOM_LOCAL) playable.shuffled() else playable) to source
        }
    }
}
