package music.tune.android

import org.json.JSONObject
import java.net.URI
import java.util.Base64

/** A playlist item may have no cover of its own. Keep the album as a fallback if the first
 * image exists in metadata but fails to download. Never use a local path from the other device. */
internal data class WatchArtwork(
    val cover: String?, val album: String? = null, val artist: String? = null,
    val preview: String? = null,
) {
    fun sources() = listOfNotNull(cover, album, artist).filter(String::isNotBlank).distinct()
}

internal fun watchLocalArtwork(song: Track?): WatchArtwork? = song?.let {
    WatchArtwork(it.cover, it.album?.cover, it.artists.firstOrNull()?.cover)
}

internal fun watchRemoteArtwork(source: String?): WatchArtwork? = when {
    source == null -> null
    source.startsWith(PREVIEW_PREFIX) -> WatchArtwork(null, preview = source.removePrefix(PREVIEW_PREFIX))
    else -> WatchArtwork(source)
}

private const val PREVIEW_PREFIX = "asis-preview:"
private const val MUSIC_HOST = "music-avatars.music.yandex.net"
private const val AVATARS = "avatars.yandex.net"
private const val MDS = "avatars.mds.yandex.net"

/** Public Yandex assets only. Do not forward private URIs or signed query strings. */
internal fun watchArtwork(cover: String?): String? {
    val url = coverUrl(cover, 200) ?: return null
    if (url.length > 1500) return null
    if (SharedAudio.customCover(url)) return url
    val uri = runCatching { URI(url) }.getOrNull() ?: return null
    val host = uri.host?.lowercase() ?: return null
    return url.takeIf {
        uri.scheme == "https" && uri.rawUserInfo == null && uri.port == -1 &&
            uri.rawQuery == null && uri.rawFragment == null &&
            (host == MUSIC_HOST || host == AVATARS || host == MDS ||
                host.endsWith(".$AVATARS") || host.endsWith(".$MDS"))
    }
}

/** The two public music CDNs serve identical paths. Do not rewrite any arbitrary web URL. */
internal fun watchCoverMirror(source: String): String? {
    val uri = watchArtwork(source)?.let(::URI) ?: return null
    val path = uri.rawPath ?: return null
    if (!path.startsWith("/get-music-content/") || ".." in path) return null
    val host = when (uri.host) {
        MUSIC_HOST -> AVATARS
        AVATARS -> MUSIC_HOST
        else -> return null
    }
    return "https://$host$path"
}

/** Optional attachment for a nearby paired remote. A random version identifies the current
 * thumbnail. Ordinary volume, seek and progress updates never resend an acknowledged image. */
internal class WatchPreview(val encoded: String, val id: String = WatchWire.id()) {
    fun attach(request: JSONObject, reply: JSONObject) {
        if (!request.has("havePreview") || encoded.length !in 1..MAX_CHARS) return
        reply.put("previewId", id)
        if (request.optString("havePreview") == id) return
        reply.put("preview", encoded)
        // Always leave room for Unicode metadata in the 16 KiB state packet.
        if (reply.toString().toByteArray().size > 16_384) {
            reply.remove("preview")
            reply.remove("previewId")
        }
    }

    companion object {
        const val MAX_BYTES = 6_144
        private const val MAX_CHARS = 8_192
        fun jpeg(encoded: String): ByteArray? {
            if (encoded.length !in 4..MAX_CHARS) return null
            val bytes = runCatching { Base64.getUrlDecoder().decode(encoded) }.getOrNull() ?: return null
            return bytes.takeIf { it.size in 4..MAX_BYTES &&
                it[0] == 0xff.toByte() && it[1] == 0xd8.toByte() &&
                it[it.lastIndex - 1] == 0xff.toByte() && it.last() == 0xd9.toByte() }
        }

        fun source(reply: JSONObject): String? {
            val data = reply.optString("preview")
            if (WatchWire.validId(reply.optString("previewId")) && data.length in 4..MAX_CHARS)
                return PREVIEW_PREFIX + data
            return watchArtwork(reply.text("cover"))
        }
    }
}

/** In-memory only. A re-pair, logout or track without artwork drops the previous preview. */
internal class WatchPreviewCache {
    private var link: String? = null
    private var cached: WatchPreview? = null

    fun clear() {
        link = null
        cached = null
    }

    fun prepare(request: JSONObject) {
        if (!WatchWire.action(request.optString("action"))) return
        val peer = request.optString("link").takeIf(WatchWire::validId) ?: return
        if (link != peer) {
            clear()
            link = peer
        }
        request.put("havePreview", cached?.id.orEmpty())
    }

    fun restore(request: JSONObject, reply: JSONObject) {
        if (reply.optString("status") != "state" || !request.has("havePreview") ||
            link != request.optString("link")) return
        val id = reply.optString("previewId")
        val payload = reply.remove("preview") as? String
        if (cached?.id != id) {
            cached = if (WatchWire.validId(id) && payload != null && WatchPreview.jpeg(payload) != null)
                WatchPreview(payload, id) else null
        }
        cached?.let { reply.put("preview", it.encoded) }
    }
}
