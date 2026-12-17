package music.tune.android

import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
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

    data class Issue(val number: Int, val title: String, val body: String) {
        init { require(number > 0) }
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
            issues += Issue(number, title, plain(item.opt("body"), 4096))
        }
        // A whole page may consist of pull requests. Never follow URLs from headers or issue content.
        val more = link.orEmpty().split(',').any { it.substringAfter(">;", "").trim() == "rel=\"next\"" }
        return Page(issues, more)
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

internal fun MainActivity.showPublicIssues(account: String) {
    if (account.isBlank() || store.profile.value?.uid != account || store.localRole() != LocalRole.ADMIN) return
    val grant = LocalGrants(store.preferences).envelope(account) ?: return
    fun github(url:String){
        val intent=android.content.Intent(android.content.Intent.ACTION_VIEW,android.net.Uri.parse(url)).setPackage("com.github.android")
        runCatching { startActivity(intent) }.onFailure { browser(url) }
    }
    var loading: Job? = null
    var observer: Job? = null
    val panel = ToolPanel(this, "Обращения GitHub") { loading?.cancel(); observer?.cancel() }
    fun allowed() = panel.sheet.isShowing && !isDestroyed && !isFinishing &&
        ModerationAccess.current(store, account, grant)

    fun showPage(page: Int) {
        if (!allowed() || loading?.isActive == true) return
        panel.list.removeAllViews()
        panel.scroll.scrollTo(0, 0)
        panel.note("Загружаем открытые обращения…")
        loading = lifecycleScope.launch {
            val result = PublicIssues.load(page)
            if (!allowed()) {
                panel.sheet.dismiss()
                return@launch
            }
            panel.list.removeAllViews()
            if (result == null) {
                panel.note("Не удалось загрузить обращения. Повторите позже или откройте список на GitHub.")
                panel.row("Повторить") { showPage(page) }
            } else {
                panel.note("Открытые обращения · страница $page")
                if (result.issues.isEmpty()) panel.note(
                    if (result.more || page > 1) "На этой странице обращений нет." else "Открытых обращений нет."
                )
                for (issue in result.issues) {
                    panel.section("#${issue.number} · ${issue.title}")
                    if (issue.body.isNotEmpty()) panel.note(issue.body)
                    val tags=Regex("""\[T(\d+)A(\d+)\]""").find(issue.title)?.groupValues
                    val trackId=tags?.get(1) ?: Regex("""ID трека: *(\d+)""").find(issue.body)?.groupValues?.get(1)
                    val albumId=tags?.get(2) ?: Regex("""ID альбома: *(\d+)""").find(issue.body)?.groupValues?.get(1)
                    val time=Regex("""Момент: *(\d+:\d+(?::\d+)?)""").find(issue.body)?.groupValues?.get(1)
                        ?.split(":")?.fold(0L){n,s->n*60+s.toLongOrNull().let{it?:0L}} ?: 0L
                    if(trackId!=null)panel.row("Заменить запись в ASIS",icon=Symbol.EDIT){
                        if(allowed())showLibraryEditor(null,trackId,albumId,time*1000)
                    }
                    panel.row("Ответить или закрыть на GitHub", icon = Symbol.LINK) {
                        if (allowed()) github(issue.url)
                    }
                }
                if (result.more && page < Int.MAX_VALUE) panel.row("Следующая страница") { showPage(page + 1) }
                panel.row("Обновить страницу", icon = Symbol.REPEAT) { showPage(page) }
            }
            if (page > 1) panel.row("Предыдущая страница", icon = Symbol.BACK) { showPage(page - 1) }
            panel.row("Все обращения на GitHub", icon = Symbol.LINK) {
                if (allowed()) github(TrackReport.ISSUES)
            }
        }
    }
    panel.show()
    observer = lifecycleScope.launch {
        store.profile.collect { if (!allowed()) panel.sheet.dismiss() }
    }
    showPage(1)
}
