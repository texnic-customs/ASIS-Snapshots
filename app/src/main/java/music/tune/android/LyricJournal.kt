package music.tune.android

import android.util.AtomicFile
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** One durable, account-scoped operation per edition. No grants, access tokens or account names on disk. */
internal object LyricJournal {
    private val pending = ConcurrentHashMap.newKeySet<String>()
    private const val UNKNOWN = "Не удалось проверить сохранение. Черновик остался на устройстве."
    private const val CONFLICT = "Появилась другая редакция. Откройте историю и сравните тексты."
    private fun key(uid: String, track: Track) = digest(uid + "|" + requireNotNull(Community.lyricsQuery(track)))
    private fun file(store: MusicStore, id: String) = AtomicFile(File(store.context.noBackupFilesDir, "words-pending-$id"))
    private fun read(file: AtomicFile) = optional { JSONObject(file.readFully().decodeToString()) }
    fun draft(store: MusicStore, uid: String, track: Track): JSONObject? =
        read(file(store, key(uid, SharedLyricDraft.publicTrack(track))))

    fun operation(key: String, base: Long, raw: String) = digest("$key|$base|" + digest(raw))
    fun confirmed(remote: Community.Edition?, raw: String, base: Long): Long? =
        remote?.takeIf { it.version > 0 && it.version >= base && it.raw.trim() == raw.trim() }?.version

    fun publish(store: MusicStore, uid: String, track: Track, body: JSONObject, base: Long?,
                checking: () -> Unit, send: (JSONObject) -> Long): Long {
        val id = key(uid, track)
        if (!pending.add(id)) throw MusicError("Текст уже сохраняется")
        try {
            val target = file(store, id)
            val old = read(target)
            val text = body.getString("text")
            val retry = old?.takeIf { it.optString("text") == text && it.has("baseVersion") }
            // An explicit review in history can rebase an otherwise identical draft.
            val previous = base ?: retry?.optLong("baseVersion")
            if (old == null) target.writeText(body.put("baseVersion", previous).toString())
            if (retry != null) checking()
            val now = Community.revision(track) ?: throw MusicError(UNKNOWN)
            val expected = previous ?: now.version
            confirmed(now, text, expected)?.let { target.delete(); return it }
            if (now.version != expected) throw MusicError(CONFLICT)
            val operation = operation(id, expected, text)
            body.put("baseVersion", expected).put("operationId", operation)
            if (body.toString().toByteArray().size > 160_000) throw MusicError("Сократите текст для публикации")
            target.writeText(body.toString())
            val version = try { send(body) } catch (e: ModerationFailure) {
                if (e.status in 400..499) throw e
                checking()
                // No replay on a lost response. Reconcile against the public read path.
                confirmed(Community.revision(track), text, expected) ?: throw MusicError(UNKNOWN)
            }
            if (version < expected) throw MusicError(UNKNOWN)
            target.delete()
            return version
        } finally { pending.remove(id) }
    }
}
