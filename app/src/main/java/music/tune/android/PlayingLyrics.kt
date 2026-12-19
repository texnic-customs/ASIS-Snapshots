package music.tune.android

import android.net.ConnectivityManager
import android.os.SystemClock
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal data class PlayingLyricsKey(val uid: String, val id: String, val album: String?, val duration: Long,
    val recording: String?, val length: Long, val offline: Boolean, val sources: String, val external: Boolean) {
    fun matches(next: PlayingLyricsKey?): Boolean = next != null &&
        (length == next.length || (length > 0 && next.length > 0 && !lyricsDurationChanged(length, next.length))) &&
        this == next.copy(length = length)
}

/** One request per playing edition. A detached view stops waiting, not the shared request. */
internal class PlayingLyrics(private val store: MusicStore) {
    private data class Pending(val key: PlayingLyricsKey, val task: Deferred<LyricsText>, val started: Long)
    private var current: Pending? = null
    private var preparation: Job? = null

    private fun key(track: Track, duration: Long): PlayingLyricsKey? {
        val uid = store.profile.value?.uid ?: return null
        val recording = store.files.playingLyricsRecording(uid, track.id)
        return PlayingLyricsKey(uid, track.id, track.album?.id, track.duration,
            recording?.key, recording?.lookupDuration(duration,track.duration) ?: duration, store.offline,
            store.externalLyrics.cacheKey, store.externalLyrics.enabled)
    }

    @Synchronized fun invalidate() {
        current?.task?.cancel()
        current = null
    }

    @Synchronized private fun request(track: Track, duration: Long, retry: Boolean): Deferred<LyricsText>? {
        val k = key(track, duration) ?: return null
        val now = SystemClock.elapsedRealtime()
        current?.let {
            if (!retry && it.key.matches(k) && !it.task.isCancelled &&
                (!it.task.isCompleted || now - it.started < 12_000)) return it.task
            it.task.cancel()
        }
        val task = store.scope.async(Dispatchers.IO) {
            if (!k.matches(key(track,duration))) return@async LyricsText()
            val result = store.lyrics(track, inPlayer = true, playerMs = duration, retry = retry)
            if (k.matches(key(track,duration))) result else LyricsText()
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
            if (current?.key?.matches(track?.let { key(it,duration) }) == false) invalidate()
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
