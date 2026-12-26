package music.tune.android

import android.content.ComponentName
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Local wrist playback uses the normal ASIS MediaSession. The watch never needs a live Data Layer
 * connection once signed in. A sleeping display stops UI updates, never playback or radio extension.
 * All controller methods and state reads belong on the main thread.
 */
@OptIn(UnstableApi::class)
internal class WatchEngine(
    private val activity: ComponentActivity,
    private val onChanged: () -> Unit,
    private val onError: (String) -> Unit,
) : DefaultLifecycleObserver, Player.Listener {
    private val store = (activity.application as TuneApp).store
    private val main = ContextCompat.getMainExecutor(activity)
    private val scope = activity.lifecycleScope
    private val handler = Handler(Looper.getMainLooper())
    private var future: ListenableFuture<MediaController>? = null
    private var controller: MediaController? = null
    private var pending: ((MediaController) -> Unit)? = null
    private var account: String? = store.profile.value?.uid
    private val waveReturn = WaveReturn()
    private var loading: Job? = null
    private var rating: Job? = null
    private var started = false
    private var destroyed = false
    private var notifyPosted = false
    private var savingData = store.preferences.getBoolean("watch.economy", true)
    private val notifyUi = Runnable {
        notifyPosted = false
        if (started && !destroyed) onChanged()
    }

    private fun canRelease(): Boolean {
        val player = controller ?: return false
        return WatchEnginePolicy.releaseController(started, loading?.isActive == true || pending != null,
            player.playWhenReady, player.playbackState == Player.STATE_ENDED)
    }

    private val releaseIdle = Runnable { if (canRelease()) disconnect() }

    val state: WatchEngineState
        get() {
            val user = store.profile.value?.uid
            val player = controller?.takeIf { user != null && user == account && it.isConnected }
            val item = player?.currentMediaItem
            val track = QueueItems.track(item)
            val duration = WatchEnginePolicy.duration(player?.duration ?: 0L, track?.duration ?: 0L)
            val buffering = player?.playbackState == Player.STATE_BUFFERING && player.playWhenReady
            return WatchEngineState(
                ready = player != null,
                signedIn = user != null,
                busy = loading?.isActive == true || pending != null,
                playing = player?.isPlaying == true || buffering,
                buffering = buffering,
                track = track,
                source = QueueItems.context(item).name,
                liked = track != null && track.id in store.likes.value,
                disliked = track != null && track.id in store.dislikes.value,
                positionMs = WatchEnginePolicy.position(player?.currentPosition ?: 0L, duration),
                durationMs = duration,
                economy = savingData,
            )
        }

    init {
        val quality = WatchEnginePolicy.quality(savingData)
        if (store.streamQuality != quality) store.streamQuality = quality
        // The shared phone default runs a second decoder and preloads two sources.
        // Use the ordinary Media3 queue on the watch, even with economy turned off.
        if (store.preferences.getInt("crossfade", -1) != 0) {
            store.preferences.edit().putInt("crossfade", 0).apply()
        }
        activity.lifecycle.addObserver(this)
        scope.launch {
            store.profile.collect { profile ->
                if (account != profile?.uid) {
                    waveReturn.clear()
                    cancelPending()
                    rating?.cancel()
                    disconnect()
                    account = profile?.uid
                    if (started) connect()
                }
                changed()
            }
        }
        scope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { store.likes.collect { changed() } }
                launch { store.dislikes.collect { changed() } }
            }
        }
    }

    private fun changed() {
        // A delayed connection, a failed start or a headset pause can leave the
        // session idle after onStop. Do not release from inside a Media3 event.
        if (!started && !destroyed && canRelease()) {
            handler.removeCallbacks(releaseIdle)
            handler.post(releaseIdle)
        }
        if (!started || destroyed || notifyPosted) return
        notifyPosted = true
        handler.post(notifyUi)
    }

    private fun error(message: String) {
        if (started && !destroyed) onError(message)
    }

    override fun onStart(owner: LifecycleOwner) {
        started = true
        handler.removeCallbacks(releaseIdle)
        connect()
        changed()
    }

    override fun onStop(owner: LifecycleOwner) {
        started = false
        handler.removeCallbacks(notifyUi)
        notifyPosted = false
        // Do not keep an idle service alive solely for a background remote.
        // Active audio and a requested start must survive the screen going dark.
        releaseIdle.run()
    }

    override fun onDestroy(owner: LifecycleOwner) {
        destroyed = true
        handler.removeCallbacks(releaseIdle)
        waveReturn.clear()
        handler.removeCallbacks(notifyUi)
        cancelPending()
        rating?.cancel()
        disconnect()
        owner.lifecycle.removeObserver(this)
    }

    override fun onEvents(player: Player, events: Player.Events) = changed()

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        mediaItem?.mediaId?.let(waveReturn::played)
    }

    private fun disconnect() {
        controller?.removeListener(this)
        controller = null
        val old = future
        future = null
        if (old != null) MediaController.releaseFuture(old)
    }

    private fun connect() {
        val uid = account ?: return
        if (destroyed || future != null || store.profile.value?.uid != uid) return
        val token = SessionToken(activity, ComponentName(activity, PlaybackService::class.java))
        val next = MediaController.Builder(activity.applicationContext, token)
            .setListener(object : MediaController.Listener {
                override fun onDisconnected(controller: MediaController) {
                    if (this@WatchEngine.controller !== controller) return
                    disconnect()
                    changed()
                }
            }).buildAsync()
        future = next
        next.addListener({
            if (next !== future || destroyed) return@addListener
            if (store.profile.value?.uid != uid) {
                pending = null
                disconnect()
                return@addListener
            }
            try {
                val player = next.get()
                check(player.isConnected)
                controller = player
                player.addListener(this)
                val run = pending
                pending = null
                run?.invoke(player)
            } catch (_: Exception) {
                pending = null
                disconnect()
                error("Плеер часов недоступен. Повторите ещё раз")
            }
            changed()
        }, main)
    }

    private fun cancelPending() {
        val job = loading
        loading = null
        pending = null
        job?.cancel()
        changed()
    }

    private fun withPlayer(block: (MediaController) -> Unit) {
        if (destroyed) return
        if (account == null || account != store.profile.value?.uid) {
            error("Войдите с телефона")
            return
        }
        val player = controller
        if (player != null && player.isConnected) block(player)
        else {
            if (player != null) disconnect()
            pending = block
            connect()
        }
        changed()
    }

    /** The service owns the remainder of this radio session, including skips while the UI is hidden. */
    fun wave() {
        if (loading?.isActive == true) return
        val uid = account ?: return error("Войдите с телефона")
        cancelPending()
        if (store.profile.value?.uid != uid || destroyed) return
        val key = store.waveReturnKey(uid)
        // Only consume the previous session when returning from another source.
        // A second tap while listening to radio still requests a fresh wave.
        val current = controller?.takeIf { it.isConnected }?.currentMediaItem
        if (store.offline || current == null || QueueItems.context(current).wave != null) waveReturn.clear()
        val resume = waveReturn.take(key, SystemClock.elapsedRealtime(), current?.mediaId) {
            it.id !in store.dislikes.value && store.canPlay(it)
        }
        if (resume != null) {
            val source = PlayContext("radio", WatchEnginePolicy.STATION, WatchEnginePolicy.WAVE, resume.session)
            queue(resume.tracks, 0, source, key, resumed = true)
            return
        }
        connect()
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val seeds = listOf(WatchEnginePolicy.STATION)
                val wave = store.online { startWave(seeds + key.seeds) }
                currentCoroutineContext().ensureActive()
                if (uid != store.profile.value?.uid) return@launch
                val source = PlayContext("radio", seeds.single(), WatchEnginePolicy.WAVE, wave.session)
                var batch = store.withPersonalWave(source, wave.tracks)
                var songs = WatchEnginePolicy.playable(batch, store::canPlay)
                if (songs.isEmpty()) {
                    val more = store.online { waveMore(wave.session, PersonalWave.remoteQueue(wave.tracks)) }
                    batch = store.withPersonalWave(source, more)
                    songs = WatchEnginePolicy.playable(batch, store::canPlay)
                }
                currentCoroutineContext().ensureActive()
                if (uid != store.profile.value?.uid) return@launch
                if (songs.isEmpty()) return@launch error("Волна не нашла треков")
                queue(songs, 0, source, key)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (loading === currentCoroutineContext()[Job] && uid == account) error(WatchEnginePolicy.error(e))
            } finally {
                if (loading === currentCoroutineContext()[Job]) {
                    loading = null
                    changed()
                }
            }
        }
        loading = job
        job.start()
        changed()
    }

    suspend fun transfer(link:WatchLink,toPhone:Boolean) = request { uid ->
        val p=controller?.takeIf{it.isConnected} ?: throw MusicError("Откройте плеер часов")
        if(toPhone){
            val info=QueueHandoff.snapshot(p) ?: throw MusicError("Нужен трек каталога",404)
            link.move("movePlay",info)
            waveReturn.clear()
            p.pause()
        }else{
            val info=link.move("moveRead") ?: throw MusicError("Очередь недоступна",404)
            val ready=info.resolve(store)
            if(controller!==p || !p.isConnected || store.profile.value?.uid!=uid) throw MusicError("Связь прервана")
            val last=link.move("movePause",expected=info.current) ?: throw MusicError("Трек изменился",404)
            if(controller!==p || !p.isConnected || store.profile.value?.uid!=uid) throw MusicError("Связь прервана")
            cancelPending()
            waveReturn.clear()
            ready.start(p,last.ms,last.playing)
        }
    }

    fun play(tracks: List<Track>, index: Int, source: String) {
        cancelPending()
        val (songs, start) = WatchEnginePolicy.queue(tracks, index, store::canPlay)
            ?: return error("Трек недоступен")
        val context = when (source) {
            "Мне нравится" -> PlayContext("playlist", account?.let { "$it:3" }, source)
            "Поиск" -> PlayContext("search", name = source)
            else -> PlayContext(name = source)
        }
        queue(songs, start, context)
    }

    private fun queue(
        tracks: List<Track>, index: Int, source: PlayContext,
        waveKey: WaveReturn.Key? = null, resumed: Boolean = false
    ) {
        val uid = account ?: return
        withPlayer { player ->
            if (store.profile.value?.uid != uid) return@withPlayer
            if (waveKey != null) {
                source.wave?.let { waveReturn.started(it, waveKey) }
            } else {
                val previous = QueueItems.context(player.currentMediaItem)
                if (previous.wave != null) {
                    val first = player.currentMediaItemIndex + 1
                    val remaining = (first until minOf(first + 12, player.mediaItemCount)).asSequence()
                        .map(player::getMediaItemAt)
                        .filter { QueueItems.nextToken(it) == null && QueueItems.context(it) == previous }
                        .mapNotNull(QueueItems::track)
                    waveReturn.leaveWatchQueue(previous, SystemClock.elapsedRealtime(), remaining)
                }
                waveReturn.played(tracks[index].id)
            }
            player.shuffleModeEnabled = false
            player.repeatMode = Player.REPEAT_MODE_OFF
            player.setMediaItems(tracks.map { QueueItems.make(it, source) }, index, 0L)
            player.prepare()
            player.play()
            if (!resumed) source.wave?.let { session ->
                store.scope.launch {
                    if (store.profile.value?.uid == uid) optional { store.online { waveFeedback(session, "radioStarted") } }
                }
            }
        }
    }

    fun toggle() {
        if (loading?.isActive == true) {
            pause()
            return
        }
        withPlayer { player ->
            when {
                player.currentMediaItem == null -> wave()
                player.isPlaying || (player.playWhenReady && player.playbackState == Player.STATE_BUFFERING) -> player.pause()
                else -> {
                    if (player.playbackState == Player.STATE_ENDED) player.seekTo(0L)
                    if (player.playbackState == Player.STATE_IDLE) player.prepare()
                    player.play()
                }
            }
        }
    }

    fun pause() {
        waveReturn.clear()
        cancelPending()
        if (account != null) withPlayer {
            it.pause()
            // Switching to the remote should also stop buffering over cellular.
            // Unlike stop() below, retain the current item and resume position.
            if (it.playbackState != Player.STATE_IDLE) it.stop()
        }
    }

    fun stop() {
        waveReturn.clear()
        cancelPending()
        if (account != null) withPlayer {
            it.stop()
            it.clearMediaItems()
        }
    }

    fun next() {
        cancelPending()
        withPlayer { player ->
            when {
                player.hasNextMediaItem() -> player.seekToNextMediaItem()
                QueueItems.context(player.currentMediaItem).let { it.wave != null || it.kind == "album" } ->
                    player.sendCustomCommand(SessionCommand(QueueItems.EXTEND_WAVE, Bundle.EMPTY), Bundle.EMPTY)
                else -> wave()
            }
        }
    }

    fun previous() {
        cancelPending()
        withPlayer { player ->
            if (player.hasPreviousMediaItem()) player.seekToPreviousMediaItem()
            else if (player.currentMediaItem != null) player.seekTo(0L)
        }
    }

    fun seekTo(positionMs: Long) {
        val player = controller ?: return
        if (player.currentMediaItem != null && player.isCurrentMediaItemSeekable)
            player.seekTo(WatchEnginePolicy.position(positionMs, state.durationMs))
    }

    fun rate(dislike: Boolean = false) {
        if (rating?.isActive == true) return
        val uid = account ?: return
        val selected = state.track ?: return
        rating = scope.launch {
            try {
                val add = store.rate(selected, dislike)
                if (dislike && add && uid == store.profile.value?.uid && state.track?.id == selected.id &&
                    state.playing && QueueItems.context(controller?.currentMediaItem).wave != null) next()
                changed()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (uid == account) error(WatchEnginePolicy.error(e))
            }
        }
    }

    fun economy(enabled: Boolean) {
        if (enabled == savingData) return
        savingData = enabled
        store.preferences.edit().putBoolean("watch.economy", enabled)
            .putString("streamQuality", WatchEnginePolicy.quality(enabled)).apply()
        changed()
    }

    private suspend fun <T> request(block: suspend (String) -> T): T {
        val uid = store.requireUser().uid
        val value = block(uid)
        currentCoroutineContext().ensureActive()
        if (uid != store.profile.value?.uid) throw MusicError("Аккаунт сменился")
        return value
    }

    suspend fun refreshAccount() = request { store.refreshAccount(); Unit }

    suspend fun liked(): List<Track> = request { uid ->
        // Fetch metadata only for the most recent page, not every track in a large collection.
        val entries = store.online { likedEntries(uid) }.take(WatchEnginePolicy.TRACK_LIMIT)
        if (entries.isEmpty()) return@request emptyList()
        val songs = loadLikedTrackPages(entries, null) { ids ->
            if (uid != store.profile.value?.uid) throw MusicError("Аккаунт сменился")
            store.online { tracks(ids) }
        }
        WatchEnginePolicy.playable(songs, store::canPlay)
    }

    suspend fun playlists(): List<Card> = request {
        if (store.ownPlaylists.value.isEmpty() && store.savedPlaylists.value.isEmpty()) store.refreshAccount()
        WatchEnginePolicy.playlists(store.ownPlaylists.value, store.savedPlaylists.value)
    }

    suspend fun playlist(card: Card): List<Track> = request { uid ->
        if (card.kind != Kind.PLAYLIST || card.owner.isNullOrBlank()) throw MusicError("Плейлист недоступен")
        if (card.id == "3" && card.owner == uid) return@request liked()
        val tracks = withContext(Dispatchers.IO) { store.details(card).tracks }
        WatchEnginePolicy.playable(tracks, store::canPlay)
    }

    suspend fun search(query: String): List<Track> = request {
        WatchEnginePolicy.playable(store.mediaSearch(query), store::canPlay)
    }

    suspend fun lyrics(retry: Boolean): LyricsText = request {
        val current = state
        val song = current.track ?: return@request LyricsText()
        val text = store.playingLyrics.load(song, current.durationMs, retry)
        if (state.track?.id != song.id) return@request LyricsText()
        text.displayLyrics()
    }
}
