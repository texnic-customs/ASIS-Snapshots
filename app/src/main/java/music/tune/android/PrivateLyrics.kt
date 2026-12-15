package music.tune.android

import android.net.Uri
import android.util.AtomicFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

private fun MusicStore.ownFile(track: Track, uid: String) =
    AtomicFile(File(context.filesDir,"lrc-" + digest(uid) + "-" + digest(track.id)))

internal fun MusicStore.hasOwnLyrics(track: Track): Boolean =
    profile.value?.uid?.let { ownFile(track,it).baseFile.isFile } == true

internal fun MusicStore.removeOwnLyrics(track: Track) {
    profile.value?.uid?.let { ownFile(track,it).delete() }
}

internal fun MusicStore.ownLyrics(track: Track, uid: String, recording: LyricsRecording): LyricsText? {
    val file = ownFile(track,uid)
    if (!file.baseFile.isFile) return null
    return optional { LyricsText.fromCache(file.readFully().toString(Charsets.UTF_8), null, true, recording.key) }
}

internal fun privateLyrics(text: String): LyricsText {
    if (text.isBlank() || '\u0000' in text || '\ufffd' in text || text.length > 80_000 ||
        text.lineSequence().any { it.length > 600 }) throw MusicError("Выберите текст LRC или TXT в UTF-8")
    val lines = parseLyrics(text.removePrefix("\ufeff"))
    if (lines.size > 800 || lines.none { it.text.isNotBlank() }) throw MusicError("Проверьте формат и длину текста")
    return LyricsText(lines,source=LyricsSource.LOCAL)
}

internal suspend fun MusicStore.importLyrics(track: Track, uri: Uri, inPlayer: Boolean) = withContext(Dispatchers.IO) {
    val uid = requireUser().uid
    val recording = files.lyricsRecording(uid, track.id, inPlayer)
    if (uri.scheme != "content") throw MusicError("Выберите файл на телефоне")
    val text = context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { reader ->
        val content = StringBuilder()
        val chunk = CharArray(4096)
        while (true) {
            val count = reader.read(chunk)
            if (count <= 0) break
            if (content.length + count > 80_000) throw MusicError("Слишком большой файл текста")
            content.append(chunk,0,count)
        }
        content.toString()
    } ?: throw MusicError("Не удалось прочитать текст")
    val parsed = privateLyrics(text)
    if (profile.value?.uid != uid) throw MusicError("Аккаунт сменился")
    ownFile(track,uid).writeText(parsed.toCache("local", recording.key))
}

internal suspend fun MusicStore.offlineWave(): List<Track> {
    val uid = profile.value?.uid ?: return emptyList()
    val available = withContext(Dispatchers.IO) {
        val personalTracks = if (preferences.getBoolean("personalWave",true)) personal.all() else emptyList()
        (files.downloaded() + personalTracks).distinctBy { it.id }.filter(::canPlay).shuffled()
    }
    // Offline queues can be much longer than a single recommendation batch.
    val prefs = wavePrefs()
    val result = withContext(Dispatchers.IO) {
        val learned = waveLearning(uid)
        val ranked = available.chunked(32).flatMap { block ->
            WaveTuning.rank(block,emptyList(),prefs,likes.value,dislikes.value,
                skipped=learned.skipped, affinity=learned::score)
        }
        limitOfflinePersonal(uid, ranked)
    }
    return result.takeIf { uid == profile.value?.uid }.orEmpty()
}
