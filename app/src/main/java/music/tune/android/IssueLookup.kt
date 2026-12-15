package music.tune.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

// Separate client, no cookies, Yandex headers, credentials, or cross-host redirects.
// The lookup is started only by the explicit button on the preview screen.
private val issueLookup by lazy {
    OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .connectTimeout(4, TimeUnit.SECONDS).callTimeout(7, TimeUnit.SECONDS).build()
}

internal suspend fun findOpenReport(draft: TrackReport): String? = withContext(Dispatchers.IO) {
    val query = draft.searchQuery ?: return@withContext null
    val endpoint = "https://api.github.com/search/issues".toHttpUrl().newBuilder()
        .addQueryParameter("q", query).addQueryParameter("per_page", "5").build()
    val request = Request.Builder().url(endpoint).header("Accept", "application/vnd.github+json")
        .header("User-Agent", "ASIS-Android").build()
    issueLookup.newCall(request).execute().use { response ->
        check(response.isSuccessful)
        val src = checkNotNull(response.body).source()
        check(!src.request(256L * 1024))
        val data = JSONObject(src.readUtf8())
        check(data.has("items") && !data.optBoolean("incomplete_results"))
        draft.matchingIssue(data)
    }
}
