package music.tune.android

import android.app.ActivityManager
import android.net.ConnectivityManager
import android.os.PowerManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger

/** The phone and the watch now use the same decoder. The watch only runs it
 * for its own PCM while the lyrics page is visible and resources permit. */
internal object WatchWordSync {
    fun permitsDownload(offline: Boolean, economy: Boolean, metered: Boolean, free: Long) =
        !offline && !(economy && metered) && free >= 192L * 1024 * 1024

    suspend fun listen(store: MusicStore, track: Track, plan: RhythmLyrics,
                       expected: AtomicInteger, changed: () -> Unit) {
        val ctx = store.context
        val uid = store.profile.value?.uid ?: return
        val activity = ctx.getSystemService(ActivityManager::class.java) ?: return
        val memory = ActivityManager.MemoryInfo()
        activity.getMemoryInfo(memory)
        if (memory.lowMemory || memory.availMem < memory.threshold + 160L * 1024 * 1024 ||
            ctx.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true) return
        try {
            val installed = withContext(Dispatchers.IO) { PhoneWordSync.installed(ctx, plan) }
            if (!installed) {
                val network = ctx.getSystemService(ConnectivityManager::class.java) ?: return
                val free = withContext(Dispatchers.IO) { ctx.noBackupFilesDir.usableSpace }
                if (!permitsDownload(store.offline, store.preferences.getBoolean("watch.economy", true),
                        network.isActiveNetworkMetered, free)) return
                PhoneWordSync.ensure(store, plan)
            }
            if (store.profile.value?.uid != uid || !store.preferences.getBoolean("syncWords", true)) return
            val recording = store.files.playingLyricsRecording(uid, track.id)
            fun current() = uid == store.profile.value?.uid &&
                store.files.playingLyricsRecording(uid, track.id)?.key == recording?.key
            VocalSync.listen(store, track.id, recording, plan, expected::get, changed, {},
                { line, time -> if (current()) plan.preview(line, time) }) { line, time ->
                if (current() && plan.detected(line, time)) {
                    changed()
                    true
                } else false
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: LinkageError) {
            // Unsupported native ABI. Keep the lightweight rhythm guide.
        } catch (_: Exception) {
            // Failed model checks and a lost connection must not stop music.
        }
    }
}
