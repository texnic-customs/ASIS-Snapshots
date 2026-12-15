package music.tune.android

import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun mediaArtwork(cover: String?, px: Int): Uri? {
    val image = when (cover) {
        "tune-cover:personal-now" -> "cover_now"
        "tune-cover:personal-london" -> "cover_london"
        else -> return coverUrl(cover, px)?.let(Uri::parse)
    }
    return mediaIcon(image)
}

internal fun mediaIcon(image: String) = Uri.parse("android.resource://${BuildConfig.APPLICATION_ID}/drawable/$image")

/** Keep car, lock-screen and voice requests consistent with the app's own priority order. */
internal suspend fun MusicStore.mediaSearch(input: String): List<Track> {
    val query = input.trim().take(256)
    val uid = profile.value?.uid ?: return emptyList()
    if (query.isBlank()) return emptyList()
    val local = withContext(Dispatchers.IO) {
        SearchAliases.personal(personal.all(), query) + SearchAliases.Index(files.downloaded()).search(query)
    }
    if (uid != profile.value?.uid) return emptyList()
    val remote = when {
        offline -> emptyList()
        SearchAliases.privateQuery(query) -> cachedSearch(query, "track")?.tracks.orEmpty()
        else -> try { online { search(query, "track", 0) }.tracks }
            catch (error: MusicError) {
                if (error.status == 401 || local.isEmpty()) throw error
                emptyList()
            }
    }
    if (uid != profile.value?.uid) return emptyList()
    return (local + remote).distinctBy { it.id }.filter(::canPlay)
}

internal fun mediaWaveRequest(input: String) =
    input.trim().lowercase() in setOf("", "моя волна", "мою волну", "включи мою волну", "my wave")

internal fun <T> List<T>.mediaPage(page: Int, pageSize: Int): List<T> {
    if (page < 0 || pageSize <= 0 || isEmpty()) return emptyList()
    val offset = page.toLong() * pageSize
    if (offset >= size) return emptyList()
    return subList(offset.toInt(), minOf(size.toLong(), offset + pageSize).toInt())
}
