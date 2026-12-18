package music.tune.android

import android.net.ConnectivityManager
import android.os.SystemClock
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** One request per playing edition. A detached view stops waiting, not the shared request. */
internal class PlayingLyrics(private val store: MusicStore) {
    private data class Key(val uid: String, val id: String, val album: String?, val duration: Long,
        val recording: String?, val offline: Boolean, val sources: String, val external: Boolean)
    private data class Pending(val key: Key, val task: Deferred<LyricsText>, val started: Long)
    private var current: Pending? = null
    private var preparation: Job? = null

    private fun key(track: Track): Key? {
        val uid = store.profile.value?.uid ?: return null
        return Key(uid, track.id, track.album?.id, track.duration,
            store.files.playingLyricsRecording(uid, track.id)?.key, store.offline,
            store.externalLyrics.cacheKey, store.externalLyrics.enabled)
    }

    @Synchronized fun invalidate() {
        current?.task?.cancel()
        current = null
    }

    @Synchronized private fun request(track: Track, duration: Long, retry: Boolean): Deferred<LyricsText>? {
        val k = key(track) ?: return null
        val now = SystemClock.elapsedRealtime()
        current?.let {
            if (!retry && it.key == k && !it.task.isCancelled &&
                (!it.task.isCompleted || now - it.started < 12_000)) return it.task
            it.task.cancel()
        }
        val task = store.scope.async(Dispatchers.IO) {
            if (key(track) != k) return@async LyricsText()
            store.lyrics(track, inPlayer = true, playerMs = duration, retry = retry)
        }
        current = Pending(k, task, now)
        return task
    }

    suspend fun load(track: Track, duration: Long, retry: Boolean = false): LyricsText =
        request(track, duration, retry)?.await() ?: LyricsText()

    private fun allowed(track: Track): Boolean {
        if (store.offline || track.isPodcastEpisode || track.uploaded || PersonalSongs.imported(track.id)) return false
        val net = store.context.getSystemService(ConnectivityManager::class.java) ?: return false
        if (net.activeNetwork == null || (net.isActiveNetworkMetered &&
                (store.trafficLimit != null || net.restrictBackgroundStatus == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED))) return false
        if (BuildConfig.IS_WATCH) {
            val info = android.app.ActivityManager.MemoryInfo()
            store.context.getSystemService(android.app.ActivityManager::class.java)?.getMemoryInfo(info) ?: return false
            if (info.lowMemory || net.isActiveNetworkMetered ||
                store.context.getSystemService(android.os.PowerManager::class.java)?.isPowerSaveMode == true) return false
        }
        return true
    }

    fun playing(track: Track?, duration: Long, playing: Boolean) {
        preparation?.cancel()
        synchronized(this) {
            if (current?.key?.let { it.id != track?.id || it.album != track.album?.id } == true) invalidate()
        }
        if (!playing || track == null) return
        val uid = store.profile.value?.uid ?: return
        preparation = store.scope.launch {
            delay(550)
            if (uid != store.profile.value?.uid || optional { allowed(track) } != true) return@launch
            val recording = store.files.playingLyricsRecording(uid, track.id) ?: return@launch
            if (recording.edition == AudioEdition.LOCAL && !PersonalSongs.bundled(track.id)) return@launch
            optional { load(track, duration) }
        }
    }
}
