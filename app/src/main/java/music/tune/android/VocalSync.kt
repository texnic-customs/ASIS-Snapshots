package music.tune.android

import android.util.AtomicFile
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Bind timing estimates to the actual recording and the exact text, never just the catalog ID. */
internal fun vocalKey(uid: String, id: String, edition: String, plan: RhythmLyrics) = digest(buildString {
    fun field(value: String) { append(value.length).append(':').append(value) }
    field("phrases-220")
    field(uid)
    field(id)
    field(edition)
    field(plan.duration.toString())
    plan.plain.forEach { field(it.text) }
})

internal fun RhythmLyrics.restoreVocals(data: String): Boolean {
    if (anchorCount != 0 || data.length > 16_384) return false
    val before = detectedCount
    data.lineSequence().take(500).forEach {
        val index = it.substringBefore(' ').toIntOrNull() ?: return@forEach
        val time = it.substringAfter(' ', "").toLongOrNull() ?: return@forEach
        detected(index, time)
    }
    return detectedCount != before
}

/** Only confirmed row numbers and timestamps. No text, audio, previews or manual edits. */
internal class VocalMarks private constructor(private val store: MusicStore, private val path: File,
                                             val scanned: Boolean) {
    companion object {
        // Serialize the last write of a background session with the first read in the player.
        @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
        private val disk = Dispatchers.IO.limitedParallelism(1)
        suspend fun open(store: MusicStore, uid: String, id: String, key: String, plan: RhythmLyrics,
                         restored: () -> Unit): VocalMarks {
            val (cache, saved) = withContext(disk) {
                val dir = File(store.context.cacheDir, "vocal-v1")
                val path = File(dir, vocalKey(uid, id, key, plan) + ".marks")
                val data = optional {
                    if (path.length() in 1..16_384L) AtomicFile(path).readFully().decodeToString() else ""
                }
                VocalMarks(store, path, data?.endsWith("\n+") == true) to data
            }
            if (saved != null && plan.restoreVocals(saved)) restored()
            return cache
        }
    }

    fun save(plan: RhythmLyrics, complete: Boolean = scanned) {
        if (plan.anchorCount != 0) return
        val data = plan.confirmedVocals()
        store.scope.launch(disk) {
            optional {
                val file = AtomicFile(path)
                if (data.isEmpty()) {
                    file.delete()
                    return@optional
                }
                val first = !path.exists()
                file.writeText(if (complete) data + "\n+" else data)
                if (first) path.parentFile?.listFiles()?.filter { it.extension == "marks" }
                    ?.sortedByDescending { it.lastModified() }?.drop(128)?.forEach { AtomicFile(it).delete() }
            }
        }
    }
}

/** The live player always takes precedence over preparation. One decoder owns the PCM tap. */
internal object VocalSync {
    private class Session(val uid: String, val id: String, val recording: String?, val plan: RhythmLyrics)
    private val foreground = MutableStateFlow<Session?>(null)
    private val decoder = Mutex()

    /** Called on the player thread, like the callbacks that update the plan. */
    fun forPairedWatch(uid: String, id: String, recording: LyricsRecording?, duration: Long): WatchVocalMarks? {
        val active = foreground.value ?: return null
        if (active.uid != uid || active.id != id || recording?.key != active.recording ||
            recording?.edition == AudioEdition.LOCAL) return null
        return WatchVocalMarks.create(active.plan, duration)
    }

    suspend fun listen(store: MusicStore, id: String, recording: LyricsRecording?, plan: RhythmLyrics,
                       expected: () -> Int, restored: () -> Unit, cacheReady: (VocalMarks?) -> Unit,
                       preview: (Int, Long) -> Unit, apply: (Int, Long) -> Boolean) {
        val uid = store.profile.value?.uid ?: return
        val token = Session(uid, id, recording?.key, plan)
        foreground.value = token
        try {
            val cache = if (recording != null && store.preferences.getBoolean("backgroundWords", false))
                VocalMarks.open(store, uid, id, recording.key, plan, restored) else null
            cacheReady(cache)
            decoder.withLock {
                if (store.profile.value?.uid != uid || foreground.value !== token) return
                PhoneWordSync.follow(store.context, plan, expected, preview) { line, time ->
                    if (apply(line, time) && store.preferences.getBoolean("backgroundWords", false)) cache?.save(plan)
                }
            }
        } finally {
            if (foreground.value === token) foreground.value = null
        }
    }

    suspend fun prepare(store: MusicStore, uid: String, track: Track, duration: Long, position: () -> Long) {
        foreground.collectLatest { owner ->
            if (owner != null) return@collectLatest
            delay(550) // Avoid loading a model for songs skipped immediately.
            if (store.profile.value?.uid != uid) return@collectLatest
            val recording = store.files.playingLyricsRecording(uid, track.id) ?: return@collectLatest
            val source = store.lyrics(track, inPlayer = true, playerMs = duration, localOnly = true)
            if (source.timing != LyricsTiming.PLAIN || source.lines.isEmpty()) return@collectLatest
            val plan = withContext(Dispatchers.IO) {
                val ms = recording.lookupDuration(duration, track.duration)
                RhythmLyrics.create(source.displayLyrics().lines, ms)?.takeIf { PhoneWordSync.installed(store.context, it) }
            } ?: return@collectLatest
            fun current() = store.profile.value?.uid == uid &&
                store.files.playingLyricsRecording(uid, track.id)?.key == recording.key
            if (!current()) return@collectLatest
            val cache = VocalMarks.open(store, uid, track.id, recording.key, plan) {}
            if (cache.scanned && plan.detectedCount > 0 ||
                plan.detectedCount >= plan.plain.indices.count(plan::canAnchor)) return@collectLatest
            // Only already-local bytes from the same edition. Never open a stream or trigger a download.
            val local = withContext(Dispatchers.IO) {
                if (plan.duration > 12 * 60_000L ||
                    store.context.getSystemService(android.os.PowerManager::class.java)?.isPowerSaveMode == true) null
                else (recording.local ?: store.files.vocalFile(uid, track.id, recording.key))?.takeIf { it.isFile }
            }
            decoder.withLock {
                if (foreground.value != null || !current()) return@withLock
                if (local != null) {
                    val complete = optional {
                        PhoneWordSync.follow(store.context, plan, { -1 }, file = local) { line, time ->
                            if (current() && plan.detected(line, time)) cache.save(plan)
                        }
                        true
                    }
                    if (complete == true && current() && plan.detectedCount > 0) {
                        cache.save(plan, complete = true)
                        return@withLock
                    }
                    // A device without a matching decoder can still use the player's PCM.
                }
                coroutineScope {
                    var timeline = plan.timeline(includeWords = false)
                    val expected = AtomicInteger(timeline.lineAt(position()))
                    val clock = launch {
                        while (isActive) {
                            delay(450)
                            expected.set(timeline.lineAt(position()))
                        }
                    }
                    try {
                        PhoneWordSync.follow(store.context, plan, expected::get) { line, time ->
                            if (current() && plan.detected(line, time)) {
                                timeline = plan.timeline(includeWords = false)
                                cache.save(plan)
                            }
                        }
                    } finally {
                        clock.cancel()
                    }
                }
            }
        }
    }
}
