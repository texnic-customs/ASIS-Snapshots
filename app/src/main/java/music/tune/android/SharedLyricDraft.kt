package music.tune.android

import android.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.Locale

/** Only a public edition can be addressed at /api/library-lyrics. Never send a local file ID. */
internal object SharedLyricDraft {
    fun publicTrack(source: Track): Track {
        val target = if (source.id == PersonalSongs.NOW) source.copy(id = PersonalSongs.SHARED_NOW) else source
        if (!RecordingFinder.sharedTarget(target, LocalRole.ADMIN) || target.duration !in 1000L..43_199_999L)
            throw MusicError("Выберите песню из каталога ASIS с известной длительностью.")
        return target
    }

    fun normalize(input: String): String {
        val text = plainLyricInput(input)
        if (text == null || text.length !in 3..48_000)
            throw MusicError("Проверьте текст. До 48 000 символов, 800 строк и 600 символов в строке.")
        privateLyrics(text)
        return text
    }

    fun payload(source: Track, input: String, rights: Boolean): JSONObject {
        if (!rights) throw MusicError("Подтвердите право на публикацию текста.")
        val track = publicTrack(source)
        val text = normalize(input)
        val lang = if (text.count { it.lowercaseChar() in 'a'..'z' } >
            text.count { it.lowercaseChar() in 'а'..'я' || it.lowercaseChar() == 'ё' }) "en" else "ru"
        val body = JSONObject().put("track", track.id)
            .put("album", track.album?.id?.takeIf(String::isNotBlank) ?: "0")
            .put("duration", track.duration).put("text", text).put("lang", lang).put("rights", true)
        if (body.toString().toByteArray().size > 160_000)
            throw MusicError("Текст слишком большой для общей библиотеки. Сократите его и повторите.")
        return body
    }

    /** Do not freeze early guesses from a few recognized lines into a public timestamped track. */
    fun checkedLrc(input: String, plan: RhythmLyrics, timeline: List<LyricsLine>, shift: Long): String? {
        val editable = runCatching { privateLyrics(input) }.getOrNull() ?: return null
        if (editable.timing != LyricsTiming.PLAIN || editable.lines != plan.plain ||
            timeline.size != plan.plain.size || timeline.isEmpty()) return null
        val singable = plan.plain.indices.count(plan::canAnchor)
        val marks = plan.detectedCount + plan.anchorCount
        if (marks < minOf(2, singable) || marks * 2 < singable) return null
        val lines = mutableListOf<String>()
        var previous = -1L
        timeline.forEachIndexed { index, line ->
            val at = (line.position ?: return null) + shift
            if (line.text != plan.plain[index].text || at <= previous || at >= plan.duration) return null
            previous = at
            val row = String.format(Locale.ROOT, "[%02d:%02d.%03d]%s", at / 60_000, at / 1_000 % 60,
                at % 1_000, line.text)
            if (row.length > 600) return null
            lines += row
        }
        return lines.joinToString("\n").takeIf { it.length <= 48_000 }
    }
}

// Compare the local state at confirmation and after the network round trip.
// The published input can differ from either one (edits, timing or an LRC import).
internal suspend fun adoptPublishedLyrics(
    original: String?, cache: suspend () -> Unit, local: suspend () -> String?, remove: () -> Unit,
): Boolean {
    try {
        cache()
        val latest = local() ?: return true
        if (latest != original) return false
        remove()
        return true
    } catch (cancel: CancellationException) { throw cancel }
    catch (_: Exception) { return false }
}

internal suspend fun MusicStore.adoptPublishedLyrics(track: Track, uid: String, text: String, original: String?): Boolean =
    adoptPublishedLyrics(original, cache = { cacheSharedLyrics(track, uid, text) }, local = { lyricDraft(track, uid) }) {
        check(profile.value?.uid == uid)
        deleteLyricDocument(track, uid)
        check(!hasOwnLyrics(track))
    }

internal fun MainActivity.canPublishLyrics(track: Track): Boolean {
    val uid = store.profile.value?.uid ?: return false
    val grant = LocalGrants(store.preferences).envelope(uid) ?: return false
    return ModerationAccess.current(store, uid, grant) && runCatching { SharedLyricDraft.publicTrack(track) }.isSuccess
}

/** Use the exact same admin grant as the audio editor. A private save never calls this function. */
internal fun MainActivity.confirmSharedLyrics(
    track: Track, input: String, original: String?, active: () -> Boolean,
    busy: (Boolean) -> Unit, onSuccess: () -> Unit,
) {
    val uid = store.profile.value?.uid ?: return
    val grant = LocalGrants(store.preferences).envelope(uid) ?: return
    fun current() = active() && !isFinishing && !isDestroyed && ModerationAccess.current(store, uid, grant)
    if (!current()) return
    if (store.offline) {
        toast("Для общей публикации нужен интернет. Ваш текст можно сохранить на устройстве.")
        return
    }
    val target: Track
    val text: String
    val timed: Boolean
    try {
        target = SharedLyricDraft.publicTrack(track)
        val normalized = SharedLyricDraft.normalize(input)
        text = checkedLrc(track, normalized) ?: normalized
        timed = privateLyrics(text).timing != LyricsTiming.PLAIN
    } catch (e: MusicError) {
        toast(e.message ?: "Проверьте текст")
        return
    }
    val timing = if (timed) "Вместе с текстом сохранятся временные метки."
        else "На других устройствах ASIS автоматически подстроит строки по голосу."
    val replacement = if (original != null) " Общий текст заменит вашу личную копию." else ""
    AlertDialog.Builder(this).setTitle("Сохранить у всех?")
        .setMessage("${target.artistText} · ${target.title}\n${target.album?.title ?: "Без альбома"} · #${target.id}\n\n" +
            "$timing$replacement\n\nТекст увидят все слушатели ASIS. Подтвердите, что у вас есть право его опубликовать.")
        .setNegativeButton("Отмена", null)
        .setPositiveButton("Подтверждаю") { _, _ ->
            if (!current()) return@setPositiveButton
            busy(true)
            lifecycleScope.launch {
                try {
                    if (store.lyricDraft(track, uid) != original)
                        throw MusicError("Текст изменился. Откройте его заново.")
                    if (!current()) return@launch
                    withContext(Dispatchers.IO) {
                        val session = ModerationApi.open(store, uid, grant, fresh = true) { !isDestroyed && !isFinishing }
                        try { session.publishLyrics(target, text, rights = true) }
                        finally { runCatching { session.end() } }
                    }
                    if (!ModerationAccess.current(store, uid, grant)) return@launch
                    val adopted = store.adoptPublishedLyrics(track, uid, text, original)
                    if (current()) {
                        onSuccess()
                        toast(if (adopted) "Текст сохранён для всех" else "Текст опубликован. Личная копия осталась на устройстве.")
                    }
                } catch (cancel: CancellationException) { throw cancel }
                catch (e: Exception) {
                    if (current()) toast(when (e) {
                        is MusicError, is ModerationFailure -> e.message ?: "Проверьте доступ и текст"
                        else -> "Сервер не подтвердил публикацию. Проверьте сеть и повторите."
                    })
                } finally { busy(false) }
            }
        }.show()
}
