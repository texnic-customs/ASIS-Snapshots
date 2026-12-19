package music.tune.android

import android.net.Uri
import android.util.AtomicFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import org.json.JSONObject

private fun MusicStore.ownFile(track: Track, uid: String) =
    AtomicFile(File(context.filesDir,"lrc-" + digest(uid) + "-" + digest(track.id)))

internal fun MusicStore.hasOwnLyrics(track: Track): Boolean =
    profile.value?.uid?.let { ownFile(track,it).baseFile.isFile } == true

internal fun MusicStore.removeOwnLyrics(track: Track) {
    profile.value?.uid?.let { ownFile(track,it).delete() }
    playingLyrics.invalidate()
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
    savePrivateLyrics(track, uid, recording, readLyricDocument(uri))
}

internal suspend fun MusicStore.readLyricDocument(uri: Uri): String = withContext(Dispatchers.IO) {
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
    validateLyricTimes(text)
    privateLyrics(text)
    text
}

internal fun MusicStore.deleteLyricDocument(track: Track, uid: String) = ownFile(track, uid).delete()

internal fun lyricDocument(text: String, key: String): String {
    val original = text.removePrefix("\ufeff").replace("\r\n","\n").replace('\r','\n')
    return JSONObject(privateLyrics(original).toCache("local", key)).put("original",original).toString()
}

// Keep the source, including LRC tags and spacing. Older imports only stored parsed rows.
internal fun editableLyrics(raw: String): String {
    val obj = JSONObject(raw)
    if (obj.has("original")) return obj.getString("original")
    val parsed = LyricsText.fromCache(raw, null, true) ?: throw MusicError("Текст не читается")
    fun stamp(ms: Long) = java.lang.String.format(java.util.Locale.ROOT, "%02d:%02d.%03d",
        ms / 60000, ms / 1000 % 60, ms % 1000)
    return parsed.lines.joinToString("\n") { line ->
        val prefix = line.position?.let { "[" + stamp(it) + "]" }.orEmpty()
        val body = StringBuilder(line.text)
        line.words.asReversed().forEach { word -> body.insert(word.start, "<"+stamp(word.position)+">") }
        prefix + body
    }
}

internal suspend fun MusicStore.lyricDraft(track: Track, uid: String) = withContext(Dispatchers.IO) {
    val file = ownFile(track, uid)
    if (file.baseFile.isFile) editableLyrics(file.readFully().toString(Charsets.UTF_8)) else null
}

internal suspend fun MusicStore.savePrivateLyrics(track: Track, uid: String, recording: LyricsRecording,
                                                  text: String) = withContext(Dispatchers.IO) {
    validateLyricTimes(text)
    val data = lyricDocument(text, recording.key)
    if (profile.value?.uid != uid) throw MusicError("Аккаунт сменился")
    ownFile(track,uid).writeText(data)
    playingLyrics.invalidate()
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
        val mood = WaveMoodPrefs.get(preferences)?.let { WaveMoodRank(it,audioProfiles::get) }
        val filters=WaveFilterBias(preferences.getStringSet("waveSettings",emptySet()).orEmpty())
        val ranked = available.chunked(32).flatMap { block ->
            WaveTuning.rank(block,emptyList(),prefs,likes.value,dislikes.value,
                skipped=learned.skipped, affinity=learned::score, mood=mood, filters=filters,
                familiar=filters.favorite,discover=filters.discover)
        }
        limitOfflinePersonal(uid, ranked)
    }
    return result.takeIf { uid == profile.value?.uid }.orEmpty()
}
