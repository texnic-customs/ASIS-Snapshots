package music.tune.android

import android.net.Uri
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.AudioAttributes
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class PreviewSpan(val start: Long, val end: Long) {
    companion object {
        fun forDuration(ms: Long): PreviewSpan {
            if (ms <= 0) return PreviewSpan(0, 15_000)
            val length = minOf(ms, 15_000L)
            val start = minOf(ms / 3, ms - length)
            return PreviewSpan(start, start + length)
        }
    }
}

/** Separate short-lived player so sampling an example never replaces the queue,
 * sends radio feedback, or counts as a play or skip for local calibration. */
internal class WavePreview(
    private val host: MainActivity, private val uid: String, private val render: (String?, Boolean) -> Unit,
) : DefaultLifecycleObserver {
    private var loading: Job? = null
    private var player: ExoPlayer? = null
    private var main: Player? = null
    private var resumeId: String? = null
    private var resumeIndex = -1
    private var closed = false
    var id: String? = null
        private set
    var preparing = false
        private set

    private val externalChanges = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) = stop(false)
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (playWhenReady) stop(false)
        }
    }

    init { host.lifecycle.addObserver(this) }

    fun toggle(song: Track) {
        if (closed || host.store.profile.value?.uid != uid) return
        if (id == song.id) return stop()
        val controller = host.controller ?: return host.toast("Плеер ещё подключается")
        if (main == null) {
            main = controller
            controller.addListener(externalChanges)
        }
        releaseSample()
        id = song.id
        preparing = true
        render(id, true)
        loading = host.lifecycleScope.launch {
            val uri = withContext(Dispatchers.IO) {
                optional {
                    if (OpenAudio.temporary(song.id)) Uri.fromFile(OpenAudio.file(host, uid, song.id))
                    else host.store.files.resolve(uid, song.id, forceFile = false, preview = true)
                }
            }
            if (host.store.profile.value?.uid != uid || host.controller !== controller) return@launch stop(false)
            if (uri == null) return@launch fail()
            prepare(uri, PreviewSpan.forDuration(song.duration))
        }
    }

    private fun prepare(uri: Uri, span: PreviewSpan) {
        val sample = ExoPlayer.Builder(host.applicationContext)
            .setAudioAttributes(AudioAttributes.DEFAULT, true)
            .setHandleAudioBecomingNoisy(true)
            .build()
        player = sample
        sample.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (player !== sample) return
                if (state == Player.STATE_ENDED) return stop()
                if (state != Player.STATE_READY || !preparing) return
                val current = main ?: return stop(false)
                if (current !== host.controller || host.store.profile.value?.uid != uid) return stop(false)
                if (current.playWhenReady) {
                    resumeId = current.currentMediaItem?.mediaId
                    resumeIndex = current.currentMediaItemIndex
                    current.pause()
                }
                preparing = false
                render(id, false)
                sample.play()
            }
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (player === sample && !playWhenReady && !preparing) stop(false)
            }
            override fun onPlayerError(error: PlaybackException) {
                if (player !== sample) return
                if (preparing && span.start > 0 && (error.errorCode == PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE ||
                    error.cause is androidx.media3.exoplayer.source.ClippingMediaSource.IllegalClippingException)) {
                    player = null
                    sample.release()
                    prepare(uri, PreviewSpan.forDuration(0))
                } else fail()
            }
        })
        sample.setMediaItem(MediaItem.Builder().setUri(uri)
            .setClippingConfiguration(MediaItem.ClippingConfiguration.Builder()
                .setStartPositionMs(span.start).setEndPositionMs(span.end).build()).build())
        sample.prepare()
    }

    private fun fail() {
        stop()
        host.toast("Не удалось воспроизвести фрагмент")
    }

    private fun releaseSample() {
        loading?.cancel()
        loading = null
        val previous = player
        player = null
        previous?.release()
    }

    fun stop(resume: Boolean = true) {
        val current = main
        current?.removeListener(externalChanges)
        main = null
        releaseSample()
        if (resume && current != null && current === host.controller && resumeId != null &&
            current.currentMediaItemIndex == resumeIndex && current.currentMediaItem?.mediaId == resumeId &&
            !current.playWhenReady && host.store.profile.value?.uid == uid) current.play()
        resumeId = null
        id = null
        preparing = false
        render(null, false)
    }

    fun close() {
        if (closed) return
        closed = true
        host.lifecycle.removeObserver(this)
        stop()
    }

    override fun onStop(owner: LifecycleOwner) = stop(false)
    override fun onDestroy(owner: LifecycleOwner) = close()
}
