package music.tune.android

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.SystemClock
import android.util.AtomicFile
import androidx.core.content.ContextCompat
import coil.imageLoader
import coil.request.ImageRequest
import coil.request.SuccessResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

internal data class DownloadStatus(val track: Track, val percent: Int? = null, val error: String? = null)

internal enum class DownloadWait(val label: String) {
    WIFI("Ждём Wi‑Fi"),
    INTERNET("Ждём интернет"),
}

internal enum class AudioEdition { ORIGINAL, ALTERNATE, LOCAL }

/** Resolve the user's edition before consulting either download or streaming caches. */
internal inline fun preferredLocalAudio(
    id: String, preference: String, manual: () -> File?, bundled: (String) -> File?,
): File? {
    if (preference != "auto" && preference != "local" && !PersonalSongs.personalId(id)) return null
    return manual() ?: if (PersonalSongs.bundled(id)) bundled(id) else null
}

internal fun matchingDownload(requested: AudioEdition, saved: AudioEdition?, automatic: Boolean, offline: Boolean): Boolean {
    if (requested == saved || (automatic && offline)) return true
    return requested == AudioEdition.ORIGINAL && saved == null
}

internal fun matchingExport(preference: String, hasAlternative: Boolean, saved: AudioEdition?, offline: Boolean): Boolean {
    val alternate = preference == "alternate" || (preference != "original" && hasAlternative)
    return matchingDownload(
        if (alternate) AudioEdition.ALTERNATE else AudioEdition.ORIGINAL, saved,
        automatic = preference == "auto" || preference == "local", offline = offline
    )
}

internal fun verifyExportExtension(extension: String, expected: String?) {
    if (expected != null && !expected.equals(extension, ignoreCase = true)) {
        throw MusicError("Версия файла изменилась. Выберите место сохранения заново")
    }
}

internal class MusicFiles(private val store: MusicStore) {
    private val context get() = store.context
    private val pins by lazy {
        context.assets.open("pins.tsv").bufferedReader().use { AudioPin.read(it.readLines()) }
    }
    private val _status = MutableStateFlow<Map<String, DownloadStatus>>(emptyMap())
    val audioConflict = MutableStateFlow<AudioConflict?>(null)
    val status = _status.asStateFlow()
    private val _revision = MutableStateFlow(0)
    val revision = _revision.asStateFlow()
    private val _paused = MutableStateFlow(false)
    val paused = _paused.asStateFlow()
    private val _networkWait = MutableStateFlow<DownloadWait?>(null)
    val networkWait = _networkWait.asStateFlow()
    private var job: Job? = null
    private var user: String? = null
    private val pending = linkedMapOf<String, Track>()
    private val downloadAssets = Semaphore(2)
    private val activeAssets = mutableSetOf<Pair<String, String>>()
    private val forcedReplace = ConcurrentHashMap.newKeySet<String>()
    private val playbackTransfers = PlaybackTransfers()
    private val streamCache = StreamLookup(SystemClock::elapsedRealtime)
    private data class PlayingSource(val format: String?, val edition: AudioEdition?, val label: String?,
                                     val proof: StreamProof = StreamProof())
    private val formats = object : LinkedHashMap<Pair<String, String>, PlayingSource>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<String, String>, PlayingSource>?) = size > 32
    }
    private data class PreparedFlac(val uid: String, val track: String, val file: File)
    private val preparedFlac = java.util.concurrent.atomic.AtomicReference<PreparedFlac?>(null)
    @Volatile private var coverIndexUid: String? = null
    @Volatile private var coverFolder: File? = null
    private val savedCoverNames = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var coverIndexReady = false
    @Volatile private var fileIndexUid: String? = null
    private val audioFileNames = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var fileIndexReady = false
    @Volatile private var cachedDownloaded: Pair<String, List<Track>>? = null

    private fun accountFolder(uid: String) = File(context.filesDir, "music/${digest(uid)}")
    private fun directory(uid: String) = accountFolder(uid).apply { mkdirs() }
    private fun streamDirectory(uid: String) = File(context.cacheDir, "audio/${digest(uid)}").apply { mkdirs() }

    private fun existing(directory: File, key: String): File? =
        EXTENSIONS.firstNotNullOfOrNull { ext -> File(directory, "$key.$ext").takeIf(File::isFile) }

    private fun key(id: String, variant: String = "") = digest("$id:$variant")
    private fun local(uid: String, id: String) = existing(directory(uid), key(id, "local"))

    internal fun personalSource(uid: String, id: String): File? =
        if (PersonalSongs.imported(id) && store.profile.value?.uid == uid) local(uid, id) else null
    private fun downloaded(uid: String, id: String) = existing(directory(uid), key(id))

    /** The upload action only resolves an explicitly imported local copy. No stream, cache or bundled fallback. */
    fun personalUploadFile(uid: String, trackId: String): File {
        if (store.requireUser().uid != uid) throw MusicError("Аккаунт сменился. Выберите трек заново")
        return local(uid, trackId) ?: throw MusicError("Локальный файл больше не найден")
    }

    internal fun checkPersonalUploadFile(uid: String, file: File) {
        if (store.requireUser().uid != uid || !file.isFile ||
            file.canonicalFile.parentFile != accountFolder(uid).canonicalFile ||
            file.canonicalFile.name != file.name || !file.name.matches(Regex("[0-9a-f]{64}[.]mp3"))) {
            throw MusicError("Выберите сохранённый MP3 текущего аккаунта")
        }
    }

    private fun artwork(uid: String, cover: String) = File(accountFolder(uid), "covers/${digest(cover)}.jpg")
    private fun words(uid: String, trackId: String) = AtomicFile(File(accountFolder(uid), "lyrics/${digest(trackId)}.json"))

    fun savedCover(cover: String): File? {
        val uid = store.profile.value?.uid ?: return null
        if (coverIndexUid == uid && coverIndexReady) {
            if (savedCoverNames.isEmpty()) return null
            val name = "${digest(cover)}.jpg"
            return if (name in savedCoverNames) coverFolder?.let { File(it, name) } else null
        }
        return artwork(uid, cover).takeIf(File::isFile)
    }

    fun savedLyrics(uid: String, trackId: String): AtomicFile? = words(uid, trackId).takeIf { it.baseFile.exists() }

    fun saveDownloadLyrics(uid: String, trackId: String, recording: LyricsRecording, data: String) = synchronized(this) {
        if (downloadLyricsRecording(uid, trackId)?.key == recording.key) words(uid, trackId).writeText(data)
    }

    private fun pendingAssets(uid: String): Set<String> =
        store.preferences.getStringSet("downloadAssets:$uid", emptySet()).orEmpty()

    private fun prepareDownloadAssets(uid: String, track: Track) {
        val key = uid to track.id
        if (track.id !in pendingAssets(uid) || !activeAssets.add(key)) return
        store.scope.launch {
            try {
                downloadAssets.withPermit {
                    if (store.profile.value?.uid != uid || store.offline || !has(track) || downloadConnection().wait != null) return@withPermit
                    val covered = optional { saveDownloadCover(uid, track) } == true
                    if (store.profile.value?.uid != uid || store.offline || downloadConnection().wait != null) return@withPermit
                    // The lookup now propagates transport failures for retry, whereas a
                    // completed search without words (e.g. instrumental) is not an error.
                    // No empty result is pinned. Opening the player will search again.
                    val lyricsChecked = optional { store.lyrics(track) } != null
                    if (covered && lyricsChecked) synchronized(this@MusicFiles) {
                        store.preferences.edit().putStringSet("downloadAssets:$uid", pendingAssets(uid) - track.id).apply()
                    }
                }
            } finally {
                activeAssets.remove(key)
            }
        }
    }

    private fun resumeDownloadAssets() {
        val uid = user ?: return
        if (store.offline) return
        val remaining = pendingAssets(uid)
        if (remaining.isEmpty()) return
        index(uid).filter { it.id in remaining }.forEach { prepareDownloadAssets(uid, it) }
    }

    private suspend fun saveDownloadCover(uid: String, track: Track): Boolean = withContext(Dispatchers.IO) {
        val cover = track.cover ?: return@withContext true
        val url = coverUrl(cover, 800) ?: return@withContext true
        val file = artwork(uid, cover)
        if (file.isFile) return@withContext true
        val request = ImageRequest.Builder(context).data(url).size(800).allowHardware(false).build()
        val result = context.imageLoader.execute(request) as? SuccessResult ?: return@withContext false
        val bitmap = (result.drawable as? BitmapDrawable)?.bitmap ?: return@withContext false
        val bytes = ByteArrayOutputStream()
        if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 92, bytes)) return@withContext false
        synchronized(this@MusicFiles) {
            if (file.isFile || downloaded(uid, track.id) == null) return@synchronized
            val output = AtomicFile(file)
            val stream = output.startWrite()
            try {
                bytes.writeTo(stream)
                output.finishWrite(stream)
                if (coverIndexUid == uid) savedCoverNames.add(file.name)
            } catch (error: Exception) {
                output.failWrite(stream)
                throw error
            }
        }
        true
    }

    fun hasId(id: String): Boolean {
        val uid = store.profile.value?.uid ?: return false
        if (fileIndexUid == uid && fileIndexReady) {
            val prefix = key(id)
            return EXTENSIONS.any { "$prefix.$it" in audioFileNames }
        }
        return downloaded(uid, id) != null
    }
    fun has(track: Track): Boolean = hasId(track.id)
    fun hasReplacement(track: Track): Boolean {
        val uid = store.profile.value?.uid ?: return false
        if (fileIndexUid == uid && fileIndexReady) {
            val prefix = key(track.id, "local")
            return EXTENSIONS.any { "$prefix.$it" in audioFileNames }
        }
        return local(uid, track.id) != null
    }
    fun selectedVersion(uid: String, id: String) = store.preferences.getString("edition:${digest("$uid:$id")}", "auto") ?: "auto"

    private fun effectiveVersion(uid: String, id: String): String {
        val saved = selectedVersion(uid, id)
        return if (saved == "alternate" && !store.allowsPluginAudio(uid, id)) "auto" else saved
    }

    private fun localAudio(uid: String, id: String, preference: String) =
        preferredLocalAudio(id, preference, { local(uid, id) }, store.personal::bundledFile)

    // Resolving a preloaded neighbour must not replace the active track's binding.
    private val lyricsRecordings = linkedMapOf<Pair<String, String>, LyricsRecording>()

    fun playingLyricsRecording(uid: String, id: String): LyricsRecording? =
        synchronized(lyricsRecordings) { lyricsRecordings[uid to id] }

    private fun rememberLyricsRecording(uid: String, id: String, recording: LyricsRecording) {
        synchronized(lyricsRecordings) {
            lyricsRecordings.remove(uid to id)
            lyricsRecordings[uid to id] = recording
            if (lyricsRecordings.size > 32) lyricsRecordings.remove(lyricsRecordings.keys.first())
        }
    }

    internal fun vocalFile(uid: String, id: String, key: String): File? =
        downloaded(uid, id)?.takeIf { downloadLyricsRecording(uid, id)?.key == key }

    private fun downloadLyricsRecording(uid: String, id: String): LyricsRecording? {
        val file = downloaded(uid, id) ?: return null
        return savedRecording(file, downloadEntries(uid).firstOrNull { it.text("id") == id })
    }

    private fun savedRecording(file: File, row: JSONObject?): LyricsRecording {
        if (row == null) return LyricsRecording.fromFile(file)
        return when (row.text("audioEdition")) {
            AudioEdition.ORIGINAL.name -> LyricsRecording.original
            AudioEdition.ALTERNATE.name -> LyricsRecording.alternate(row.text("audioSourceUrl"), row.text("audioRev"),
                row.optLong("audioDurationMs"))
            else -> LyricsRecording.fromFile(file) // Local or legacy download of unknown provenance.
        }
    }

    private fun alternateLyricsRecording(id: String) = LyricsRecording.alternate(
        store.versions.canonicalAudioUrl(id), store.versions.canonicalAudioRev(id),
        store.versions.canonicalAudioDurationMs(id) ?: 0L)

    fun lyricsRecording(uid: String, id: String, inPlayer: Boolean): LyricsRecording {
        if (inPlayer) playingLyricsRecording(uid, id)?.let { return it }
        else downloadLyricsRecording(uid, id)?.let { return it }
        val preference = effectiveVersion(uid, id)
        localAudio(uid, id, preference)?.let { return LyricsRecording.fromFile(it) }
        val alternate = preference != "original" && store.allowsPluginAudio(uid, id) && store.versions.hasAudio(id)
        return if (alternate) alternateLyricsRecording(id) else LyricsRecording.original
    }

    fun selectVersion(track: Track, value: String) {
        val uid = store.requireUser().uid
        val key = "edition:${digest("$uid:${track.id}")}"
        if (value == "auto") store.preferences.edit().remove(key).apply()
        else store.preferences.edit().putString(key, value).apply()
    }

    fun downloaded(): List<Track> {
        val uid = store.profile.value?.uid ?: return emptyList()
        cachedDownloaded?.takeIf { it.first == uid }?.second?.let { return it }
        return synchronized(this) {
            cachedDownloaded?.takeIf { it.first == uid }?.second?.let { return@synchronized it }
            index(uid).mapNotNull { track -> downloaded(uid, track.id)?.let { track.copy(addedAt = it.lastModified().takeIf { time -> time > 0 }) } }
                .also { cachedDownloaded = uid to it }
        }
    }

    suspend fun diskUsage(): List<Pair<Track, Long>> = withContext(Dispatchers.IO) {
        val uid = store.requireUser().uid
        val countedCovers = hashSetOf<String>()
        downloaded().mapNotNull { track ->
            downloaded(uid, track.id)?.let { file ->
                val coverSize = track.cover?.takeIf(countedCovers::add)?.let { artwork(uid, it).length() } ?: 0
                track to (file.length() + words(uid, track.id).baseFile.length() + coverSize)
            }
        }
    }

    private fun streamCacheFiles() = File(context.cacheDir, "audio").listFiles().orEmpty()
        .flatMap { dir -> dir.listFiles { file -> file.extension in EXTENSIONS }.orEmpty().toList() }

    suspend fun streamCacheSize() = withContext(Dispatchers.IO) { streamCacheFiles().sumOf(File::length) }

    suspend fun clearStreamCache() = withContext(Dispatchers.IO) {
        playbackTransfers.clear()
        streamCache.clear()
        streamCacheFiles().forEach { it.delete() }
    }

    private fun downloadEntries(uid: String): List<JSONObject> = optional {
        JSONArray(store.preferences.getString("downloads:$uid", "[]")).objects()
    }.orEmpty()

    private fun index(uid: String) = downloadEntries(uid).mapNotNull { Track.parse(it) }

    fun updateUploadedMetadata(uid: String, id: String, title: String, artist: String) = synchronized(this) {
        val entries = downloadEntries(uid)
        val entry = entries.firstOrNull { it.text("id") == id } ?: return@synchronized
        val track = Track.parse(entry)?.withUploadedMetadata(title, artist) ?: return@synchronized
        entry.put("title", track.title).remove("version")
        entry.put("artists", track.stored().getJSONArray("artists"))
        store.preferences.edit().putString("downloads:$uid", JSONArray(entries).toString()).apply()
        cachedDownloaded = null
        _revision.value++
    }

    private fun downloadEdition(uid: String, id: String): AudioEdition? {
        return downloadEntries(uid).firstOrNull { it.text("id") == id }?.let { downloadEdition(it) }
    }

    private fun downloadEdition(row: JSONObject): AudioEdition? {
        val value = row.text("audioEdition")
        return AudioEdition.entries.firstOrNull { it.name == value }
    }

    private fun updateIndex(
        uid: String,
        track: Track,
        edition: AudioEdition?,
        sourceUrl: String? = null,
        audioRev: String? = null,
        audioDurationMs: Long? = null,
        format: SavedAudioFormat? = null,
        clearAudioExport: Boolean = false,
    ) = synchronized(this) {
        val entries = downloadEntries(uid)
        val tracks = if (edition == null) {
            entries.filterNot { it.text("id") == track.id }
        } else {
            val row = track.stored().put("audioEdition", edition.name)
            if (clearAudioExport) row.put("clearAudioExport", true)
            format?.writeTo(row)
            if (sourceUrl != null) row.put("audioSourceUrl", sourceUrl)
            if (!audioRev.isNullOrBlank()) row.put("audioRev", audioRev)
            val savedDuration = audioDurationMs?.takeIf { it > 0 } ?: track.duration
            if (savedDuration > 0) row.put("audioDurationMs", savedDuration)
            val existingIdx = entries.indexOfFirst { it.text("id") == track.id }
            if (existingIdx >= 0) {
                entries.toMutableList().apply { set(existingIdx, row) }
            } else {
                listOf(row) + entries
            }
        }
        val assets = if (edition == null) pendingAssets(uid) - track.id else pendingAssets(uid) + track.id
        store.preferences.edit().putString("downloads:$uid", JSONArray(tracks).toString())
            .putStringSet("downloadAssets:$uid", assets).apply()
        cachedDownloaded = null
    }

    private fun deleteAlternateStreamCache(uid: String, id: String) {
        existing(streamDirectory(uid), key(id, "alternate"))?.delete()
        existing(streamDirectory(uid), key(id, "alternate:${store.versions.audioCacheTag(id)}"))?.delete()
    }

    private fun isCurrentReplacement(id: String, row: JSONObject) = currentReplacement(
        row, store.versions.canonicalAudioUrl(id), store.versions.canonicalAudioRev(id),
        store.versions.canonicalAudioDurationMs(id), row.optLong("durationMs"))

    fun syncReplacements() {
        val uid = user ?: store.profile.value?.uid ?: return
        var metaChanged = false
        synchronized(this) {
            val entries = downloadEntries(uid)
            if (entries.isEmpty()) return
            val updatedRows = ArrayList<JSONObject>(entries.size)
            for (row in entries) {
                val track = Track.parse(row)
                if (track == null) {
                    updatedRows.add(row)
                    continue
                }
                val preservedDuration = row.optLong("audioDurationMs", 0L).takeIf { it > 0 } ?: track.duration
                val refreshed = store.versions.refreshTrackMetadata(track)
                val nextRow = if (refreshed != track) {
                    metaChanged = true
                    refreshed.stored().apply {
                        row.text("audioEdition")?.let { put("audioEdition", it) }
                        row.text("audioSourceUrl")?.let { put("audioSourceUrl", it) }
                        row.text("audioRev")?.let { put("audioRev", it) }
                        if (row.optBoolean("clearAudioExport", false)) put("clearAudioExport", true)
                        SavedAudioFormat.read(row)?.writeTo(this)
                        if (preservedDuration > 0) put("audioDurationMs", preservedDuration)
                    }
                } else row
                // Refresh display metadata only. A replacement lives in the revisioned
                // playback cache and must never overwrite a user's saved edition.
                updatedRows.add(nextRow)
            }
            if (metaChanged) {
                store.preferences.edit().putString("downloads:$uid", JSONArray(updatedRows).toString()).apply()
                cachedDownloaded = null
            }
        }
        if (metaChanged) _revision.value++
    }

    fun enqueue(tracks: List<Track>, forExport: Boolean = false) {
        store.requireUser()
        if (store.offline) throw MusicError("Выключите офлайн-режим, чтобы скачать музыку")
        tracks.distinctBy { it.id }.filterNot { it.unavailable }.forEach { track ->
            if (has(track)) {
                if (!forExport || extension(track) != null) return@forEach
                // Only an explicit export may refresh an existing download for
                // a different edition. Keep the old file until the new one validates.
                forcedReplace.add(track.id)
            }
            if (pending.putIfAbsent(track.id, track) == null) setStatus(track, null)
        }
        saveQueue()
        startQueue()
    }

    fun switchUser(uid: String?) {
        if (user == uid) return
        stopQueue()
        cancelFlacExport()
        audioConflict.value = null
        synchronized(lyricsRecordings) { lyricsRecordings.clear() }
        synchronized(formats) { formats.clear() }
        pending.clear()
        forcedReplace.clear()
        playbackTransfers.clear()
        streamCache.clear()
        _status.value = emptyMap()
        user = uid
        coverIndexReady = false
        savedCoverNames.clear()
        coverIndexUid = uid
        val folder = uid?.let { File(accountFolder(it), "covers") }
        val audioDir = uid?.let(::accountFolder)
        coverFolder = folder
        fileIndexReady = false
        audioFileNames.clear()
        cachedDownloaded = null
        fileIndexUid = uid
        if (uid != null && folder != null && audioDir != null) {
            store.scope.launch(Dispatchers.IO) {
                val names = folder.list()
                if (coverIndexUid == uid) {
                    if (names != null) savedCoverNames.addAll(names.asList())
                    coverIndexReady = true
                }
                val audioNames = audioDir.list()
                if (fileIndexUid == uid) {
                    if (audioNames != null) audioFileNames.addAll(audioNames.asList())
                    fileIndexReady = true
                }
                downloaded()
            }
        }
        _paused.value = uid != null && store.preferences.getBoolean("downloadsPaused:$uid", false)
        if (uid != null) {
            val queue = optional { JSONArray(store.preferences.getString("downloadsQueue:$uid", "[]")).objects() }.orEmpty()
            queue.forEach { row ->
                val track = Track.parse(row.obj("track")) ?: return@forEach
                // Do not resume a legacy automatic replacement over a saved file.
                val replace = row.optBoolean("replaceForExport", false)
                if (replace || downloaded(uid, track.id) == null) {
                    val error = row.text("error")
                    if (replace && error == null) forcedReplace.add(track.id)
                    if (error == null) pending[track.id] = track
                    setStatus(track, null, error)
                }
            }
            startQueue()
            store.scope.launch(Dispatchers.IO) { syncReplacements() }
        }
    }

    fun setPaused(value: Boolean) {
        _paused.value = value
        user?.let { store.preferences.edit().putBoolean("downloadsPaused:$it", value).apply() }
        if (value) stopQueue() else startQueue()
    }

    fun updateNetworkPolicy(restart: Boolean = false) {
        if (store.offline || restart) stopQueue()
        if (!store.offline) {
            startQueue()
            resumeDownloadAssets()
            store.scope.launch(Dispatchers.IO) { syncReplacements() }
        }
    }

    fun resumeForegroundQueue() {
        store.scope.launch(Dispatchers.IO) {
            resumeDownloadAssets()
            syncReplacements()
        }
        if (pending.isEmpty() || _paused.value || store.offline) return
        if (job?.isActive == true) startDownloadService() else startQueue()
    }

    private fun startDownloadService() {
        optional { ContextCompat.startForegroundService(context, Intent(context, DownloadService::class.java)) }
    }

    private fun startQueue() {
        val uid = user ?: return
        if (job?.isActive == true || pending.isEmpty() || _paused.value || store.offline) return
        startDownloadService()
        val previous = job
        job = store.scope.launch {
            previous?.join()
            while (isActive && user == uid && pending.isNotEmpty()) {
                val track = pending.values.first()
                if (downloaded(uid, track.id) != null && track.id !in forcedReplace) {
                    pending.remove(track.id)
                    _status.value = _status.value - track.id
                    saveQueue()
                    _revision.value++
                    prepareDownloadAssets(uid, track)
                    continue
                }
                val connection = downloadConnection()
                _networkWait.value = connection.wait
                if (connection.wait != null) {
                    delay(2_000)
                    continue
                }
                var updatedTrack = track
                try {
                    setStatus(track, 0)
                    val limit = store.trafficLimit
                    val quality = store.downloadQuality
                    val context = currentCoroutineContext()
                    withContext(Dispatchers.IO) {
                        val target = directory(uid)
                        val id = key(track.id)
                        val preference = effectiveVersion(uid, track.id)
                        val replacement = localAudio(uid, track.id, preference)
                        val alternatives = if (replacement == null && preference != "original") alternateSources(uid, track.id) else emptyList()
                        if (replacement == null && preference == "alternate" && alternatives.isEmpty()) {
                            throw MusicError("Версия недоступна")
                        }
                        val edition = when {
                            replacement != null -> AudioEdition.LOCAL
                            alternatives.isNotEmpty() -> AudioEdition.ALTERNATE
                            else -> AudioEdition.ORIGINAL
                        }
                        val stream = when (edition) {
                            AudioEdition.ORIGINAL -> originalSource(uid, track.id, quality, limit)
                            AudioEdition.ALTERNATE -> replacementStream(track.id, alternatives, limit)
                            AudioEdition.LOCAL -> null
                        }
                        context.ensureActive()
                        if (limit != store.trafficLimit) throw MusicError("Изменился лимит трафика")
                        val saved = if (replacement != null) {
                            install(target, id) { out -> replacement.inputStream().use { it.copyTo(out) } }
                        } else {
                            fetch(requireNotNull(stream), target, id, connection.wifi) { percent ->
                                context.ensureActive()
                                setStatus(track, percent)
                            }
                        }
                        deleteAlternateStreamCache(uid, track.id)
                        existing(streamDirectory(uid), key(track.id, limit?.let { "cap:$it" } ?: quality))?.delete()
                        updatedTrack = store.versions.refreshTrackMetadata(track)
                        val canonUrl = if (edition == AudioEdition.ALTERNATE) store.versions.canonicalAudioUrl(track.id) else null
                        val canonRev = if (edition == AudioEdition.ALTERNATE) store.versions.canonicalAudioRev(track.id) else null
                        val canonDur = if (edition == AudioEdition.ALTERNATE) {
                            store.versions.canonicalAudioDurationMs(track.id) ?: updatedTrack.duration
                        } else {
                            updatedTrack.duration
                        }
                        // Keep a complete file and its index entry even if cancellation races with the final move.
                        val format = SavedAudioFormat.of(saved.extension, edition, limit?.let { "cap:$it" } ?: quality, stream)
                        updateIndex(uid, updatedTrack, edition, canonUrl, canonRev, canonDur, format,
                            clearAudioExport = stream?.key == null)
                    }
                    forcedReplace.remove(track.id)
                    _status.value = _status.value - track.id
                    _revision.value++
                    prepareDownloadAssets(uid, updatedTrack)
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    val wait = if (error is IOException) downloadConnection().wait else null
                    if (wait != null) {
                        _networkWait.value = wait
                        setStatus(track, null)
                        continue
                    }
                    forcedReplace.remove(track.id)
                    setStatus(track, null, error.message ?: "Не удалось скачать трек")
                }
                pending.remove(track.id)
                saveQueue()
            }
        }
    }

    private fun stopQueue() {
        job?.cancel()
        _networkWait.value = null
        _status.update { old -> old.mapValues { (_, state) -> if (state.percent == null) state else state.copy(percent = null) } }
    }

    fun cancelDownloads() {
        stopQueue()
        pending.clear()
        forcedReplace.clear()
        _status.value = emptyMap()
        _paused.value = false
        user?.let { store.preferences.edit().remove("downloadsPaused:$it").apply() }
        saveQueue()
    }

    fun pauseForSystemTimeout() {
        stopQueue()
        _paused.value = true
        user?.let { store.preferences.edit().putBoolean("downloadsPaused:$it", true).apply() }
    }

    private fun saveQueue() {
        val uid = user ?: return
        val failed = _status.value.values.filter { it.error != null }
        val queue = pending.values.map { DownloadStatus(it) } + failed
        store.preferences.edit().putString("downloadsQueue:$uid", JSONArray(queue.map { entry ->
            JSONObject().put("track", entry.track.stored()).put("error", entry.error)
                .put("replaceForExport", entry.track.id in forcedReplace)
        }).toString()).apply()
    }

    private fun setStatus(track: Track, percent: Int?, error: String? = null) {
        val value = DownloadStatus(track, percent, error)
        _status.update { it + (track.id to value) }
    }

    private data class DownloadConnection(val wifi: Network? = null, val wait: DownloadWait? = null)

    private fun downloadConnection(): DownloadConnection {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val active = manager.activeNetwork
        val capabilities = manager.getNetworkCapabilities(active)
        val hasInternet = capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true &&
            !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
        if (store.wifiOnly) {
            val wifi = hasInternet && capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            return if (wifi) DownloadConnection(wifi = active) else DownloadConnection(wait = DownloadWait.WIFI)
        }
        return DownloadConnection(wait = if (hasInternet) null else DownloadWait.INTERNET)
    }

    fun reconcileCatalogLifecycle(activeTrackIds: Set<String>, trackRedirects: Map<String, String>): List<String> {
        val uid = user ?: store.profile.value?.uid ?: return emptyList()
        val toDownload = mutableListOf<String>()
        var changed = false
        synchronized(this) {
            val entries = downloadEntries(uid)
            if (entries.isEmpty()) return emptyList()
            val allIds = entries.mapNotNull { it.text("id") }.toSet()
            for (row in entries) {
                val track = Track.parse(row) ?: continue
                val id = track.id
                if (local(uid, id) != null) continue
                val newId = trackRedirects[id]
                val orphanedSynthetic = newId == null && store.versions.isSyntheticTrackId(id) && id !in activeTrackIds
                if (newId == null && !orphanedSynthetic) continue
                val removedFile = downloaded(uid, id)
                if (removedFile != null && removedFile.delete()) {
                    audioFileNames.remove(removedFile.name)
                }
                deleteAlternateStreamCache(uid, id)
                words(uid, id).delete()
                updateIndex(uid, track, edition = null)
                pending.remove(id)
                forcedReplace.remove(id)
                _status.update { it - id }
                changed = true
                if (newId != null && newId !in allIds && newId !in toDownload) {
                    toDownload.add(newId)
                }
            }
        }
        if (changed) _revision.value++
        return toDownload
    }

    suspend fun remove(track: Track) {
        val uid = store.requireUser().uid
        withContext(Dispatchers.IO) {
            synchronized(this@MusicFiles) {
                val cover = index(uid).firstOrNull { it.id == track.id }?.cover ?: track.cover
                downloaded(uid, track.id)?.let {
                    if (!it.delete()) throw MusicError("Не удалось удалить загрузку")
                    audioFileNames.remove(it.name)
                }
                updateIndex(uid, track, edition = null)
                cachedDownloaded = null
                words(uid, track.id).delete()
                if (cover != null && index(uid).none { it.cover == cover }) {
                    val artFile = artwork(uid, cover)
                    artFile.delete()
                    if (coverIndexUid == uid && !artFile.isFile) savedCoverNames.remove(artFile.name)
                }
            }
        }
        _revision.value++
    }

    suspend fun replace(track: Track, uri: Uri, expectedUid: String? = null) {
        val uid = store.requireUser().uid
        if (expectedUid != null && expectedUid != uid) throw MusicError("Аккаунт сменился")
        withContext(Dispatchers.IO) {
            if (uri.scheme != "content") throw MusicError("Выберите файл на телефоне")
            install(directory(uid), key(track.id, "local")) { out ->
                val input = context.contentResolver.openInputStream(uri) ?: throw MusicError("Не удалось открыть аудиофайл")
                input.use { src ->
                    var size = 0L
                    val data = ByteArray(65536)
                    while (true) {
                        val n = src.read(data)
                        if (n < 0) break
                        size += n
                        if (size > MAX_FILE_SIZE) throw MusicError("Файл больше 300 МБ")
                        out.write(data,0,n)
                    }
                }
            }
        }
        _revision.value++
    }

    suspend fun removeReplacement(track: Track, forUid: String? = null) {
        val uid = forUid ?: store.requireUser().uid
        withContext(Dispatchers.IO) {
            local(uid, track.id)?.let {
                if (!it.delete()) throw MusicError("Не удалось удалить подмену")
                audioFileNames.remove(it.name)
            }
        }
        _revision.value++
    }

    private fun exportDownload(uid: String, id: String, preference: String): File? {
        val saved = downloaded(uid, id) ?: return null
        // An unpinned catalogue entry is not a usable replacement. Apply the
        // same rule as playback without issuing a network call for exports.
        val alternative = preference != "original" && store.allowsPluginAudio(uid, id) &&
            pinnedAlternatives(id).isNotEmpty()
        return saved.takeIf { matchingExport(preference, alternative, downloadEdition(uid, id), store.offline) }
    }

    suspend fun export(track: Track, target: Uri, expectedExtension: String? = null, preparedFlacOnly: Boolean = false) {
        if (target.scheme != "content" || target.authority.isNullOrBlank()) throw MusicError("Выберите файл через системное меню")
        val uid = store.requireUser().uid
        if (preparedFlacOnly) {
            val prepared = preparedFlac.get()?.takeIf {
                expectedExtension == "flac" && it.uid == uid && it.track == track.id
            } ?: throw MusicError("Срок сохранения истёк. Выберите FLAC заново")
            if (!preparedFlac.compareAndSet(prepared, null)) throw MusicError("Выберите трек заново")
            try {
                withContext(Dispatchers.IO) {
                    if (store.profile.value?.uid != uid || !prepared.file.isFile) throw MusicError("Выберите трек заново")
                    val task = currentCoroutineContext()
                    prepared.file.inputStream().use { input ->
                        val output = context.contentResolver.openOutputStream(target, "wt")
                            ?: throw MusicError("Не удалось открыть файл")
                        output.use {
                            val block = ByteArray(64 * 1024)
                            while (true) {
                                task.ensureActive()
                                if (store.profile.value?.uid != uid) throw MusicError("Аккаунт изменился")
                                val n = input.read(block)
                                if (n < 0) break
                                it.write(block, 0, n)
                            }
                        }
                    }
                }
            } finally {
                prepared.file.delete()
            }
            return
        }
        withContext(Dispatchers.IO) {
            val preference = effectiveVersion(uid, track.id)
            val file = localAudio(uid, track.id, preference) ?: exportDownload(uid, track.id, preference)
                ?: throw MusicError("Сначала скачайте выбранную версию трека")
            verifyExportExtension(file.extension, expectedExtension)
            if (expectedExtension == "flac" && inspectAudio(file)?.flac != true) throw flacUnavailable()
            file.inputStream().use { input ->
                if (store.profile.value?.uid != uid) throw MusicError("Аккаунт изменился")
                val out = context.contentResolver.openOutputStream(target, "wt") ?: throw MusicError("Не удалось открыть файл")
                out.use { output -> input.copyTo(output) }
            }
        }
    }

    fun extension(track: Track): String? {
        val uid = store.profile.value?.uid ?: return null
        val preference = effectiveVersion(uid, track.id)
        // Consult the lightweight archive snapshot here. The actual
        // attachment is verified again when writing the selected document.
        val local = preferredLocalAudio(track.id, preference, { local(uid, track.id) }) { id ->
            PersonalSongs.asset(id)?.takeIf { store.personal.hasBundled(id) }?.let { File(it) }
        }
        return (local ?: exportDownload(uid, track.id, preference))?.extension
    }

    private fun playing(id: String): PlayingSource? {
        val uid = store.profile.value?.uid ?: return null
        return synchronized(formats) { formats[uid to id] }
    }

    fun streamProof(uid: String, id: String) = synchronized(formats) { formats[uid to id]?.proof }
    fun playingFormat(id: String) = playing(id)?.let { it.proof.confirmed?.label ?: it.format }
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun formatReport(id: String, player: androidx.media3.common.Player?, remember: Boolean = false): ConfirmedStream? {
        if (player == null || player.currentMediaItem?.mediaId != id) return null
        val source = playing(id)
        val proof = source?.proof
        val selected = player.selectedAudio(id)?.let { format ->
            val header = format.initializationData.firstNotNullOfOrNull(::flacHeader) ?: proof?.header
            confirmStream(format.sampleMimeType, format.sampleRate, format.channelCount, format.averageBitrate,
                header, proof?.totalBytes ?: 0L, player.duration)
        }
        // A controller snapshot must never write decoder state into a
        // different deck. Only the service remembers a ready selection.
        val report = playingReport(source?.format, selected)
        if (remember) proof?.confirmed = report.takeIf { selected != null }
        return report
    }
    fun playingSource(id: String) = playing(id)?.label
    fun playingReplacement(id: String) = when (playing(id)?.edition) {
        AudioEdition.ALTERNATE, AudioEdition.LOCAL -> true
        else -> false
    }

    fun recordFormat(uid: String, id: String, details: String?, edition: AudioEdition? = null, origin: String? = null) {
        synchronized(formats) {
            formats.remove(uid to id)
            if (store.profile.value?.uid == uid && (details != null || edition != null || origin != null)) {
                val version = when (edition) {
                    AudioEdition.ALTERNATE -> if (store.versions.isCatalogTrack(id)) "Каталог Tune" else "Без цензуры"
                    AudioEdition.LOCAL -> "Личная запись"
                    AudioEdition.ORIGINAL -> "Яндекс Музыка"
                    null -> null
                }
                formats[uid to id] = PlayingSource(details, edition, listOfNotNull(version, origin).joinToString(" · "))
            }
        }
    }

    suspend fun inspectDownloads(): List<Pair<Track, AudioDetails?>> = withContext(Dispatchers.IO) {
        val uid = store.requireUser().uid
        val task = currentCoroutineContext()
        downloaded().map { track ->
            task.ensureActive()
            if (store.profile.value?.uid != uid) throw MusicError("Аккаунт изменился")
            track to downloaded(uid, track.id)?.let(::inspectAudio)
        }
    }

    fun cancelFlacExport() {
        preparedFlac.getAndSet(null)?.file?.delete()
    }

    /** The local FLAC collection is a list of specific downloaded files. Never consult
     * the catalogue or use an edition override to play a different copy by that ID. */
    fun resolveDownloadedFlac(uid: String, track: String): Uri {
        if (store.profile.value?.uid != uid) throw MusicError("Аккаунт изменился", 401)
        val file = downloaded(uid, track) ?: throw flacUnavailable()
        val details = inspectAudio(file)?.takeIf { it.flac } ?: throw flacUnavailable()
        if (store.profile.value?.uid != uid) throw MusicError("Аккаунт изменился", 401)
        recordFormat(uid, track, details.label, downloadEdition(uid, track), "скачано")
        rememberLyricsRecording(uid, track, downloadLyricsRecording(uid, track) ?: LyricsRecording.fromFile(file))
        return Uri.fromFile(file)
    }

    suspend fun prepareFlacExport(track: Track) = withContext(Dispatchers.IO) {
        val uid = store.requireUser().uid
        val task = currentCoroutineContext()
        fun checkUser() {
            task.ensureActive()
            if (store.profile.value?.uid != uid) throw MusicError("Аккаунт изменился")
        }
        cancelFlacExport()
        val folder = File(context.cacheDir, "flac-export").apply { mkdirs() }
        folder.listFiles()?.filter { System.currentTimeMillis() - it.lastModified() > 600_000L }?.forEach { it.delete() }
        val temp = File.createTempFile("audio-", ".part", folder)
        val source = File(folder, UUID.randomUUID().toString())
        try {
            val result = findFlac(uid, track.id, effectiveVersion(uid, track.id), exportSource = source,
                limit = store.trafficLimit, check = ::checkUser)
            checkUser()
            temp.outputStream().buffered().use { writeFlac(result.file, it, ::checkUser) }
            if (inspectAudio(temp)?.flac != true) throw flacUnavailable()
            checkUser()
            val ready = PreparedFlac(uid, track.id, temp)
            preparedFlac.getAndSet(ready)?.file?.delete()
            store.scope.launch(Dispatchers.IO) {
                delay(600_000L)
                if (preparedFlac.compareAndSet(ready, null)) temp.delete()
            }
            Unit
        } catch (e: Throwable) {
            temp.delete()
            throw e
        } finally {
            existing(folder, source.name)?.delete()
        }
    }

    // The main player, preloaded neighbour and crossfade deck share this policy.
    fun resolve(
        uid: String, track: String, forceFile: Boolean, preview: Boolean = false, wave: Boolean = false,
        choice: AudioChoice? = null,
    ): Uri {
        if (store.profile.value?.uid != uid) throw MusicError("Войдите через Яндекс", 401)
        val policy = PlaybackPolicy.resolve(effectiveVersion(uid, track), store.trafficLimit,
            flacMode(wave, store.preferences.getString("waveFlac", "any"), store.preferences.getBoolean("pureAudio", false)),
            choice)
        val preference = policy.preference
        val offline = store.offline
        val limit = policy.limit
        val manual = localAudio(uid, track, preference)
        val alternatives = if (manual != null || preference == "original") emptyList() else alternateSources(uid, track)
        val edition = policy.edition(manual != null, alternatives.isNotEmpty())
        fun resolved(
            uri: Uri, recording: LyricsRecording, origin: String, label: String? = null,
            actual: AudioEdition? = recording.edition,
        ): Uri {
            if (!preview) {
                val details = label ?: if (uri.scheme == "file") uri.path?.let { inspectAudio(File(it))?.label } else null
                recordFormat(uid, track, details, actual, origin)
                rememberLyricsRecording(uid, track, recording)
            }
            return uri
        }
        fun incompatible() = MusicError("Для выбранной версии не подтверждён FLAC", NON_FLAC_REPLACEMENT)
        if (manual != null) {
            val details = inspectAudio(manual)
            if (policy.flac == FlacMode.STRICT && details?.flac != true) throw incompatible()
            return resolved(Uri.fromFile(manual), LyricsRecording.fromFile(manual), "на устройстве", details?.label)
        }
        // A matching download wins before a community redirect or an optional network FLAC probe.
        val download = downloaded(uid, track)?.takeIf { it.length() > 0L }
        val row = download?.let { downloadEntries(uid).firstOrNull { it.text("id") == track } }
        val savedEdition = row?.let { downloadEdition(it) }
        fun saved(file: File) = resolved(Uri.fromFile(file), savedRecording(file, row), "скачано", actual = savedEdition)
        if (download != null && policy.useDownload(edition, savedEdition) {
                row != null && isCurrentReplacement(track, row)
            }) return saved(download)
        if (!offline && preference == "auto" && store.allowsAlternate(uid,track) && policy.flac != FlacMode.STRICT) {
            val other = Community.replacement(track)
            if (other != null) {
                try {
                    val quality = store.streamQuality
                    val directory = streamDirectory(uid)
                    val id = key(track,"edition:$other:$quality:$limit")
                    val recording = LyricsRecording.alternate(null,other,0L)
                    existing(directory,id)?.let { copy ->
                        copy.setLastModified(System.currentTimeMillis())
                        return resolved(Uri.fromFile(copy), recording, "Другое издание Яндекса")
                    }
                    val source = originalSource(uid,other,quality,limit)
                    val url = source.urls.firstOrNull { it.startsWith("https://") }
                    if (url != null && source.key == null && !forceFile) {
                        return resolved(Uri.parse(url), recording,"Другое издание Яндекса",source.labelWithRate())
                    }
                    val copy = playbackFile(uid, source, directory, id)
                    trim(directory,copy)
                    return resolved(Uri.fromFile(copy), recording, "Другое издание Яндекса")
                } catch (error: IOException) {
                    if (error is MusicError && error.status in listOf(401,429)) throw error
                    store.message("Другое издание недоступно. Играет исходная версия")
                }
            }
        }
        // Never allow a verified original FLAC, on disk or online, to win over an active replacement.
        if (policy.probeFlac(edition)) {
            val result = try {
                findFlac(uid, track, if (edition == AudioEdition.ALTERNATE) "alternate" else preference)
            } catch (error: IOException) {
                if (error is MusicError && error.status in listOf(401, 429)) throw error
                if (edition == AudioEdition.ALTERNATE) throw incompatible()
                if (policy.flac == FlacMode.STRICT) throw error
                null
            }
            if (result != null) {
                val saved = result.file == downloaded(uid, track)
                return resolved(Uri.fromFile(result.file), result.recording, if (saved) "скачано" else "FLAC",
                    result.details.label, if (saved) downloadEdition(uid, track) else result.recording.edition)
            }
        }
        val directory = streamDirectory(uid)
        val quality = store.streamQuality
        val originalId = key(track, limit?.let { "cap:$it" } ?: quality)
        val alternateId = key(track, "alternate:${store.versions.audioCacheTag(track)}")
        fun cached(id: String, binding: LyricsRecording): Uri? = existing(directory, id)?.let {
            it.setLastModified(System.currentTimeMillis())
            resolved(Uri.fromFile(it), binding, "кэш")
        }
        val alternate = edition == AudioEdition.ALTERNATE
        if (alternate) {
            cached(alternateId, alternateLyricsRecording(track))?.let { return it }
        } else {
            // Complete files incur no network traffic and are exempt from the cap.
            if (limit != null) {
                for (variant in listOf("verified-flac", "lossless", "hq", "nq", "lq")) {
                    cached(key(track, variant), LyricsRecording.original)?.let { return it }
                }
            }
            cached(originalId, LyricsRecording.original)?.let { return it }
        }
        if (offline) {
            if (download != null && preference == "auto") return saved(download)
            throw MusicError("Включён офлайн-режим")
        }
        if (alternate && alternatives.isEmpty()) throw MusicError("Версия недоступна")
        fun playOriginal(): Uri {
            val info = originalSource(uid, track, quality, limit)
            if (!forceFile && info.key == null) {
                val url = info.urls.firstOrNull { it.startsWith("https://") } ?: throw MusicError("Неверная ссылка на трек")
                return resolved(Uri.parse(url), LyricsRecording.original, "поток", info.labelWithRate())
            }
            val file = playbackFile(uid, info, directory, originalId)
            trim(directory, file)
            return resolved(Uri.fromFile(file), LyricsRecording.original, "поток", inspectAudio(file)?.label ?: info.labelWithRate())
        }
        if (!alternate) return playOriginal()
        // Check a pinned file's byte count before opening any stream. A policy error is not
        // a transport failure and must never enter the automatic fallback path below.
        val info = replacementStream(track, alternatives, limit)
        val file = try {
            playbackFile(uid, info, directory, alternateId)
        } catch (error: IOException) {
            if (preference != "auto" || store.versions.isSyntheticTrackId(track) || choice == AudioChoice.ALLOW_ONCE) throw error
            store.message("Замена недоступна. Играет версия Яндекса")
            if (download != null && savedEdition == AudioEdition.ORIGINAL) return saved(download)
            return cached(originalId, LyricsRecording.original) ?: playOriginal()
        }
        trim(directory, file)
        return resolved(Uri.fromFile(file), alternateLyricsRecording(track), "поток")
    }

    private data class Verified(val file: File, val recording: LyricsRecording, val details: AudioDetails)

    /** Honour a pinned edition. Never infer FLAC from a cached quality request, suffix or MP4 wrapper. */
    private fun findFlac(
        uid: String, track: String, preference: String, exportSource: File? = null, limit: Int? = null,
        check: () -> Unit = {},
    ): Verified {
        val forExport = exportSource != null
        fun checkAccount() {
            check()
            if (uid != store.profile.value?.uid) throw MusicError("Аккаунт изменился", 401)
        }
        fun verify(file: File?, lyrics: () -> LyricsRecording): Verified? {
            file ?: return null
            checkAccount()
            val details = inspectAudio(file)?.takeIf { it.flac } ?: return null
            return Verified(file, lyrics(), details)
        }
        val manual = if (OpenAudio.temporary(track)) OpenAudio.file(context, uid, track)
            else localAudio(uid, track, preference)
        if (manual != null) verify(manual) { LyricsRecording.fromFile(manual) }?.let { return it }
        if (OpenAudio.temporary(track) || preference == "local" || PersonalSongs.personalId(track)) throw flacUnavailable()

        val originalAllowed = preference != "alternate" && !store.versions.isSyntheticTrackId(track)
        val alternatives = if (preference != "original") alternateSources(uid, track) else emptyList()
        val alternateAllowed = alternatives.isNotEmpty()
        val cache = streamDirectory(uid)
        val originalKey = key(track, "verified-flac")
        val alternateKey = key(track, "alternate:" + store.versions.audioCacheTag(track))
        downloaded(uid, track)?.let { file ->
            val row = downloadEntries(uid).firstOrNull { it.text("id") == track } ?: return@let
            val current = when (row.text("audioEdition")) {
                AudioEdition.ORIGINAL.name -> originalAllowed && (!forExport || row.optBoolean("clearAudioExport", false))
                AudioEdition.ALTERNATE.name -> alternateAllowed && isCurrentReplacement(track, row)
                AudioEdition.LOCAL.name -> false // The current local recording was checked above.
                else -> preference == "auto" && !forExport && store.offline
            }
            if (current) verify(file) { downloadLyricsRecording(uid, track) ?: LyricsRecording.fromFile(file) }
                ?.let { return it }
        }
        // A file export must not borrow a stale streaming response.
        if (!forExport) {
            if (alternateAllowed) existing(cache, alternateKey)?.let { file ->
                verify(file) { alternateLyricsRecording(track) }?.let { return it }
                if (!originalAllowed) throw flacUnavailable()
            }
            if (originalAllowed) {
                verify(existing(cache, originalKey)) { LyricsRecording.original }?.let { return it }
                verify(existing(cache, key(track, "lossless"))) { LyricsRecording.original }?.let { return it }
            }
        }
        if (store.offline) throw flacUnavailable()
        val connection = if (forExport) downloadConnection() else DownloadConnection()
        connection.wait?.let { throw MusicError(it.label) }
        fun load(source: Stream, id: String, recording: LyricsRecording): Verified? {
            if (forExport && source.key != null) return null
            if (limit != null && (source.kbps == null || source.kbps > limit)) throw noCappedAudio(limit)
            checkAccount()
            // Keep this transfer isolated from ExoPlayer replacing its cache concurrently.
            val file = if (exportSource != null) {
                fetch(source, requireNotNull(exportSource.parentFile), exportSource.name, connection.wifi) { checkAccount() }
            } else {
                playbackFile(uid, source, cache, id, reuseExisting = false).also { trim(cache, it) }
            }
            return verify(file) { recording }
        }
        var networkError: IOException? = null
        fun tryAlternates(urls: List<String>): Verified? {
            for (url in urls) {
                try {
                    // This is the exact same pinned file for all formats. Reuse it if
                    // the listener subsequently accepts the non-FLAC edition once.
                    val id = alternateKey
                    val existing = if (forExport) null else existing(cache, id)
                    if (existing != null) {
                        verify(existing) { alternateLyricsRecording(track) }?.let { return it }
                        continue
                    }
                    load(replacementStream(track, listOf(url), limit), id, alternateLyricsRecording(track))?.let { return it }
                } catch (error: IOException) {
                    if (error is MusicError && error.status in listOf(401, 429)) throw error
                    networkError = error
                }
            }
            return null
        }
        tryAlternates(alternatives.filter { it.endsWith(".flac", true) })?.let { return it }
        if (originalAllowed) {
            val api = store.api()
            for (transport in if (forExport) listOf("raw") else listOf("raw", "encraw")) {
                checkAccount()
                val reply = try {
                    try {
                        api.file(track, "lossless", transport, onlyFlac = true)
                    } catch (error: MusicError) {
                        if (error.status != 400 && error.status != 200) throw error
                        // Some servers only accept a complete codec preference list.
                        api.file(track, "lossless", transport)
                    }
                } catch (error: MusicError) {
                    if (error.status == 0 || error.status == 401 || error.status == 429 || error.status >= 500) throw error
                    continue
                }
                if (reply.codec != null && reply.codec != "flac" && reply.codec != "flac-mp4") continue
                try {
                    load(reply, originalKey, LyricsRecording.original)?.let { return it }
                } catch (error: IOException) {
                    if (error is MusicError && error.status in listOf(401, 429)) throw error
                    networkError = error
                }
            }
        }
        tryAlternates(alternatives.filterNot { it.endsWith(".mp3", true) || it.endsWith(".flac", true) })
            ?.let { return it }
        throw networkError ?: flacUnavailable()
    }

    // The signed catalogue already has the hash. Avoid parsing every bundled pin
    // on the first shared song, and never fall back to a revoked release URL.
    private fun pinFor(url: String) =
        if (url.startsWith(SharedAudio.PREFIX)) SharedAudio.pin(url) else pins[url]

    fun warmShared(uid: String, track: String, wave: Boolean) {
        val entry = SharedAudio.find(track) ?: return
        if (store.offline || store.trafficLimit != null || store.profile.value?.uid != uid ||
            !store.allowsPluginAudio(uid, track) || downloaded(uid, track) != null) return
        val preference = effectiveVersion(uid, track)
        if (preference == "original" || localAudio(uid, track, preference) != null ||
            flacMode(wave, store.preferences.getString("waveFlac", "any"),
                store.preferences.getBoolean("pureAudio", false)) == FlacMode.STRICT) return
        val directory = streamDirectory(uid)
        val tag = store.versions.audioCacheTag(track)
        if (tag != entry.cacheTag()) return
        val id = key(track, "alternate:$tag")
        if (existing(directory, id) != null || directory.usableSpace < entry.pin.size * 2) return
        val source = replacementStream(track, listOf(entry.url), null)
        if (SharedAudio.find(track) != entry || store.offline || store.trafficLimit != null) return
        // Share the exact in-flight transfer with the player. No playback/lyrics state changes.
        val file = playbackFile(uid, source, directory, id)
        trim(directory, file)
    }

    private fun pinnedAlternatives(id: String) = store.versions.audio(id).filter { pinFor(it)?.id == id }

    private fun alternateSources(uid: String, id: String): List<String> {
        if (!store.allowsPluginAudio(uid, id)) return emptyList()
        store.versions.ensureLoaded(network = !store.offline)
        return pinnedAlternatives(id)
    }

    private fun replacementStream(track: String, urls: List<String>, limit: Int?) =
        cappedReplacement(urls, limit, store.versions.canonicalAudioDurationMs(track)) { pinFor(it)?.size }

    private fun originalSource(uid: String, id: String, quality: String, limit: Int?): Stream {
        if (store.profile.value?.uid != uid) throw MusicError("Войдите через Яндекс", 401)
        if (store.versions.isSyntheticTrackId(id)) throw MusicError("Трек из каталога Tune недоступен")
        val source = streamCache.get(uid, id, quality, limit) {
            val api = store.api()
            if (limit == null) selectOriginalAudio(quality) { transport -> api.file(id, quality, transport) }
            else selectCappedAudio(limit) { tier, transport, mp3 -> api.file(id, tier, transport, onlyMp3 = mp3) }
        }
        if (store.profile.value?.uid != uid) throw MusicError("Аккаунт изменился", 401)
        return source
    }

    private fun playbackFile(uid: String, source: Stream, directory: File, id: String, reuseExisting: Boolean = true): File {
        fun checkAccount() {
            if (store.profile.value?.uid != uid) throw MusicError("Аккаунт изменился", 401)
        }
        checkAccount()
        val file = playbackTransfers.load(File(directory, id), source) {
            // A failed FLAC probe must not reuse a rejected file on the next transport.
            val cached = if (reuseExisting) existing(directory, id) else null
            cached ?: fetch(source, directory, id) { checkAccount() }
        }
        checkAccount()
        return file
    }

    private fun fetch(source: Stream, directory: File, id: String, wifi: Network? = null, progress: (Int) -> Unit = {}): File {
        var last: IOException? = null
        for (address in source.urls) {
            try {
                val pin = pinFor(address)
                if (pin == null && address.startsWith(SharedAudio.PREFIX)) throw IOException("Запись отозвана")
                val connection = if (pin == null) secureConnection(address, wifi) else pin.open(address, wifi)
                try {
                    connection.readTimeout = 40_000
                    if (connection.responseCode !in 200..299) throw MusicError("Сервер не отдал аудиофайл")
                    val total = connection.contentLengthLong
                    if (total > MAX_FILE_SIZE) throw MusicError("Аудиофайл слишком большой")
                    val input = connection.inputStream
                    val audio = try { source.key?.let { CipherInputStream(input, decrypt(it)) } ?: input }
                    catch (error: Exception) { input.close(); throw error }
                    return audio.use {
                        install(directory, id) { output ->
                            val buffer = ByteArray(64 * 1024)
                            val check = pin?.start()
                            var read = 0L
                            while (true) {
                                val count = it.read(buffer)
                                if (count == -1) break
                                read += count
                                if (read > MAX_FILE_SIZE || (pin != null && read > pin.size)) throw MusicError("Аудиофайл слишком большой")
                                check?.update(buffer, 0, count)
                                output.write(buffer, 0, count)
                                progress(if (total > 0) (100 * read / total).toInt().coerceIn(0, 99) else 0)
                            }
                            if (total > 0 && total != read) throw MusicError("Скачивание прервалось")
                            if (address.startsWith(SharedAudio.PREFIX) && SharedAudio.pin(address) != pin) throw IOException("Запись отозвана")
                            if (pin != null && !pin.verify(read,requireNotNull(check))) throw MusicError("Не совпала контрольная сумма аудио")
                        }
                    }
                } finally {
                    connection.disconnect()
                }
            } catch (error: IOException) {
                val reason = error.message
                val notice = reason?.let(::publicPlaybackNotice)
                last = if (notice != null && notice != reason) MusicError(notice, cause = error) else error
            }
        }
        throw last ?: MusicError("Не удалось получить файл трека")
    }

    private fun install(directory: File, id: String, write: (java.io.OutputStream) -> Unit): File {
        val temp = File(directory, ".${UUID.randomUUID()}.part")
        try {
            temp.outputStream().buffered().use(write)
            val ext = temp.inputStream().use { audioExtension(it.readNBytesCompat(12)) }
                ?: throw MusicError("Формат аудиофайла не поддерживается")
            val target = File(directory, "$id.$ext")
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            val trackAudioDir = fileIndexUid?.let(::accountFolder)?.let { directory == it && fileIndexReady } == true
            if (trackAudioDir) audioFileNames.add(target.name)
            EXTENSIONS.filterNot { it == ext }.forEach { otherExt ->
                val stale = File(directory, "$id.$otherExt")
                stale.delete()
                if (trackAudioDir) audioFileNames.remove(stale.name)
            }
            if (trackAudioDir) cachedDownloaded = null
            return target
        } finally {
            temp.delete()
        }
    }

    private fun trim(directory: File, current: File) {
        val files = directory.listFiles { file -> file.extension in EXTENSIONS }.orEmpty()
        var total = files.sumOf(File::length)
        val watch = context.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_WATCH)
        val limit = (if (watch) 64L else 400L) * 1024 * 1024
        for (file in files.sortedBy(File::lastModified)) {
            if (total <= limit) break
            if (file == current) continue
            val bytes = file.length()
            if (file.delete()) total -= bytes
        }
    }

    private companion object {
        val EXTENSIONS = listOf("mp3", "m4a", "flac", "aac", "ogg", "wav")
        const val MAX_FILE_SIZE = 300L * 1024 * 1024
    }
}

private fun java.io.InputStream.readNBytesCompat(size: Int): ByteArray {
    val bytes = ByteArray(size)
    var offset = 0
    while (offset < size) {
        val read = read(bytes, offset, size - offset)
        if (read < 0) break
        offset += read
    }
    return bytes.copyOf(offset)
}

internal fun audioExtension(head: ByteArray): String? {
    fun tag(position: Int, text: String) = head.size >= position + text.length &&
        text.indices.all { head[position + it].toInt() == text[it].code }
    if (head.size < 4) return null
    val b0 = head[0].toInt() and 0xff
    val b1 = head[1].toInt() and 0xff
    return when {
        tag(0, "fLaC") -> "flac"
        tag(4, "ftyp") -> "m4a"
        tag(0, "ID3") -> "mp3"
        tag(0, "OggS") -> "ogg"
        tag(0, "RIFF") && tag(8, "WAVE") -> "wav"
        b0 == 0xff && b1 and 0xf6 == 0xf0 -> "aac"
        b0 == 0xff && b1 and 0xe0 == 0xe0 -> "mp3"
        else -> null
    }
}

internal fun validAudioKey(key: String) = key.length in setOf(32, 48, 64) && key.all { it.digitToIntOrNull(16) != null }

internal fun decrypt(key: String): Cipher {
    if (!validAudioKey(key)) {
        throw MusicError("Яндекс прислал неподдерживаемый ключ аудиофайла")
    }
    val bytes = key.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    return Cipher.getInstance("AES/CTR/NoPadding").apply {
        init(Cipher.DECRYPT_MODE, SecretKeySpec(bytes, "AES"), IvParameterSpec(ByteArray(16)))
    }
}
