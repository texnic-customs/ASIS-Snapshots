package music.tune.android

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

internal object PublicIssues {
    private const val REPO = "https://api.github.com/repos/texnic-customs/ASIS"
    private const val PAGE_SIZE = 10
    private val client by lazy {
        OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).callTimeout(12, TimeUnit.SECONDS).build()
    }
    private val controls = Regex("""[\x00-\x09\x0B-\x1F\x7F\u202A-\u202E\u2066-\u2069]""")

    data class Issue(val number: Int, val title: String, val body: String, val author:String="", val created:String="", val updated:String="") {
        init { require(number > 0) }
        private val marker=Regex("""\[T([1-9]\d{0,9})A(\d{1,9})\]""").find(title)?.groupValues
        val track=marker?.get(1) ?: Regex("""(?m)^\s*ID трека: *([1-9]\d{0,9})\s*$""").find(body)?.groupValues?.get(1)
        val album=marker?.get(2) ?: Regex("""(?m)^\s*ID альбома: *(\d{1,9})\s*$""").find(body)?.groupValues?.get(1)
        val cue=Regex("""(?m)^\s*Момент: *(\d{1,4}:[0-5]\d)\s*$""").find(body)?.groupValues?.get(1)?.let(::timestampMs)
        val moment=cue ?: 0L
        fun matches(song:Track) = song.id==track && (album==null || album=="0" || album==song.album?.id)
        val reason=Regex("""(?m)^\s*Проблема: *(.{1,80})$""").find(body)?.groupValues?.get(1) ?: "Обращение"
        val url get() = TrackReport.ISSUES + "/$number"
    }
    data class Page(val issues: List<Issue>, val more: Boolean)

    fun request(page: Int): Request {
        require(page > 0)
        return Request.Builder().url("$REPO/issues?state=open&sort=created&direction=desc&per_page=$PAGE_SIZE&page=$page")
            .header("Accept", "application/vnd.github+json").header("User-Agent", "ASIS-Android").build()
    }

    private fun plain(value: Any?, limit: Int): String {
        val text = (value as? String)?.replace("\r\n", "\n")?.replace(controls, " ")?.trim().orEmpty()
        return if (text.length <= limit) text else text.take(limit).trimEnd() + "…"
    }

    fun parse(items: JSONArray, link: String?): Page {
        val issues = mutableListOf<Issue>()
        for (i in 0 until minOf(items.length(), PAGE_SIZE)) {
            val item = items.optJSONObject(i) ?: continue
            if (item.opt("state") != "open" || item.has("pull_request")) continue
            if (item.has("repository_url") && !REPO.equals(item.optString("repository_url"), true)) continue
            val number = when (val n = item.opt("number")) {
                is Int -> n
                is Long -> if (n in 1L..Int.MAX_VALUE.toLong()) n.toInt() else continue
                else -> continue
            }
            if (number < 1 || issues.any { it.number == number }) continue
            val title = plain(item.opt("title"), 180).replace('\n', ' ').ifBlank { "Без заголовка" }
            issues += Issue(number, title, plain(item.opt("body"), 4096),
                plain(item.optJSONObject("user")?.opt("login"), 50),plain(item.opt("created_at"),10).take(10),plain(item.opt("updated_at"),20))
        }
        // A whole page may consist of pull requests. Never follow URLs from headers or issue content.
        val more = link.orEmpty().split(',').any { it.substringAfter(">;", "").trim() == "rel=\"next\"" }
        return Page(issues, more)
    }

    suspend fun comments(number:Int,page:Int):Pair<List<String>,Boolean>? = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        require(number>0 && page>0)
        val call=request(page).newBuilder().url("$REPO/issues/$number/comments?per_page=10&page=$page").build()
        optional {
            client.newCall(call).execute().use { response ->
                if(response.code!=200)return@use null
                val stream=response.body?.source() ?: return@use null
                if(stream.request(2L*1024*1024+1))return@use null
                val items=JSONArray(stream.readUtf8()).objects().take(10).map {
                    plain(it.optJSONObject("user")?.opt("login"),50)+" · "+it.optString("created_at").take(10)+"\n"+plain(it.opt("body"),4096)
                }.toList()
                items to response.header("Link").orEmpty().contains("rel=\"next\"")
            }
        }
    }

    suspend fun load(page: Int): Page? = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request(page))
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = continuation.resume(null)
            override fun onResponse(call: Call, response: Response) {
                val result = try {
                    response.use {
                        if (it.code != 200) return@use null
                        val source = it.body?.source() ?: return@use null
                        if (source.request(2L * 1024 * 1024 + 1)) return@use null
                        parse(JSONArray(source.readUtf8()), it.header("Link"))
                    }
                } catch (_: Exception) { null }
                continuation.resume(result)
            }
        })
    }
}
