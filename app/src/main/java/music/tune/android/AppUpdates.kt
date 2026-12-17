package music.tune.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

internal data class AppUpdate(val version: String, val downloadUrl: String, val notes: String,
                              val code: Int, val sha256: String, val size: Long, val watch: Boolean = false) {
    fun watchHeading(): String {
        require(watch)
        return "ASIS Watch $version"
    }

    // The release marker always identifies the phone build. Only this phone-only
    // hotfix kept the already signed Watch APK from the previous build.
    val archiveCode: Long
        get() = if (watch && version == "1.1.8" && code == 122) 121L else code.toLong()
}

internal object AppUpdates {
    private const val ENDPOINT = "https://api.github.com/repos/texnic-customs/ASIS/releases/latest"
    private const val MAX_FEED_BYTES = 1024L * 1024
    private val marker = Regex("""(?m)^<!-- asis:([A-Za-z0-9._]+):([1-9][0-9]{0,8}) -->[ \t]*$""")
    private val http by lazy {
        OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .connectTimeout(6, TimeUnit.SECONDS).callTimeout(12, TimeUnit.SECONDS).build()
    }
    private data class Cached(val etag: String, val release: AppUpdate?)
    @Volatile private var last: Cached? = null
    val configured get() = BuildConfig.UPDATE_FEED_URL == ENDPOINT

    suspend fun check(): AppUpdate? = request(companion = false)

    // Fetch the matching companion even if a newer, phone-only release is now latest.
    suspend fun companionApk(): AppUpdate = request(true)
        ?: throw MusicError("Версия ASIS Watch для этой сборки пока недоступна.")

    private suspend fun request(companion: Boolean): AppUpdate? = withContext(Dispatchers.IO) {
        if (!configured) throw invalidFeed()
        val previous = if (companion) null else last
        val endpoint = ENDPOINT.removeSuffix("/latest") + "?per_page=20"
        val request = Request.Builder().url(endpoint)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "ASIS-Android-Updater")
            .apply { previous?.let { header("If-None-Match", it.etag) } }.build()
        try {
            http.newCall(request).execute().use { response ->
                when (response.code) {
                    304 -> if (previous != null) return@withContext previous.release else throw invalidFeed()
                    403, 429 -> throw MusicError("GitHub ограничил запросы. Попробуйте позже.")
                    404 -> if (companion) return@withContext null
                           else throw MusicError("Публичных выпусков ASIS пока нет или репозиторий недоступен.")
                    200 -> Unit
                    else -> throw invalidFeed()
                }
                val source = response.body?.source() ?: throw invalidFeed()
                if (source.request(MAX_FEED_BYTES + 1)) throw invalidFeed()
                val releases = org.json.JSONArray(source.readUtf8())
                val value = newest(releases, BuildConfig.APPLICATION_ID,
                    if (companion) 0 else BuildConfig.VERSION_CODE, companion || BuildConfig.IS_WATCH)
                if (companion) return@withContext value
                if (!BuildConfig.IS_WATCH) ReleaseDownloads.record(releases)
                last = response.header("ETag")?.takeIf { it.length in 1..160 }?.let { Cached(it, value) }
                value
            }
        } catch (e: CancellationException) { throw e }
        catch (e: MusicError) { throw e }
        catch (_: Exception) { throw MusicError("Не удалось проверить обновления ASIS. Проверьте сеть.") }
    }

    internal fun newest(releases: org.json.JSONArray, id: String, installed: Int, watch: Boolean): AppUpdate? =
        (0 until releases.length()).mapNotNull { i ->
            val feed = releases.optJSONObject(i) ?: return@mapNotNull null
            try { parse(feed, id, installed, watchSelf = watch) } catch (_: MusicError) { null }
        }.maxByOrNull { it.archiveCode }

    /** Only the exact APK published with a stable release is eligible. GitHub's
     * digest is checked again after download, and Android verifies the signer. */
    fun parse(feed: JSONObject, applicationId: String, installedVersionCode: Int,
              companionVersion: String? = null, watchSelf: Boolean = false): AppUpdate? {
        if (watchSelf && companionVersion != null) throw invalidFeed()
        if (feed.opt("draft") != false || feed.opt("prerelease") != false) return null
        val tag = feed.opt("tag_name") as? String ?: throw invalidFeed()
        if (!tag.matches(Regex("""v[0-9]{1,6}\.[0-9]{1,6}\.[0-9]{1,6}"""))) throw invalidFeed()
        val version = tag.drop(1)
        val body = (feed.opt("body") as? String)?.replace("\r\n","\n") ?: throw invalidFeed()
        val info = marker.findAll(body).singleOrNull() ?: throw invalidFeed()
        if (info.groupValues[1] != applicationId) throw invalidFeed()
        val code = info.groupValues[2].toIntOrNull() ?: throw invalidFeed()
        val watch = watchSelf || companionVersion != null
        if (companionVersion != null) {
            if (version != companionVersion || code != installedVersionCode) return null
        } else if (code <= installedVersionCode) return null
        val filename = if (watch) "ASIS-Watch-$version.apk" else "ASIS-$version.apk"
        val assets = feed.optJSONArray("assets") ?: throw invalidFeed()
        val matches = (0 until assets.length()).mapNotNull { assets.optJSONObject(it) }
            .filter { it.optString("name") == filename }
        if (watchSelf && matches.isEmpty()) return null
        val apk = matches.singleOrNull() ?: throw invalidFeed()
        if (apk.optString("state") != "uploaded") throw invalidFeed()
        val size = when (val number = apk.opt("size")) {
            is Int -> number.toLong()
            is Long -> number
            else -> throw invalidFeed()
        }
        val digest = apk.optString("digest")
        if (!digest.startsWith("sha256:")) throw invalidFeed()
        val notes = releaseNotes(body)
        return AppUpdate(version, apk.optString("browser_download_url"), notes, code, digest.drop(7), size, watch)
            .also { if (!UpdateInstaller.allowed(it)) throw invalidFeed() }
            .takeIf { !watchSelf || it.archiveCode > installedVersionCode }
    }

    // GitHub also carries links to builds and sources. Keep the actual change list,
    // including lines with inline links, and let the dialog scroll the complete text.
    private val inlineLink = Regex("""\[([^\[\]\n]+)]\(https?://[^\s)]+\)""")
    private val title = Regex("""ASIS\s+v?\d+\.\d+\.\d+""", RegexOption.IGNORE_CASE)
    private val bullet = Regex("""^[-*+]\s+""")

    private fun releaseNotes(body: String): String = marker.replace(body, "").lineSequence()
        .mapNotNull { raw ->
            val line = raw.trim().trimStart('#', ' ').replace("**", "")
            if (line.isBlank() || title.matches(line) || line.startsWith("<!--") ||
                line.startsWith("Исходный код ·") || line.startsWith("Android · сборка ") ||
                line.startsWith("https://") || line.startsWith("http://")) return@mapNotNull null
            val plain = inlineLink.replace(line) { it.groupValues[1] }
            bullet.replaceFirst(plain, "• ")
        }.joinToString("\n")

    private fun invalidFeed() = MusicError("Не удалось подтвердить данные выпуска ASIS на GitHub.")
}
