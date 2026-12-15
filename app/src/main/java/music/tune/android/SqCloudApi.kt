package music.tune.android

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.URI
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Authenticator
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject

internal data class SqRemoteTrack(
    val id: Long,
    val name: String,
    val label: String,
    val bytes: Long,
    val sha256: String,
) {
    val kind get() = name.substringAfterLast('.')
    val subtitle get() = String.format(Locale.ROOT, "%s · %.1f МБ", kind.uppercase(Locale.ROOT), bytes / 1_000_000.0)
}

internal class SqRequestError(val revoked: Boolean = false, message: String) : IOException(message)

/** Only metadata is requested on connection. No request uses the Yandex client,
 * shared cookies, credentials, caches or a user-supplied URL. */
internal object SqCloudApi {
    private const val BASE = "https://api.github.com/repos/texnic-customs/ASIS-SQ/releases/"
    private const val TAG = "sq-v1"
    private const val MAX_AUDIO = 160L * 1024 * 1024
    private const val MAX_METADATA = 512 * 1024
    private val safeName = Regex("""(?!00)[0-9]{2}\.(wav|flac)""")
    private val hash = Regex("sha256:[a-f0-9]{64}")
    private val assetsHosts = setOf("release-assets.githubusercontent.com", "objects.githubusercontent.com")
    private val client by lazy {
        OkHttpClient.Builder()
            .followRedirects(false).followSslRedirects(false)
            .authenticator(Authenticator.NONE).proxyAuthenticator(Authenticator.NONE)
            .cookieJar(CookieJar.NO_COOKIES).retryOnConnectionFailure(false)
            .connectTimeout(12, TimeUnit.SECONDS).readTimeout(18, TimeUnit.SECONDS)
            .callTimeout(150, TimeUnit.SECONDS).build()
    }

    fun tokenValid(value: CharArray): Boolean {
        val prefix = "github_pat_"
        return value.size in 31..255 && prefix.indices.all { prefix[it] == value[it] } &&
            value.all { it == '_' || it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' }
    }

    fun validAssetRedirect(value: String): Boolean {
        if (value.length !in 1..16_384 || value.any { it.isWhitespace() || it.isISOControl() }) return false
        val parsed = try { URI(value) } catch (_: Exception) { return false }
        return parsed.scheme == "https" && parsed.host in assetsHosts && parsed.rawAuthority == parsed.host &&
            parsed.rawUserInfo == null && parsed.rawFragment == null && parsed.rawPath.startsWith("/")
    }

    fun parseCatalog(raw: String): List<SqRemoteTrack> {
        require(raw.length <= MAX_METADATA)
        val release = JSONObject(raw)
        require(release.opt("tag_name") == TAG && release.opt("draft") == false)
        val assets = release.getJSONArray("assets")
        require(assets.length() in 1..100)
        fun number(obj: JSONObject, key: String): Long = when (val n = obj.opt(key)) {
            is Int -> n.toLong()
            is Long -> n
            else -> throw IllegalArgumentException()
        }
        val result = mutableListOf<SqRemoteTrack>()
        for (i in 0 until assets.length()) {
            val row = assets.getJSONObject(i)
            val name = row.opt("name") as? String ?: continue
            if (!safeName.matches(name) || row.opt("state") != "uploaded") continue
            val size = number(row, "size")
            val id = number(row, "id")
            val digest = row.opt("digest") as? String ?: continue
            if (id <= 0 || size !in 45..MAX_AUDIO || !hash.matches(digest)) continue
            val label = (row.opt("label") as? String)?.trim()?.takeIf {
                it.length in 1..110 && it.none { c -> c.isISOControl() || c in '\u202a'..'\u202e' || c in '\u2066'..'\u2069' }
            } ?: "Запись № " + name.take(2)
            result.add(SqRemoteTrack(id, name, label, size, digest.substringAfter(':')))
        }
        require(result.isNotEmpty() && result.distinctBy { it.id }.size == result.size &&
            result.distinctBy { it.name }.size == result.size)
        return result.sortedBy { it.name }
    }

    /** A redirect is issued as a brand new request with no Authorization header.
     * We deliberately do not accept any redirect of the API catalog. */
    internal fun request(token: CharArray?, id: Long?, redirect: String?): Request {
        require(id == null || id > 0)
        val url = if (redirect != null) {
            require(token == null && id != null && validAssetRedirect(redirect))
            redirect
        } else {
            require(token != null && tokenValid(token))
            BASE + if (id == null) "tags/$TAG" else "assets/$id"
        }
        val builder = Request.Builder().url(url)
            .header("User-Agent", "ASIS-SQ")
            .header("Accept", if (id == null) "application/vnd.github+json" else "application/octet-stream")
            .header("Accept-Encoding", "identity")
            .header("Cache-Control", "no-store")
        if (token != null) builder.header("Authorization", "Bearer " + String(token))
        return builder.build()
    }

    private suspend fun <T> exchange(request: Request, body: (Response, () -> Unit) -> T): T =
        withContext(Dispatchers.IO) {
            val task = currentCoroutineContext()
            val call = client.newCall(request)
            // Abort blocked connect/read calls on lifecycle cancellation.
            val guard = launch(start = CoroutineStart.UNDISPATCHED) {
                try { awaitCancellation() } finally { call.cancel() }
            }
            try {
                call.execute().use { response ->
                    task.ensureActive()
                    when (response.code) {
                        401, 403, 404 -> throw SqRequestError(true, "Доступ закрыт. Проверьте токен и права чтения набора.")
                        429 -> throw SqRequestError(message = "Слишком много запросов. Повторите позже.")
                    }
                    body(response) { task.ensureActive() }
                }
            } finally {
                guard.cancel()
            }
        }

    suspend fun catalog(token: CharArray): List<SqRemoteTrack> =
        exchange(request(token, null, null)) { response, check ->
            require(response.code == 200)
            val source = response.body ?: throw IOException()
            require(source.contentLength() <= MAX_METADATA)
            val buf = ByteArray(8192)
            val data = ByteArrayOutputStream()
            source.byteStream().use { input ->
                while (true) {
                    check()
                    val n = input.read(buf)
                    if (n < 0) break
                    require(data.size() + n <= MAX_METADATA)
                    data.write(buf, 0, n)
                }
            }
            parseCatalog(data.toString("UTF-8"))
        }

    suspend fun download(track: SqRemoteTrack, token: CharArray, file: File, progress: (Int) -> Unit) {
        fun consume(response: Response, check: () -> Unit) {
            require(response.code == 200)
            val source = response.body ?: throw IOException()
            require(source.contentLength() == -1L || source.contentLength() == track.bytes)
            source.byteStream().use { input -> copyVerified(input, file, track, check, progress) }
        }
        val target = exchange(request(token, track.id, null)) { response, check ->
            if (response.code in listOf(301, 302, 303, 307, 308)) {
                requireNotNull(response.header("Location")).also { require(validAssetRedirect(it)) }
            } else {
                consume(response, check)
                null
            }
        }
        if (target != null) exchange(request(null, track.id, target), ::consume)
    }

    fun copyVerified(input: InputStream, file: File, track: SqRemoteTrack, check: () -> Unit, progress: (Int) -> Unit) {
        var ready = false
        try {
            require(track.bytes in 45..MAX_AUDIO && safeName.matches(track.name))
            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            var shown = -1
            val buf = ByteArray(64 * 1024)
            file.outputStream().buffered().use { out ->
                while (true) {
                    check()
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    require(total <= track.bytes)
                    out.write(buf, 0, n)
                    digest.update(buf, 0, n)
                    val percent = (total * 100 / track.bytes).toInt().coerceAtMost(99)
                    if (percent > shown) { shown = percent; progress(shown) }
                }
            }
            check()
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            require(total == track.bytes && file.length() == total && actual == track.sha256)
            val details = inspectAudio(file)
            require(if (track.kind == "flac") details?.flac == true else details?.codec == "WAV" && wavePcm(file))
            check()
            ready = true
        } finally {
            if (!ready) file.delete()
        }
    }

    private fun wavePcm(file: File) = RandomAccessFile(file, "r").use { input ->
        input.seek(4)
        val length = Integer.reverseBytes(input.readInt()).toLong() + 8
        if (length != file.length()) return@use false
        input.seek(12)
        var valid = false
        repeat(256) {
            val tag = input.readInt()
            val bytes = Integer.reverseBytes(input.readInt())
            val start = input.filePointer
            if (bytes < 0 || bytes > length - start) return@use false
            if (tag == 0x666d7420 && bytes >= 16) {
                val fmt = java.lang.Short.reverseBytes(input.readShort()).toInt() and 0xffff
                val channels = java.lang.Short.reverseBytes(input.readShort()).toInt()
                val hz = Integer.reverseBytes(input.readInt())
                input.skipBytes(6)
                val bits = java.lang.Short.reverseBytes(input.readShort()).toInt()
                valid = fmt in setOf(1, 3, 0xfffe) && channels in 1..8 && hz in 8000..384000 && bits in setOf(8,16,24,32)
            }
            if (tag == 0x64617461) return@use valid && bytes > 0
            input.seek(start + bytes + (bytes and 1))
        }
        false
    }
}
