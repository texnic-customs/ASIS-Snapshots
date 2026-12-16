package music.tune.android

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import org.json.JSONObject
import java.io.FileInputStream
import java.net.URI
import java.security.MessageDigest
import java.util.Locale

/** Accepted by the upload service, potentially still being processed by Yandex. */
internal data class PersonalUploadResult(val playlist: Card, val trackId: String, val duplicate: Boolean)

internal object PersonalUpload {
    const val TITLE = "Моя музыка вне каталога"
    const val MAX_RESPONSE = 8192L
    private const val MAX_BYTES = 300L * 1024 * 1024
    private const val PROCESSING_WINDOW_MS = 15 * 60 * 1000L
    private val playlistId = Regex("[1-9][0-9]{0,17}")
    private val ugcId = Regex("(?i)[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")
    private val path = Regex("/upload-target/[A-Za-z0-9_-][A-Za-z0-9._~-]{0,2047}")
    private val controls = Regex("""[\p{Cc}\p{Cf}]+""")
    private val unsafeName = Regex("""["/\\:*?<>|]+""")

    fun label(raw: String): String = controls.replace(raw, " ").replace(Regex("\\s+"), " ")
        .trim().take(96).trimEnd { it.isHighSurrogate() || it.isWhitespace() }

    fun fileName(artist: String, title: String): String =
        listOf(artist, title).map { label(unsafeName.replace(it, " ")) }.filter(String::isNotBlank)
            .joinToString(" - ").ifBlank { "Track" } + ".mp3"

    fun validCard(card: Card, uid: String) = card.kind == Kind.PLAYLIST &&
        card.owner == uid && card.title == TITLE && playlistId.matches(card.id) && card.id != "3"

    /** A remembered ID resolves ambiguity, but never proves that the playlist is still private. */
    fun select(uid: String, entries: List<JSONObject>, remembered: String?): Card? {
        val candidates = entries.mapNotNull { item ->
            val data = item.optJSONObject("playlist") ?: item
            if (data.text("title") != TITLE) return@mapNotNull null
            val card = Card.playlist(item, uid) ?: throw MusicError("Не удалось проверить плейлист")
            if (card.owner != uid) return@mapNotNull null
            if (!validCard(card, uid)) throw MusicError("Не удалось проверить номер плейлиста")
            card
        }.distinctBy { it.id }
        candidates.firstOrNull { it.id == remembered }?.let { return it }
        if (candidates.size > 1) throw MusicError("Оставьте только один личный плейлист «$TITLE» с таким названием")
        return candidates.singleOrNull()
    }

    fun verified(uid: String, destination: Card, response: JSONObject): Card {
        val value = response.optJSONObject("playlist") ?: response
        val live = Card.playlist(response)
        if (!validCard(destination, uid) || live == null || !validCard(live, uid) ||
            live.id != destination.id || value.text("visibility") != "private" ||
            value.optBoolean("collective") || value.optBoolean("collaborative") || value.optBoolean("isCollaborative")) {
            throw MusicError("Загрузка остановлена. Проверьте владельца и приватность плейлиста «$TITLE»")
        }
        return live
    }

    fun destination(
        uid: String, entries: List<JSONObject>, remembered: String?,
        create: () -> Card, inspect: (Card) -> JSONObject
    ): Pair<Card, JSONObject> {
        fun confirm(card: Card): Pair<Card, JSONObject> {
            if (!validCard(card, uid)) throw MusicError("Яндекс не подтвердил личный плейлист")
            val page = inspect(card)
            return verified(uid, card, page) to page
        }
        val listed = select(uid, entries, remembered)
        if (listed != null) return confirm(listed)
        // A newly created playlist may not appear in the account's summary yet.
        if (remembered != null) {
            val previous = Card(Kind.PLAYLIST, remembered, TITLE, owner = uid)
            try {
                return confirm(previous)
            } catch (error: MusicError) {
                if (error.status != 404) throw error
            }
        }
        return confirm(create())
    }

    fun contains(page: JSONObject, id: String): Boolean {
        val data = page.optJSONObject("playlist") ?: page
        return data.arr("tracks").objects().any {
            (it.optJSONObject("track")?.text("id") ?: it.text("id") ?: it.text("trackId")) == id
        }
    }

    // Receipts are scoped to one account, one playlist and the exact bytes, never just a title.
    fun receiptKey(uid: String, playlist: String, sha256: String) =
        "personal-upload-v1:" + digest("$uid:$playlist:$sha256")

    fun priorId(receipt: String?, page: JSONObject, now: Long): String? {
        val id = receipt?.substringBefore(':')?.takeIf(ugcId::matches) ?: return null
        val time = receipt.substringAfter(':', "").toLongOrNull() ?: return null
        return id.takeIf { contains(page, it) || now - time in 0..PROCESSING_WINDOW_MS }
    }

    fun checkTarget(target: String, id: String) {
        val uri = if (target.length <= 4096) runCatching { URI(target) }.getOrNull() else null
        val host = uri?.host?.lowercase(Locale.ROOT).orEmpty()
        if (uri == null || uri.scheme != "https" || uri.port !in setOf(-1, 443) || uri.rawUserInfo != null ||
            uri.rawFragment != null || uri.rawQuery != null || !ugcId.matches(id) ||
            !(host.endsWith(".music.yandex.ru") || host.endsWith(".music.yandex.net")) ||
            !path.matches(uri.rawPath.orEmpty())) {
            throw MusicError("Яндекс вернул неподходящий адрес или идентификатор загрузки")
        }
    }

    /** Only small loader acknowledgements are read. Never expose the signed URL or server body in errors. */
    fun accepted(code: Int, text: String) {
        if (code !in setOf(200, 201, 202, 204)) throw MusicError(when (code) {
            401, 403 -> "Срок действия ссылки для загрузки истёк. Повторите попытку"
            409 -> "Яндекс сообщил о повторной загрузке. Проверьте плейлист"
            413 -> "Аудиофайл слишком большой для Яндекс Музыки"
            415 -> "Яндекс не поддерживает формат этого файла"
            429 -> "Слишком много запросов. Попробуйте позже"
            in 300..399 -> "Загрузка остановлена. Переадресация запрещена"
            else -> "Яндекс не принял аудиофайл ($code)"
        // An expired signed loader URL is not an OAuth failure. MainActivity signs out on status 401.
        }, if (code == 401) 0 else code)
        if (text.isEmpty() && code != 200) return
        val reply = if (text.length <= MAX_RESPONSE) runCatching { JSONObject(text) }.getOrNull() else null
        if (reply == null || !reply.isNull("error") || reply.text("result") !in setOf("CREATED", "OK", "ACCEPTED")) {
            throw MusicError("Яндекс не подтвердил загрузку. Проверьте плейлист перед повтором")
        }
    }

    fun fingerprint(input: FileInputStream, checkActive: () -> Unit): String {
        val size = input.channel.size()
        if (size !in 1..MAX_BYTES) throw MusicError("Нужен непустой MP3 до 300 МБ")
        input.channel.position(0)
        val sha = MessageDigest.getInstance("SHA-256")
        read(input, size, checkActive) { bytes, count -> sha.update(bytes, 0, count) }
        input.channel.position(0)
        return sha.digest().joinToString("") { "%02x".format(it) }
    }

    private inline fun read(
        input: FileInputStream, size: Long, checkActive: () -> Unit, consume: (ByteArray, Int) -> Unit
    ) {
        val buffer = ByteArray(64 * 1024)
        var remaining = size
        while (remaining > 0) {
            checkActive()
            val count = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
            if (count <= 0) throw MusicError("Файл изменился во время загрузки")
            consume(buffer, count)
            remaining -= count
        }
        if (input.channel.size() != size) throw MusicError("Размер аудиофайла изменился")
    }

    /** Keep the same open file descriptor throughout hashing and transmission. No OAuth headers here. */
    fun request(
        target: String, id: String, name: String, input: FileInputStream, checkActive: () -> Unit
    ): Request {
        checkTarget(target, id)
        val length = input.channel.size()
        if (length !in 1..MAX_BYTES || input.channel.position() != 0L) throw MusicError("Проверьте MP3")
        val file = object : RequestBody() {
            override fun contentType() = "audio/mpeg".toMediaType()
            override fun contentLength() = length
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) {
                read(input, length, checkActive) { bytes, count -> sink.write(bytes, 0, count) }
            }
        }
        val body = MultipartBody.Builder().setType(MultipartBody.FORM).addFormDataPart("file", name, file).build()
        return Request.Builder().url(target).post(body).build()
    }
}
