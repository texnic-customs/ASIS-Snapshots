package music.tune.android

import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import okhttp3.Authenticator
import okhttp3.CookieJar
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject

internal class ModerationFailure(
    override val message: String,
    val status: Int = 0,
    val retryable: Boolean = false
) : Exception(message)

private val lyricActions = listOf("approved", "revise", "rejected", "withdrawn")
private val issueActions = listOf("confirmed", "absent", "edition", "duplicate")
private const val MAX_ID = 9_007_199_254_740_991L

// Keep sensitive fields out of generated toString() and exception messages.
internal class ModerationItem(
    val id: Long, val track: String, val album: String, val duration: Long, val stamp: Long,
    val kind: String, val lang: String, val source: String, val content: String, val state: String
) {
    val actions: List<String> get() = when (kind) {
        "lyrics" -> lyricActions
        "mute", "missing", "timing" -> issueActions
        else -> emptyList()
    }
}

private fun invalid(): Nothing = throw ModerationFailure("Не удалось проверить ответ сервиса модерации.")
private fun inaccessible(): Nothing = throw ModerationFailure("Откройте модерацию из раздела администратора.")
private fun expiredSession(): Nothing = throw ModerationFailure("Сеанс завершён. Откройте очередь заново.", 403)
private fun JSONObject.integer(key: String): Long = when (val raw = opt(key)) {
    is Long -> raw
    is Int -> raw.toLong()
    else -> invalid()
}
private fun JSONObject.field(key: String): String = opt(key) as? String ?: invalid()

/** Synchronous calls for Dispatchers.IO. No cookies, account headers, redirects, or retries. */
internal object ModerationApi {
    private const val ORIGIN = "https://asis-music.pages.dev"
    private val token = Regex("[a-f0-9]{64}")
    private val client by lazy {
        OkHttpClient.Builder()
            .followRedirects(false).followSslRedirects(false)
            .authenticator(Authenticator.NONE).proxyAuthenticator(Authenticator.NONE)
            .cookieJar(CookieJar.NO_COOKIES).retryOnConnectionFailure(false)
            .connectTimeout(6, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS).build()
    }

    fun open(store: MusicStore, uid: String, envelope: String, active: () -> Boolean): ModerationSession =
        begin({ ModerationAccess.unlock(uid, envelope) },
            { active() && ModerationAccess.current(store, uid, envelope) },
            { client.newCall(it).execute() })

    internal fun request(path: String, body: JSONObject, bearer: String? = null): Request {
        require(path in setOf("session", "redeem", "queue", "decide", "end"))
        require(if (path == "redeem") bearer == null else bearer != null && token.matches(bearer))
        // The server requires the exact application/json header, with no charset suffix.
        return Request.Builder().url("$ORIGIN/api/$path")
            .post(body.toString().toByteArray().toRequestBody("application/json".toMediaType()))
            .header("Origin", ORIGIN).header("Cache-Control", "no-store")
            .apply { if (bearer != null) header("Authorization", "Bearer $bearer") }
            .build()
    }

    internal fun begin(unlock: () -> Request, active: () -> Boolean,
                       send: (Request) -> Response): ModerationSession {
        if (!active()) inaccessible()
        val grant = try {
            unlock()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            throw ModerationFailure("Не удалось прочитать ключ на телефоне. Введите код администратора заново.")
        }
        if (!active()) inaccessible()
        val ticket = exchange(grant, send) { text, _ -> ModerationAccess.ticket(text) ?: invalid() }
        if (!active()) inaccessible()
        val redeem = request("redeem", JSONObject().put("ticket", ticket))
        val result = exchange(redeem, send) { text, response ->
            val data = JSONObject(text)
            val secret = data.field("session").takeIf(token::matches) ?: invalid()
            val expiry = data.integer("expires")
            if (expiry !in 1..Long.MAX_VALUE / 1000) invalid()
            val now = System.currentTimeMillis()
            val serverNow = response.headers.getDate("Date")?.time ?: now
            val ttl = (expiry * 1000 - serverNow).coerceAtMost(600_000L)
            if (ttl <= 0) expiredSession()
            ModerationSession(secret, now + ttl, active, send)
        }
        if (!active()) {
            result.end()
            inaccessible()
        }
        return result
    }

    private fun httpFailure(status: Int, path: String): ModerationFailure {
        val message = when (status) {
            401, 403 -> if (path == "session") "Сервер не подтвердил доступ администратора."
                else "Сервис отклонил сеанс. Откройте модерацию заново."
            404 -> if (path == "decide") "Заявка не найдена. Обновите очередь." else "Сервис модерации недоступен."
            409 -> "Заявка уже изменилась. Обновите очередь перед новым решением."
            429 -> "Слишком много запросов. Попробуйте позже."
            in 500..599 -> "Сбой сервиса модерации. Попробуйте позже."
            else -> "Сервис модерации отклонил запрос."
        }
        return ModerationFailure(message, status, path != "decide" && (status == 429 || status in 500..599))
    }

    internal fun <T> exchange(request: Request, send: (Request) -> Response,
                              parse: (String, Response) -> T): T {
        val path = request.url.pathSegments.last()
        // A page contains up to 25 reports, each submitted in at most 160,000 bytes.
        val limit = if (path == "queue") 4L * 1024 * 1024 else 2048L
        try {
            return send(request).use { response ->
                if (response.code != 200) throw httpFailure(response.code, path)
                val body = response.body ?: invalid()
                val type = body.contentType() ?: invalid()
                if (type.type != "application" || type.subtype != "json") invalid()
                if (body.contentLength() > limit) invalid()
                val source = body.source()
                if (source.request(limit + 1)) invalid()
                parse(source.readUtf8(), response)
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: ModerationFailure) {
            throw error
        } catch (failure: IOException) {
            if (path == "decide") throw ModerationFailure("Сервер не подтвердил получение решения.")
            val reason = when (failure) {
                is java.net.UnknownHostException -> "Не удалось найти адрес сервиса модерации. Проверьте подключение и DNS."
                is javax.net.ssl.SSLException -> "Не удалось установить защищённое соединение. Проверьте дату и время телефона."
                is java.io.InterruptedIOException -> "Сервис модерации не успел ответить. Повторите попытку."
                else -> "Нет связи с сервисом модерации. Проверьте сеть и повторите."
            }
            throw ModerationFailure(reason, retryable = true)
        } catch (_: Exception) {
            invalid()
        }
    }
}

internal class ModerationSession internal constructor(
    token: String, val expiresAtMs: Long, private val active: () -> Boolean,
    private val send: (Request) -> Response
) {
    private val key = AtomicReference<String?>(token)
    private val deadline = System.nanoTime() + (expiresAtMs - System.currentTimeMillis()).coerceIn(0, 600_000) * 1_000_000
    val expired: Boolean get() = key.get() == null || System.currentTimeMillis() >= expiresAtMs ||
        System.nanoTime() - deadline >= 0

    private fun checkedKey(): String {
        if (!active()) inaccessible()
        if (expired) expiredSession()
        return key.get() ?: expiredSession()
    }

    private fun <T> call(path: String, body: JSONObject, parse: (JSONObject) -> T): T {
        val secret = checkedKey()
        val result = try {
            ModerationApi.exchange(ModerationApi.request(path, body, secret), send) { text, _ ->
                parse(JSONObject(text))
            }
        } catch (failure: ModerationFailure) {
            if (failure.status == 401 || failure.status == 403) key.compareAndSet(secret, null)
            throw failure
        }
        checkedKey()
        return result
    }

    fun page(before: Long? = null): List<ModerationItem> {
        if (before != null && before !in 1..MAX_ID) invalid()
        val body = JSONObject()
        if (before != null) body.put("before", before)
        return call("queue", body) { response ->
            if (response.opt("owner") != true) invalid()
            val items = response.optJSONArray("items") ?: invalid()
            if (items.length() > 25) invalid()
            var bound = before ?: MAX_ID
            List(items.length()) { index ->
                val row = items.optJSONObject(index) ?: invalid()
                val item = ModerationItem(
                    row.integer("id"), row.field("track"), row.field("album"),
                    row.integer("duration"), row.integer("stamp"), row.field("kind"),
                    row.field("lang"), row.field("source"), row.field("content"), row.field("state")
                )
                if (item.id !in 1 until bound || !item.track.matches(Regex("[1-9][0-9]{0,9}")) ||
                    !item.album.matches(Regex("[1-9][0-9]{0,8}")) || item.duration !in 1000L..43_199_999L ||
                    item.stamp !in 0L..item.duration || !item.lang.matches(Regex("[a-zA-Z]{2,3}")) ||
                    item.source.length > 240 || item.content.length > (if (item.kind == "lyrics") 48_000 else 300) ||
                    item.actions.isEmpty() || (item.state != "pending" && item.state !in item.actions)) invalid()
                bound = item.id
                item
            }
        }
    }

    fun decide(item: ModerationItem, action: String, verified: Boolean = false) {
        if (item.id !in 1..MAX_ID || action !in item.actions) throw ModerationFailure("Для этой заявки решение недоступно.")
        if (action == "approved" && !verified) throw ModerationFailure("Проверьте текст и разрешение на публикацию.")
        val body = JSONObject().put("id", item.id).put("action", action)
        if (action == "approved") body.put("verified", true)
        call<Unit>("decide", body) { if (it.opt("ok") != true) invalid() }
    }

    /** Closing is the only request permitted after leaving the screen. Revoke locally first. */
    fun end() {
        val secret = key.getAndSet(null) ?: return
        try {
            ModerationApi.exchange(ModerationApi.request("end", JSONObject(), secret), send) { _, _ -> Unit }
        } catch (_: ModerationFailure) {
            // The server also expires an unreachable session automatically after ten minutes.
        }
    }
}
