package music.tune.android

import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import okhttp3.Authenticator
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.ConnectionPool
import okhttp3.CookieJar
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import okhttp3.Response
import org.json.JSONObject

internal class ModerationFailure(
    override val message: String,
    val status: Int = 0,
    val retryable: Boolean = false,
    val interruptedRead: Boolean = false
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

/** OkHttp can change routes before sending. Never replay a submitted credential or decision. */
private class ModerationBody(body: JSONObject) : RequestBody() {
    private val bytes = body.toString().toByteArray()
    override fun contentType() = "application/json".toMediaType()
    override fun contentLength() = bytes.size.toLong()
    override fun isOneShot() = true
    override fun writeTo(sink: BufferedSink) { sink.write(bytes) }
}

/** Synchronous calls for Dispatchers.IO. No cookies, account headers or redirects. */
internal object ModerationApi {
    private const val ORIGIN = "https://asis-music.pages.dev"
    private val token = Regex("[a-f0-9]{64}")
    private val client by lazy {
        OkHttpClient.Builder()
            .followRedirects(false).followSslRedirects(false)
            .authenticator(Authenticator.NONE).proxyAuthenticator(Authenticator.NONE)
            .cookieJar(CookieJar.NO_COOKIES).retryOnConnectionFailure(true)
            .connectTimeout(6, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS).build()
    }

    // Discard stale connections after a network change. This path still uses the
    // same HTTPS host, system DNS, proxy settings and certificate verification.
    private val freshClient by lazy {
        client.newBuilder().connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
            .protocols(listOf(Protocol.HTTP_1_1)).build()
    }

    fun open(store: MusicStore, uid: String, envelope: String, fresh: Boolean = false,
             active: () -> Boolean): ModerationSession =
        begin({ ModerationAccess.unlock(uid, envelope) },
            { active() && ModerationAccess.current(store, uid, envelope) }) { request ->
            val route = if (fresh || request.header("Connection") == "close") freshClient else client
            route.newCall(request).execute()
        }.also { it.owner = store to uid }

    internal fun request(path: String, body: JSONObject, bearer: String? = null): Request {
        require(path in setOf("session", "redeem", "queue", "decide", "library-lyrics", "library-lyrics-history", "issue-status", "end"))
        require(if (path == "redeem") bearer == null else bearer != null && token.matches(bearer))
        // The server requires the exact application/json header, with no charset suffix.
        return Request.Builder().url("$ORIGIN/api/$path")
            .post(ModerationBody(body))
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
            409 -> if (path == "library-lyrics") "Текст изменился на другом устройстве. Сохраните свою копию и сравните версии."
                else "Заявка уже изменилась. Обновите очередь перед новым решением."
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
        val limit = if (path in setOf("queue","library-lyrics-history","issue-status")) 4L * 1024 * 1024 else 2048L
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
            val stage = when (path) {
                "session" -> "Вход"
                "redeem" -> "Получение сеанса"
                "queue" -> "Загрузка очереди"
                else -> "Модерация"
            }
            val reason = when (failure) {
                is java.net.UnknownHostException -> "Не удалось найти адрес сервиса модерации. Проверьте подключение и DNS."
                is javax.net.ssl.SSLException -> "Не удалось установить защищённое соединение. Проверьте дату и время телефона."
                is java.io.InterruptedIOException -> "Сервис модерации не успел ответить. Повторите попытку."
                is java.net.NoRouteToHostException -> "Нет маршрута к серверу. Попробуйте другую сеть."
                is java.net.ConnectException -> "Сеть не установила соединение с сервером ASIS."
                is java.io.EOFException, is java.net.SocketException -> "Соединение прервалось до получения ответа."
                is java.net.ProtocolException -> "Сервис прислал неполный ответ."
                else -> "Не удалось получить ответ от сервиса ASIS."
            }
            val interrupted = path == "queue" && failure !is java.net.UnknownHostException &&
                failure !is javax.net.ssl.SSLException && failure !is javax.net.ssl.SSLPeerUnverifiedException &&
                failure !is java.net.ProtocolException && failure !is java.io.InterruptedIOException
            throw ModerationFailure("$stage · $reason", retryable = true, interruptedRead = interrupted)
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
        fun execute(fresh: Boolean): T {
            val request = ModerationApi.request(path, body, secret)
            val call = if (fresh) request.newBuilder().header("Connection", "close").build() else request
            return ModerationApi.exchange(call, send) { text, _ -> parse(JSONObject(text)) }
        }
        val result = try {
            try {
                execute(false)
            } catch (failure: ModerationFailure) {
                if (path != "queue" || !failure.interruptedRead) throw failure
                checkedKey()
                execute(true)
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

    fun issues(action: String, numbers: List<Int>, updated:String?=null): Map<Int, IssueMark> {
        val payload = JSONObject().put("action", action)
        require(numbers.all { it > 0 })
        when(action) {
            "done", "undo" -> payload.put("number",numbers.single())
            "clear" -> payload.put("numbers",org.json.JSONArray(numbers))
            else -> require(action=="list" && numbers.isEmpty())
        }
        if(action=="done" && updated?.length==20)payload.put("updated",updated)
        return call("issue-status",payload) { result ->
            result.getJSONArray("items").objects().associate { row ->
                val number = row.integer("number").takeIf { it in 1..Int.MAX_VALUE.toLong() } ?: invalid()
                val doneAt = row.integer("doneAt").takeIf { it in 1L..253402300799L } ?: invalid()
                number.toInt() to IssueMark(doneAt, row.optBoolean("dueNow"))
            }
        }
    }

    internal var owner: Pair<MusicStore, String>? = null
    fun lyricHistory(track: Track): List<Community.Edition> {
        val target = SharedLyricDraft.publicTrack(track)
        val query = JSONObject().put("track",target.id).put("duration",target.duration)
            .put("album",target.album?.id?.ifBlank { "0" } ?: "0")
        return call("library-lyrics-history", query) { data ->
            data.getJSONArray("items").objects().take(10).map {
                Community.Edition(it.integer("version"), SharedLyricDraft.normalize(it.field("text")))
            }.toList()
        }
    }

    fun publishLyrics(track: Track, words: String, rights: Boolean, base: Long? = null,
                      checking: () -> Unit = {}): Long {
        val body = SharedLyricDraft.payload(track, words, rights)
        val (store, uid) = owner ?: return sendLyrics(body)
        val target = SharedLyricDraft.publicTrack(track)
        checkedKey()
        return LyricJournal.publish(store, uid, target, body, base, checking, ::sendLyrics)
    }

    private fun sendLyrics(body: JSONObject): Long =
        call("library-lyrics", body) { result ->
            if (result.opt("ok") != true) invalid()
            result.integer("version").takeIf { it in 1..MAX_ID } ?: invalid()
        }

    fun library(action:String,params:Map<String,String> = emptyMap(),audio:java.io.File?=null,picture:ByteArray?=null,progress:(Int)->Unit={}):JSONObject {
        require(action in listOf("history","upload","revoke","edit"))
        if(action=="edit") require(audio==null && picture==null)
        val origin="https://asis-music.pages.dev"
        val url="$origin/api/library-$action".toHttpUrl().newBuilder()
        params.forEach { (k,v)->url.addQueryParameter(k,v) }
        if (picture!=null) {
            require(action=="upload" && audio!=null && picture.size in 128..2097152)
            url.addQueryParameter("pictureBytes",picture.size.toString())
        }
        val payload=if(action=="edit")ByteArray(0).toRequestBody()
        else if(audio==null)ModerationBody(JSONObject()) else object:RequestBody(){
            override fun contentType()="application/octet-stream".toMediaType()
            override fun contentLength()=audio.length()+(picture?.size ?: 0)
            override fun isOneShot()=true
            override fun writeTo(sink:BufferedSink){
                picture?.let { sink.write(it) }
                audio.inputStream().use { input->
                    val bytes=ByteArray(65536)
                    var done=picture?.size?.toLong() ?: 0L
                    while(true){
                        val n=input.read(bytes)
                        if(n<0)break
                        sink.write(bytes,0,n);done+=n
                        progress((done*100/contentLength()).toInt())
                    }
                }
            }
        }
        val r=Request.Builder().url(url.build()).post(payload).header("Origin",origin)
            .header("Authorization","Bearer "+checkedKey()).build()
        return libraryClient.newCall(r).execute().use { result ->
            if(!result.isSuccessful)throw ModerationFailure(when(result.code){
                409->"Каталог изменился. Обновите историю и сверьте издание."
                415,422->"Проверьте формат и длительность файла."
                401,403->"Сеанс завершён. Откройте библиотеку заново."
                else->"Публикация не подтверждена. Проверьте историю. Код "+result.code
            })
            JSONObject(result.body!!.string())
        }
    }

    /** Closing is the only request permitted after leaving the screen. */
    fun end() {
        val secret = key.getAndSet(null) ?: return
        try {
            ModerationApi.exchange(ModerationApi.request("end", JSONObject(), secret), send) { _, _ -> Unit }
        } catch (_: ModerationFailure) {
            // The server also expires an unreachable session automatically after ten minutes.
        }
    }
}

private val libraryClient by lazy {
    OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).cookieJar(CookieJar.NO_COOKIES)
        .connectTimeout(10,TimeUnit.SECONDS).callTimeout(150,TimeUnit.SECONDS)
        .writeTimeout(60,TimeUnit.SECONDS).readTimeout(75,TimeUnit.SECONDS).build()
}
