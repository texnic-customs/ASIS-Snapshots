package music.tune.android

import org.json.JSONArray
import org.json.JSONObject

/** A playlist number is unique only within its owner's library. */
internal data class PlaylistCollection(val mine: List<Card>, val liked: List<Card>) {
    companion object {
        fun split(uid: String, library: List<Card>, likes: List<Card>): PlaylistCollection {
            val mine = linkedMapOf<String, Card>()
            val liked = linkedMapOf<String, Card>()
            fun insert(card: Card, fromLibrary: Boolean) {
                if (card.kind != Kind.PLAYLIST || card.owner.isNullOrBlank() ||
                    card.owner == AlternateVersions.CATALOG_OWNER || TuneSync.isSyncPlaylist(card.title)) return
                if (card.owner == uid) {
                    if (fromLibrary) mine.putIfAbsent(card.key, card)
                } else liked.putIfAbsent(card.key, card)
            }
            // Preserve like order and prefer the fresh metadata from the likes endpoint.
            likes.forEach { insert(it, false) }
            library.forEach { insert(it, true) }
            return PlaylistCollection(mine.values.toList(), liked.values.toList())
        }
    }
}

internal fun Any.playlistItems(): List<JSONObject> = when (this) {
    is JSONArray -> this
    is JSONObject -> optJSONArray("playlists") ?: optJSONArray("items") ?: optJSONArray("likes")
    else -> null
}?.objects() ?: throw MusicError("Не удалось прочитать список плейлистов")

/** The outer uid of a like can belong to the listener. Prefer the actual playlist owner. */
internal fun JSONObject.playlistOwner(): String? =
    optJSONObject("owner")?.text("uid") ?: text("ownerUid") ?: text("owner-uid") ?: text("owner_uid")

internal fun JSONObject.playlistIdentity(fallbackOwner: String? = null): Pair<String, String>? {
    val value = optJSONObject("playlist") ?: this
    val id = value.text("id")
    val composite = id?.takeIf { ':' in it }
    val owner = value.playlistOwner() ?: playlistOwner() ?: composite?.substringBefore(':')
        ?: value.text("uid") ?: fallbackOwner ?: return null
    val kind = value.text("kind") ?: composite?.substringAfter(':') ?: id ?: return null
    if (owner.isBlank() || kind.isBlank()) return null
    return owner to kind
}

/** Resolve compact likes in batches, never one HTTP request per liked playlist. */
internal fun likedPlaylistCards(
    uid: String,
    items: List<JSONObject>,
    fetch: (List<String>) -> List<JSONObject>
): List<Card> {
    val cards = linkedMapOf<String, Card?>()
    fun collect(item: JSONObject, details: Boolean) {
        val obj = item.optJSONObject("playlist") ?: item
        if (TuneSync.isSyncPlaylist(obj.text("title"), obj.text("description"))) return
        val (owner, kind) = item.playlistIdentity() ?: return
        if (owner == uid || owner == AlternateVersions.CATALOG_OWNER) return
        val key = "$owner:$kind"
        if (details && key !in cards) return
        val card = Card.playlist(item)
        if (card != null || owner.toLongOrNull() != null && kind.toLongOrNull() != null) {
            cards.putIfAbsent(key, card)
        }
    }
    items.forEach { collect(it, false) }
    cards.filterValues { it == null }.keys.chunked(50).forEach { batch ->
        fetch(batch).forEach { collect(it, true) }
    }
    return cards.values.filterNotNull()
}
