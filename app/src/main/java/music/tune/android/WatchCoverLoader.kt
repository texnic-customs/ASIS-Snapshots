package music.tune.android

import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import coil.ImageLoader
import coil.imageLoader
import coil.request.CachePolicy
import coil.request.ImageRequest
import coil.request.SuccessResult
import java.io.ByteArrayOutputStream
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

private fun MusicStore.localCover(value: String): Any? =
    personal.preservedCover(value) ?: when (value) {
        "tune-cover:personal-now" -> R.drawable.cover_now
        "tune-cover:personal-london" -> R.drawable.cover_london
        PersonalSongs.circus.cover -> if (personal.hasBundled(PersonalSongs.CIRCUS))
            R.drawable.cover_circus else null
        else -> MetadataOverrides.image(context, value)
    } ?: files.savedCover(value)

/** Decode outside of the view so a watch with no network can load a phone thumbnail from RAM.
 * File/resource resolution is always local to the device. No private URI is accepted as a URL. */
internal suspend fun loadWatchCover(
    store: MusicStore, loader: ImageLoader, artwork: WatchArtwork, size: Int
): Bitmap? = withContext(Dispatchers.IO) {
    val tried = mutableSetOf<Any>()
    suspend fun decode(source: Any): Bitmap? {
        if (!tried.add(source)) return null
        return try {
            val request = ImageRequest.Builder(store.context)
                .data(source).size(size).allowHardware(false)
                .apply {
                    if (store.offline) networkCachePolicy(CachePolicy.DISABLED)
                    if (source is ByteArray) {
                        diskCachePolicy(CachePolicy.DISABLED)
                        memoryCachePolicy(CachePolicy.DISABLED)
                    }
                }.build()
            val result = withTimeoutOrNull(4_000L) { loader.execute(request) } as? SuccessResult
            (result?.drawable as? BitmapDrawable)?.bitmap
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) { null }
    }
    artwork.preview?.let { WatchPreview.jpeg(it) }?.let { decode(it) }?.let { return@withContext it }
    for (candidate in artwork.sources()) {
        store.localCover(candidate)?.let { decode(it) }?.let { return@withContext it }
        val url = watchArtwork(candidate) ?: continue
        decode(url)?.let { return@withContext it }
        watchCoverMirror(url)?.let { decode(it) }?.let { return@withContext it }
    }
    null
}

/** Accessed on the phone main dispatcher. Image retrieval and encoding never block a control
 * command, even when a CDN is unreachable. A subsequent poll picks up the completed preview. */
internal object PhoneWatchArtwork {
    private var pending: Job? = null
    private var binding: String? = null
    private var current: WatchArtwork? = null
    private var preview: WatchPreview? = null

    fun clear() {
        pending?.cancel()
        pending = null
        binding = null
        current = null
        preview = null
    }

    fun attach(store: MusicStore, song: Track?, request: JSONObject, reply: JSONObject) {
        val art = watchLocalArtwork(song)
        val candidates = art?.sources().orEmpty()
        reply.put("cover", candidates.firstNotNullOfOrNull(::watchArtwork))
        val link = request.optString("link")
        if (current != art || binding != link) clear()
        if (art == null || candidates.isEmpty() || !request.has("havePreview")) return
        if (current == null) {
            current = art
            binding = link
            pending = store.scope.launch {
                val photo = try {
                    withTimeoutOrNull(6_000L) {
                        withContext(Dispatchers.IO) {
                            loadWatchCover(store, store.context.imageLoader, art, 128)?.let(::encode)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) { null }
                if (current == art && binding == link) preview = photo
            }
        }
        if (pending?.isActive == true) reply.put("previewPending", true)
        preview?.attach(request, reply)
    }

    private fun encode(bitmap: Bitmap): WatchPreview? {
        // Re-encoding a small square strips EXIF data and prevents accidental file transfer.
        for ((side, quality) in listOf(128 to 78, 96 to 65, 72 to 55)) {
            val image = Bitmap.createScaledBitmap(bitmap, side, side, true)
            try {
                val bytes = ByteArrayOutputStream()
                if (image.compress(Bitmap.CompressFormat.JPEG, quality, bytes) &&
                    bytes.size() in 1..WatchPreview.MAX_BYTES) {
                    return WatchPreview(Base64.getUrlEncoder().withoutPadding().encodeToString(bytes.toByteArray()))
                }
            } finally {
                if (image !== bitmap) image.recycle()
            }
        }
        return null
    }
}
