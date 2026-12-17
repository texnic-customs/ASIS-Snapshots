package music.tune.android

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import org.json.JSONArray
import org.json.JSONObject

internal const val WIDGET_SHORTCUT = "music.tune.android.WIDGET_SHORTCUT"

/** Only opaque identifiers leave ASIS. An old launcher intent cannot pass in a URL or another account's data. */
internal object WidgetShelf {
    fun token(uid: String, card: Card) = digest(uid + "|" + card.key + "|" + card.seeds.joinToString(","))

    fun current(track: Track, source: PlayContext): Card? {
        if (OpenAudio.temporary(track.id)) return null
        if (source.kind == "playlist") {
            val item = source.item.orEmpty()
            val owner = item.substringBefore(':', "")
            val id = item.substringAfter(':', "")
            if (owner.isNotBlank() && id.isNotBlank() && source.name.isNotBlank()) {
                return Card(Kind.PLAYLIST, id, source.name, owner = owner, cover = track.cover ?: track.album?.cover)
            }
        }
        val album = track.album?.takeIf { it.kind == Kind.ALBUM && it.id.isNotBlank() && it.title.isNotBlank() }
        return if (album != null && album.cover == null) album.copy(cover = track.cover) else album
    }

    fun merge(first: Card, old: List<Card>) = (listOf(first) + old).distinctBy { it.key }.take(3)
    private fun history(uid: String) = "widget.recent:" + digest(uid)

    fun recents(store: MusicStore, uid: String): List<Card> {
        val raw = store.preferences.getString(history(uid), null) ?: return emptyList()
        return optional {
            JSONArray(raw).objects().mapNotNull { Card.fromCache(it) }
                .filter { it.kind == Kind.ALBUM || it.kind == Kind.PLAYLIST }.take(3)
        }.orEmpty()
    }

    fun record(store: MusicStore, uid: String, card: Card) {
        val old = recents(store, uid)
        if (old.firstOrNull()?.key == card.key) return
        val data = JSONArray(merge(card, old).map { it.cached() })
        store.preferences.edit().putString(history(uid), data.toString()).apply()
    }

    private fun pinKey(uid: String, slot: Int) = "widget.wave:" + digest(uid) + ":" + slot

    fun pin(store: MusicStore, uid: String, slot: Int): Card? {
        val raw = store.preferences.getString(pinKey(uid, slot), null) ?: return null
        return optional { Card.fromCache(JSONObject(raw)) }?.takeIf { it.kind == Kind.WAVE }
    }

    fun waves(cards: List<Card>): List<Card> {
        val choices = cards.filter { (it.kind == Kind.WAVE || it.kind == Kind.ARTIST) &&
            !isHomeReturn(it.title) && it.title.isNotBlank() && it.id.isNotBlank() }.map {
            it.copy(kind = Kind.WAVE, seeds = it.stationSeeds())
        }
        val moods = listOf("calm" to "Спокойное", "active" to "Бодрое", "fun" to "Весёлое", "sad" to "Грустное")
        return (choices + moods.map { (mood, title) ->
            val seed = "settingMoodEnergy:" + mood
            Card(Kind.WAVE, seed, title, seeds = listOf(HOME_SEED, seed))
        }).distinctBy { it.title.trim().lowercase() }
    }

    @OptIn(UnstableApi::class)
    fun handle(activity: MainActivity, target: String?, home: HomePage?, history: () -> Unit, open: (Card) -> Unit) {
        val store = activity.store
        val uid = store.profile.value?.uid ?: return
        val pins = List(2) { pin(store, uid, it) }
        fun pick(slot: Int) {
            val cards = waves(store.waveExtras.wheel.value.mapNotNull { it.card } +
                home?.personal.orEmpty().flatMap { it.cards })
            val old = pins[slot]
            val labels = cards.map { it.title } + if (old != null) listOf("Открепить") else emptyList()
            activity.choose("Подборка " + (slot + 1), labels, cards.indexOfFirst { it.title == old?.title }) { index ->
                if (store.profile.value?.uid == uid && index in labels.indices) {
                    val data = cards.getOrNull(index)?.cached()?.toString()
                    store.preferences.edit().putString(pinKey(uid, slot), data).apply()
                    NowPlayingWidget.refresh(activity)
                }
            }
        }
        when (target) {
            "history" -> history()
            "edit" -> activity.choose("Подборки на виджете", pins.mapIndexed { i, c ->
                (i + 1).toString() + ". " + (c?.title ?: "Закрепить")
            }) { pick(it) }
            "pin0" -> pick(0)
            "pin1" -> pick(1)
            else -> (pins.filterNotNull() + recents(store, uid)).find { token(uid, it) == target }?.let(open)
        }
    }
}
