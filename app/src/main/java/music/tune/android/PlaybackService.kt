package music.tune.android

import android.app.PendingIntent
import android.content.Intent
import android.content.SharedPreferences
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.media3.exoplayer.upstream.DefaultAllocator
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.DefaultAudioTrackBufferSizeProvider
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.ShuffleOrder
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaConstants
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.LibraryResult
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.SettableFuture
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal object QueueItems {
    const val SWIPE_PREVIOUS = "tune.swipePrevious"
    const val SLEEP = "tune.sleep"
    const val EXTEND_WAVE = "tune.wave.next"
    const val AFTER_TRACK = "tune.wave.after"
    const val RELOAD_VERSION = "tune.track.reload"
    const val LIKE = "tune.track.like"
    const val DISLIKE = "tune.track.dislike"
    private const val TRACK = "tune.track"
    private const val CONTEXT = "tune.context"
    private const val NEXT = "tune.next.token"
    private val nextOrder = PlayNextOrder()
    private val trackCache = object : LinkedHashMap<String, Track>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Track>?) = size > 16
    }
    private val contextCache = object : LinkedHashMap<String, PlayContext>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, PlayContext>?) = size > 16
    }

    fun nextItem(track: Track) = make(track, PlayContext(name = "Очередь"), nextToken = UUID.randomUUID().toString())
    fun nextToken(item: MediaItem?) = item?.mediaMetadata?.extras?.getString(NEXT)

    fun nextInsertion(player: Player): Int =
        nextOrder.insertionIndex(player.currentMediaItemIndex, player.mediaItemCount) { nextToken(player.getMediaItemAt(it)) }

    fun nextSnapshot(index: Int, queue: List<MediaItem>): List<String?> {
        val tokens = queue.map(::nextToken)
        nextOrder.reconcile(index, tokens)
        return tokens.map(nextOrder::stored)
    }

    // A manual insertion has its own playback context. At the end of a wave or
    // album resume its source, without reporting the inserted song as a recommendation.
    fun continuation(player: Player): PlayContext {
        var index = player.currentMediaItemIndex
        var item = player.currentMediaItem
        while (item != null && index > 0 && nextToken(item) != null) {
            item = player.getMediaItemAt(--index)
        }
        return context(item)
    }

    fun make(track: Track, source: PlayContext, uid: String? = null, nextToken: String? = null): MediaItem {
        val data = Bundle().apply {
            if (nextToken != null) putString(NEXT, nextToken)
            putString(TRACK, track.stored().toString())
            putString(CONTEXT, JSONObject().put("kind", source.kind).put("name", source.name)
                .put("item", source.item).put("wave", source.wave).put("color", source.color).toString())
        }
        val builder = MediaItem.Builder().setMediaId(track.id).setMediaMetadata(MediaMetadata.Builder()
            .setTitle(track.title).setArtist(track.artistText).setAlbumTitle(track.album?.title)
            .setArtworkUri(mediaArtwork(track.cover, 600)).setIsPlayable(true).setIsBrowsable(false)
            .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC).setExtras(data).build())
        if (uid != null) builder.setUri(Uri.Builder().scheme("tune-audio").authority("track")
            .appendPath(uid).appendPath(track.id).apply {
                // A one-play allowance must not apply to a duplicate ID preloading later in the queue.
                appendQueryParameter("play", UUID.randomUUID().toString())
                if (source.kind == "radio" || source.kind == "local-flac") appendQueryParameter("source", source.kind)
            }.build())
        return builder.build()
    }

    fun track(item: MediaItem?): Track? {
        val raw = item?.mediaMetadata?.extras?.getString(TRACK) ?: return null
        synchronized(trackCache) { trackCache[raw] }?.let { return it }
        return optional { Track.parse(JSONObject(raw)) }?.also { parsed ->
            synchronized(trackCache) { trackCache[raw] = parsed }
        }
    }

    fun context(item: MediaItem?): PlayContext {
        val raw = item?.mediaMetadata?.extras?.getString(CONTEXT) ?: return PlayContext()
        synchronized(contextCache) { contextCache[raw] }?.let { return it }
        return (optional {
            val data = JSONObject(raw)
            PlayContext(data.text("kind") ?: "various", data.text("item"), data.text("name").orEmpty(), data.text("wave"), data.text("color"))
        } ?: PlayContext()).also { parsed ->
            synchronized(contextCache) { contextCache[raw] = parsed }
        }
    }
}

@OptIn(UnstableApi::class)
class PlaybackService : MediaLibraryService(), Player.Listener {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val store get() = (application as TuneApp).store
    private val waveMix by lazy { WaveMix(store) }
    private lateinit var player: ExoPlayer
    private var session: MediaLibrarySession? = null
    private var activeUser: String? = null
    private var autoSession: AutoLibrary? = null
    private val car get() = autoSession ?: AutoLibrary(store, activeUser) {
        QueueItems.track(player.currentMediaItem)
    }.also { autoSession = it }
    private class WaveExtension(val session: String, var playNext: Boolean, var manual: WaveProgress.Next?) {
        lateinit var job: Job
    }
    private var extension: WaveExtension? = null
    private var albumRequest: Job? = null
    private var snapshot: Job? = null
    private var sleep: Job? = null
    private val sleepArmed get() = store.sleepTimer.value.let { it.afterTrack && it.stopAtMs == null }
    private var listen: Listen? = null
    private var startedAt: Long? = null
    private var nextCommand: WaveProgress.Next? = null
    @Volatile private var effects = PcmTuning()
    private var levels: Job? = null
    private var normalizing = false
    // Keep track loudness independent of the player's master, including at mute.
    private var trackGain = 1f
    private var masterGain = 1f
    @Volatile private var boostEnabled = false
    private var boostedOutput: Int? = null

    private fun updateBoost() {
        if (BuildConfig.IS_WATCH) return
        val requested = store.preferences.getBoolean(OutputBoost.KEY, false)
        val output = if (requested && !pureAudio) PlayingOutputs.current()?.id else null
        boostedOutput = output
        boostEnabled = output != null
        if (requested && output == null) store.preferences.edit().remove(OutputBoost.KEY).apply()
    }

    private fun checkBoostRoute(playing: Boolean) {
        val expected = boostedOutput ?: return
        val actual = if (playing) PlayingOutputs.current()?.id else null
        boostEnabled = actual == expected
        if (actual != null && !boostEnabled) {
            store.preferences.edit().remove(OutputBoost.KEY).apply()
            store.message("Сменился аудиовыход. Усиление выключено")
        }
    }
    private var crossfade: Crossfade? = null
    private var resumeWave: Job? = null
    private val connectivity get() = getSystemService(ConnectivityManager::class.java)
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) scope.launch { restoreOnlineWave() }
        }
    }
    @Volatile private var forceFile: String? = null
    @Volatile private var onePlay: Pair<Uri, AudioChoice>? = null
    @Volatile private var activeTrackId: String? = null
    // Keep only the most recent playback resolutions. Album analysis can then
    // reuse the exact edition prebuffered by Media3, including local FLAC,
    // without calling the resolver a second time just to learn its URI.
    private val openedAudio = object : LinkedHashMap<Uri, Uri>(8, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Uri, Uri>?) = size > 6
    }

    private fun localDjOnly() = store.offline || store.trafficLimit != null ||
        optional { connectivity.isActiveNetworkMetered } != false

    private suspend fun djSource(item: MediaItem, uid: String, track: Track, album: Boolean, keep: () -> Boolean): Uri? {
        val key = item.localConfiguration?.uri ?: return null
        if (album || localDjOnly()) {
            // The caller cancels this wait at the preparation deadline.
            while (keep() && uid == store.profile.value?.uid) {
                val uri = synchronized(openedAudio) { openedAudio[key] }
                if (uri != null) return uri
                if (!album) return null
                delay(160)
            }
            return null
        }
        return resolveAudio(uid, track.id, QueueItems.context(item).kind,
            onePlay?.takeIf { it.first == key }?.second, analysis = true)
    }
    private lateinit var musicHaptics: MusicHaptics
    private val pureAudio get() = store.preferences.getBoolean("pureAudio", false)
    private var flacSkips = 0
    private var vocalPreparation: Job? = null

    private fun prepareVocals() {
        store.playingLyrics.playing(QueueItems.track(player.currentMediaItem), player.duration, player.isPlaying)
        vocalPreparation?.cancel()
        vocalPreparation = null
        if (BuildConfig.IS_WATCH || !player.isPlaying ||
            !store.preferences.getBoolean("backgroundWords", false) ||
            !store.preferences.getBoolean("syncWords", true)) return
        val uid = activeUser ?: return
        val track = QueueItems.track(player.currentMediaItem)?.takeUnless { it.isPodcastEpisode } ?: return
        vocalPreparation = scope.launch {
            try {
                optional { VocalSync.prepare(store, uid, track, player.duration) { player.currentPosition } }
            } catch (_: LinkageError) {
                // Missing native support only disables preparation, never audio playback.
            }
        }
    }

    private val delayMonitor by lazy { DelayMonitor(store) }
    @Volatile private var carStartupEnabled = false
    private val settingsListener = SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
        if (key == null || key == CarDisplay.ENABLED) carStartupEnabled = prefs.getBoolean(CarDisplay.ENABLED, false)
        if (key == null || key == OutputBoost.KEY || key == "pureAudio") updateBoost()
        if (key == PreviousPress.KEY) previousPress.reset()
        if (key == "pureAudio" || key?.startsWith("studio.") == true || key?.startsWith("delay2.") == true) delayMonitor.update(true)
        if (key == "pureAudio" || key == "waveFlac" || key == "alternate" || key == "catalog" ||
            key == "streamQuality" || key?.startsWith(TRAFFIC_KEY) == true) {
            clearAudioChoice()
            flacSkips = 0
            // Re-resolve the current and pre-buffered media sources; a lossy track
            // must not keep playing underneath a newly selected strict policy.
            if (player.currentMediaItem != null && player.playbackState != Player.STATE_ENDED &&
                (player.playbackState != Player.STATE_IDLE || player.playerError != null)) reloadSource()
        }
        when {
            key == "pureAudio" -> {
                delayMonitor.update(true)
                effects = SoundSettings.tuning(store.preferences)
                musicHaptics.update(effects)
                crossfade?.settingsChanged()
                speed()
                volume(QueueItems.track(player.currentMediaItem))
            }
            key == "equalizer" || key == "eqEnabled" || key == "preamp" || key == "reverb" ||
                key == "eightD" || key == "eightDMode" || key == "eightDPeriod" ||
                key == "eightDSmoothness" || key == "eightDDepth" || key == "eightDSensitivity" ||
                key == "haptics" || key == "hapticsMode" || key == "hapticsIntensity" || key == "hapticsSensitivity" ||
                key?.startsWith("eqStep:") == true || key?.startsWith("eqBand:") == true -> {
                val updated = SoundSettings.tuning(store.preferences)
                effects = updated
                musicHaptics.update(updated)
            }
            key == "normalize" -> volume(QueueItems.track(player.currentMediaItem))
            BuildConfig.IS_WATCH && key == AsisVolume.KEY -> {
                masterGain = AsisVolume.playbackGain(store.preferences)
                if (crossfade?.mixing != true) player.volume = trackGain * masterGain
            }
            key == "backgroundWords" || key == "syncWords" -> prepareVocals()
            key == "pitchWithSpeed" || key == "speed" -> speed()
            key == MANUAL_BLEND || key == "crossfade" || key == "smartDj" || key == "autoBlend" -> crossfade?.settingsChanged()
            key?.startsWith("tuning:") == true && !store.learningEnabled() -> listen?.progress?.invalidate()
            key == "offline" && !store.offline -> restoreOnlineWave()
        }
    }

    private val previousPress = PreviousPress()

    private fun skipPrevious(restart: Boolean = false) {
        previousPress.dispatch(restart, SystemClock.elapsedRealtime(),
            session?.controllerForCurrentRequest?.packageName, player.hasPreviousMediaItem(),
            stopMix = { crossfade?.interruptForPrevious() },
            seekStart = { player.seekTo(0) },
            previous = { player.seekToPreviousMediaItem() })
    }

    private fun controlsFor(engine: ExoPlayer): Player = object : ForwardingPlayer(engine) {
        override fun addMediaItems(index: Int, mediaItems: List<MediaItem>) {
            // Controller snapshots can lag during rapid taps and automatic transitions.
            // Resolve the final position against the service's authoritative queue.
            val at = if (QueueItems.nextToken(mediaItems.firstOrNull()) != null)
                QueueItems.nextInsertion(this) else index
            super.addMediaItems(at, mediaItems)
        }
        override fun getAvailableCommands(): Player.Commands {
            val commands = super.getAvailableCommands()
            if (afterTrack == null && albumSeed(manual = true) == null) return commands
            return commands.buildUpon().add(Player.COMMAND_SEEK_TO_NEXT)
                .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM).build()
        }
        override fun isCommandAvailable(command: Int): Boolean = super.isCommandAvailable(command) ||
            (command == Player.COMMAND_SEEK_TO_NEXT || command == Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM) &&
            (afterTrack != null || albumSeed(manual = true) != null)
        override fun seekToPreviousMediaItem() = seekToPrevious()
        override fun seekToPrevious() {
            val restart = !BuildConfig.IS_WATCH && player.isCurrentMediaItemSeekable &&
                store.preferences.getBoolean(PreviousPress.KEY, false)
            skipPrevious(restart)
        }
        override fun seekToNextMediaItem() = skipForward(mediaItem = true)
        override fun seekToNext() = skipForward(mediaItem = false)
    }

    // Move the existing session and observers to the already prepared deck.
    // No seek, decoder reset or second instance of the currently audible song.
    private fun switchDeck(previous: PlaybackDeck, next: PlaybackDeck) {
        val old = previous.player
        val fresh = next.player
        listen?.position = old.currentPosition
        old.removeListener(this)
        previous.signals.foreground = false
        previous.signals.clock?.setPublishing(false)
        old.setAudioAttributes(old.audioAttributes, false)
        fresh.setAudioAttributes(fresh.audioAttributes, true)
        fresh.play()
        player = fresh
        activeTrackId = fresh.currentMediaItem?.mediaId
        musicHaptics.flush()
        BeatClock.flush()
        LocalWordClock.flush()
        if (!BuildConfig.IS_WATCH) PlayedSpectrum.flush()
        next.signals.foreground = true
        next.signals.clock?.let {
            it.setPublishing(true)
            musicHaptics.attachClock(it)
        }
        fresh.addListener(this)
        store.ynison.swapPlayer(old, fresh)
        session?.setPlayer(controlsFor(fresh))
        confirmFormat()
        onMediaItemTransition(fresh.currentMediaItem, Player.MEDIA_ITEM_TRANSITION_REASON_AUTO)
        musicHaptics.setPlaying(fresh.isPlaying)
    }

    override fun onCreate() {
        super.onCreate()
        setMediaNotificationProvider(DefaultMediaNotificationProvider.Builder(this).build().apply {
            setSmallIcon(R.drawable.media_status)
        })
        updateBoost()
        effects = SoundSettings.tuning(store.preferences)
        musicHaptics = MusicHaptics(this).apply { update(effects) }
        carStartupEnabled = store.preferences.getBoolean(CarDisplay.ENABLED, false)
        val http = DefaultHttpDataSource.Factory().setConnectTimeoutMs(12_000).setReadTimeoutMs(20_000)
        val upstream = DefaultDataSource.Factory(this, http)
        val resolving = ResolvingDataSource.Factory(upstream) { spec ->
            val (uid, track) = spec.uri.pathSegments.takeIf { it.size == 2 }
                ?: throw MusicError("Не удалось открыть трек")
            val uri = resolveAudio(uid, track, spec.uri.getQueryParameter("source"),
                onePlay?.takeIf { it.first == spec.uri }?.second)
            synchronized(openedAudio) { openedAudio[spec.uri] = uri }
            spec.withUri(uri)
        }
        val probed = DataSource.Factory { StreamProbe(resolving.createDataSource(), store.files::streamProof) }
        val mediaSources = DefaultMediaSourceFactory(probed).setLoadErrorHandlingPolicy(
            object : DefaultLoadErrorHandlingPolicy() {
                override fun getRetryDelayMsFor(info: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
                    // A confirmed codec mismatch is permanent. Retrying it would
                    // download the same file multiple times before a radio skip.
                    if (generateSequence(info.exception as Throwable) { it.cause }
                            .any { it is MusicError && (it.status == FLAC_UNAVAILABLE || it.status.requiresAudioChoice()) })
                        return C.TIME_UNSET
                    return super.getRetryDelayMsFor(info)
                }
            })
        fun makeDeck(active: Boolean): PlaybackDeck {
            val signals = DjBus().apply { foreground = active }
            val meter = DefaultBandwidthMeter.getSingletonInstance(this)
            val carStart = CarStreamStart()
            val startup = object : DefaultLoadControl(
                DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE),
                15_000, 50_000, 3_000, 4_000, DefaultLoadControl.DEFAULT_TARGET_BUFFER_BYTES, true,
                DefaultLoadControl.DEFAULT_BACK_BUFFER_DURATION_MS, DefaultLoadControl.DEFAULT_RETAIN_BACK_BUFFER_FROM_KEYFRAME
            ) {
                override fun shouldStartPlayback(parameters: LoadControl.Parameters): Boolean {
                    val normal = super.shouldStartPlayback(parameters)
                    if (normal || !parameters.playWhenReady) {
                        carStart.reset()
                        return normal
                    }
                    val estimate = meter.bitrateEstimate
                    val early = canStartAudioEarly(parameters.bufferedDurationUs, parameters.playbackSpeed,
                        parameters.rebuffering, estimate)
                    if (!carStartupEnabled || early) {
                        carStart.reset()
                        return early
                    }
                    val ready = carStart.ready(SystemClock.elapsedRealtime(), parameters.bufferedDurationUs,
                        parameters.playbackSpeed, parameters.rebuffering, estimate)
                    if (ready) carStart.reset()
                    return ready
                }
            }
            val engine = ExoPlayer.Builder(this, soundRenderers(signals)).setMediaSourceFactory(mediaSources)
                .setLoadControl(startup)
                .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), active)
                .setHandleAudioBecomingNoisy(true)
                .setWakeMode(C.WAKE_MODE_NETWORK)
                .build()
            return PlaybackDeck(engine, signals)
        }
        masterGain = AsisVolume.playbackGain(store.preferences)
        val initial = makeDeck(true)
        player = initial.player.also {
            it.volume = masterGain
            it.repeatMode = store.preferences.getInt("repeat", Player.REPEAT_MODE_OFF)
            it.shuffleModeEnabled = store.preferences.getBoolean("shuffle", false)
            it.addListener(this)
        }
        crossfade = Crossfade(initial, scope, create = { makeDeck(false) }, promote = ::switchDeck,
            setting = { if (afterTrack != null) 0 else djFadeSetting(ordinaryBlendSeconds(store.preferences),
                djEnabled(store.preferences), pureAudio) },
            gain = { SoundSettings.gain(it.takeIf(::canNormalize)) },
            currentTrackGain = { trackGain },
            masterGain = { masterGain },
            allowEarlyIntro = { !localDjOnly() },
            manualEnabled = { afterTrack == null && !pureAudio && manualBlendEnabled(store.preferences) },
            manualFallback = { index ->
                forwardCommand(nextTap()) { player.seekToDefaultPosition(index) }
            },
            manualCues = { from,to,cursor,live ->
                withContext(Dispatchers.IO) {
                    val edge = when {
                        cursor <= DJ_SCAN_SECONDS * 1000 -> store.djEdge(from.id,true)
                        from.duration - cursor in 1L..DJ_SCAN_SECONDS * 1000 -> store.djEdge(from.id,false)
                        else -> null
                    }
                    val head = store.djEdge(to.id,true)
                    val recent = if (head?.grid != null) live.grid(cursor) else null
                    quickDjCues(from,to,cursor,edge,head,recent,
                        edge?.profile ?: store.audioProfiles.get(from.id),
                        head?.profile ?: store.audioProfiles.get(to.id))
                }
            },
            restoreGain = { volume(QueueItems.track(player.currentMediaItem)) },
            analyzeEdges = { _, _ -> !pureAudio && djEnabled(store.preferences) },
            warm = warm@{ item, head, album, keep ->
                val uid = activeUser
                val track = QueueItems.track(item)
                if (uid != null && track != null) {
                    // A background scan must not replace the format proof for
                    // the audible source with an unverified service label.
                    val uri = djSource(item, uid, track, album, keep) ?: return@warm
                    if (head != null && keep() && allowDjScan(uri.scheme == "file", store.offline,
                            store.trafficLimit != null, optional { connectivity.isActiveNetworkMetered } != false)) {
                        var checkAt = SystemClock.elapsedRealtime() + 1_000L
                        var allowed = true
                        store.scanDjEdge(uid, track, uri, head) {
                            if (uri.scheme != "file" && SystemClock.elapsedRealtime() >= checkAt) {
                                allowed = !localDjOnly()
                                checkAt = SystemClock.elapsedRealtime() + 1_000L
                            }
                            allowed && keep()
                        }
                    }
                }
            },
            refine = { a, b, w, albumDuration ->
                when {
                    pureAudio -> null
                    djEnabled(store.preferences) -> withContext(Dispatchers.IO) {
                        store.adaptiveFade(a, b, w, albumDuration)?.copy(dj = true)
                    }
                    else -> w
                }
            },
            blended = { track, group ->
                listen?.takeIf { it.track.id == track.id && !it.seek }?.djGroup = group
            },
            sleepAtEnd = {
                SleepTimer.blockFade(store.sleepTimer.value, SystemClock.elapsedRealtime(),
                    player.currentPosition, player.duration, player.playbackParameters.speed)
            })
        val open = PendingIntent.getActivity(this, 0, Intent().setClassName(this, "music.tune.android.MainActivity")
            .setAction(MainActivity.OPEN_PLAYER).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        // Only controller Next commands count. Queue edits, remote sync,
        // switching stations and automatic crossfades also cause Media3 seeks.
        val controls = controlsFor(player)
        session = MediaLibrarySession.Builder(this, controls, Callback()).setSessionActivity(open)
            .setSessionExtras(Bundle().apply {
                putBoolean(MediaConstants.EXTRAS_KEY_SLOT_RESERVATION_SEEK_TO_NEXT, true)
                putBoolean(MediaConstants.EXTRAS_KEY_SLOT_RESERVATION_SEEK_TO_PREV, true)
            }).build()
        store.preferences.registerOnSharedPreferenceChangeListener(settingsListener)
        delayMonitor.start()
        if (!BuildConfig.IS_WATCH) scope.launch {
            PlayingOutputs.changes.collectLatest {
                delayMonitor.update()
                checkBoostRoute(player.isPlaying)
            }
        }
        optional { connectivity.registerDefaultNetworkCallback(networkCallback) }
        speed()
        store.ynison.bind(player, store.profile.value?.uid)
        scope.launch {
            store.profile.collectLatest { user ->
                if (activeUser == user?.uid) return@collectLatest
                finishListen(false)
                cancelWaveExtension()
                cancelAlbumRequest()
                resumeWave?.cancel()
                clearSleep()
                autoSession = null
                AutoArt.reset(user?.uid)
                snapshot?.cancel()
                activeUser = null
                synchronized(openedAudio) { openedAudio.clear() }
                activeTrackId = null
                player.stop()
                player.clearMediaItems()
                activeUser = user?.uid
                user?.uid?.let { restore(it) }
                user?.uid?.let { uid -> scope.launch(Dispatchers.IO) { store.waveLearning(uid) } }
                session?.notifyChildrenChanged("tune:root", 4, null)
                refreshCar(*AutoMenu.entries.keys.toTypedArray())
                store.ynison.bind(player, user?.uid)
            }
        }
        scope.launch {
            while (isActive) {
                delay(5_000)
                if (player.isPlaying) savePosition()
            }
        }
        scope.launch { store.likes.collect {
            updateMediaButtons()
            refreshCar(AutoMenu.LIKES, AutoMenu.HOME)
        } }
        scope.launch { store.dislikes.collect { updateMediaButtons() } }
        scope.launch { store.files.revision.collect {
            autoSession?.invalidateSearch()
            refreshCar(AutoMenu.HOME, AutoMenu.FILES, AutoMenu.DOWNLOADS, AutoMenu.PERSONAL)
        } }
        scope.launch { store.savedCards.collect { refreshCar(AutoMenu.ALBUMS, AutoMenu.ARTISTS) } }
        scope.launch { store.offlineMode.collect {
            autoSession?.invalidateSearch()
            refreshCar(*AutoMenu.entries.keys.toTypedArray())
        } }
        scope.launch { store.ownPlaylists.collect { notifyPlaylists() } }
        scope.launch { store.savedPlaylists.collect { notifyPlaylists() } }
    }

    private fun refreshCar(vararg ids: String) {
        ids.forEach { session?.notifyChildrenChanged(it, Int.MAX_VALUE, null) }
        if (AutoMenu.HOME in ids) session?.notifyChildrenChanged(AutoMenu.COMPACT_HOME, Int.MAX_VALUE, null)
    }

    private fun notifyPlaylists() = refreshCar(AutoMenu.PLAYLISTS)

    private fun reloadSource() {
        val position = player.currentPosition
        val mayPlay = player.playWhenReady
        crossfade?.settingsChanged()
        forceFile = null
        player.stop()
        player.seekTo(position)
        player.prepare()
        player.playWhenReady = mayPlay
    }

    private fun clearAudioChoice() {
        onePlay = null
        store.files.audioConflict.value = null
    }

    private fun resolveAudio(uid: String, id: String, source: String?, choice: AudioChoice?, analysis: Boolean = false): Uri {
        if (source == "local-flac") return store.files.resolveDownloadedFlac(uid, id)
        if (!OpenAudio.temporary(id)) return store.files.resolve(uid, id, id == forceFile, preview = analysis, wave = source == "radio", choice = choice)
        if (uid != store.profile.value?.uid) throw MusicError("Аккаунт изменился")
        val file = OpenAudio.file(this, uid, id)
        if (!file.isFile) throw MusicError("Откройте файл заново")
        val details = inspectAudio(file)
        if (pureAudio && store.trafficLimit == null && details?.flac != true) throw flacUnavailable()
        store.files.recordFormat(uid, id, details?.label, origin = "Локальный файл")
        return Uri.fromFile(file)
    }

    private fun inApp(c: MediaSession.ControllerInfo) =
        c.packageName == packageName && c.uid == android.os.Process.myUid()

    private fun trusted(session: MediaSession, c: MediaSession.ControllerInfo): Boolean {
        if (inApp(c) || c.isTrusted) return true
        // Some phones don't grant Auto the controller permission. A package name alone isn't identity.
        if (!session.isAutoCompanionController(c)) return false
        return packageManager.getPackagesForUid(c.uid)?.contains(c.packageName) == true &&
            packageManager.checkSignatures(c.packageName, "com.google.android.gms") ==
                android.content.pm.PackageManager.SIGNATURE_MATCH
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo) = session

    private inner class Callback : MediaLibrarySession.Callback {
        override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
            if (!trusted(session, controller)) return MediaSession.ConnectionResult.reject()
            val base = super.onConnect(session, controller)
            val commands = base.availablePlayerCommands.buildUpon()
            val sessionCommands = base.availableSessionCommands.buildUpon()
            if (inApp(controller)) {
                sessionCommands.add(SessionCommand(QueueItems.SWIPE_PREVIOUS, Bundle.EMPTY))
                sessionCommands.add(SessionCommand(QueueItems.SLEEP, Bundle.EMPTY))
                    .add(SessionCommand(QueueItems.EXTEND_WAVE, Bundle.EMPTY))
                    .add(SessionCommand(QueueItems.AFTER_TRACK, Bundle.EMPTY))
                    .add(SessionCommand(QueueItems.RELOAD_VERSION, Bundle.EMPTY))
            } else {
                commands.remove(Player.COMMAND_CHANGE_MEDIA_ITEMS)
            }
            sessionCommands.add(SessionCommand(QueueItems.LIKE, Bundle.EMPTY)).add(SessionCommand(QueueItems.DISLIKE, Bundle.EMPTY))
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailablePlayerCommands(commands.build()).setAvailableSessionCommands(sessionCommands.build()).build()
        }

        override fun onGetLibraryRoot(
            session: MediaLibrarySession, browser: MediaSession.ControllerInfo, params: LibraryParams?
        ): ListenableFuture<LibraryResult<MediaItem>> {
            val requested = params?.extras?.getInt(MediaConstants.EXTRAS_KEY_ROOT_CHILDREN_LIMIT, 4) ?: 4
            val root = AutoMenu.root(requested)
            val response = LibraryParams.Builder().setExtras(Bundle().apply {
                putBoolean("android.media.browse.SEARCH_SUPPORTED", true)
                putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM)
                putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM)
            }).build()
            return Futures.immediateFuture(LibraryResult.ofItem(car.root(root), response))
        }

        override fun onGetItem(
            session: MediaLibrarySession, browser: MediaSession.ControllerInfo, mediaId: String
        ): ListenableFuture<LibraryResult<MediaItem>> = mediaResult({ LibraryResult.ofError(SessionError.ERROR_IO) }) {
            val uid = activeUser
            val item = car.find(mediaId)
            if (item == null || uid != activeUser) LibraryResult.ofError(SessionError.ERROR_BAD_VALUE)
            else LibraryResult.ofItem(item, null)
        }

        override fun onPlaybackResumption(
            mediaSession: MediaSession, controller: MediaSession.ControllerInfo
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            if (activeUser == null || player.mediaItemCount == 0) {
                return Futures.immediateFailedFuture(UnsupportedOperationException("Нет сохранённой очереди"))
            }
            return Futures.immediateFuture(MediaSession.MediaItemsWithStartPosition(
                List(player.mediaItemCount) { player.getMediaItemAt(it) },
                player.currentMediaItemIndex, player.currentPosition))
        }

        override fun onGetChildren(
            session: MediaLibrarySession, browser: MediaSession.ControllerInfo, parentId: String,
            page: Int, pageSize: Int, params: LibraryParams?
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = mediaResult(
            { LibraryResult.ofError(SessionError.ERROR_IO) }
        ) {
            val uid = activeUser
            if (uid == null && parentId != "tune:root" && parentId != "tune:compact") {
                return@mediaResult LibraryResult.ofError(SessionError.ERROR_SESSION_AUTHENTICATION_EXPIRED)
            }
            val items = car.children(parentId, page, pageSize)
            if (uid != activeUser) return@mediaResult LibraryResult.ofError(SessionError.ERROR_SESSION_AUTHENTICATION_EXPIRED)
            LibraryResult.ofItemList(items, params)
        }

        override fun onSetMediaItems(
            session: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: List<MediaItem>, startIndex: Int, startPositionMs: Long
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val request = mediaItems.singleOrNull()
            val id = request?.mediaId.orEmpty()
            if (inApp(controller) && !id.startsWith("tune:") && request?.requestMetadata?.searchQuery == null)
                return super.onSetMediaItems(session, controller, mediaItems, startIndex, startPositionMs)
            val query = request?.requestMetadata?.searchQuery
            val action = if (query != null) AutoMenu.voice(query).orEmpty() else id.substringBefore('/')
            if (action == AutoMenu.RESUME) return onPlaybackResumption(session, controller)
            return mediaResult<MediaSession.MediaItemsWithStartPosition>({
                store.message("Не удалось найти доступные треки")
                null
            }) {
                val uid = activeUser ?: throw MusicError("Войдите через Яндекс")
                val (playable, context) = when {
                    action == AutoMenu.WAVE -> startLibraryWave().let { (list, source) -> list.filter(store::canPlay) to source }
                    query != null && action.isEmpty() -> store.mediaSearch(query) to PlayContext("search", null, "Поиск")
                    else -> car.tracks(action)
                }
                val target = if (query == null) id.substringAfter('/', "") else ""
                if (activeUser != uid || playable.isEmpty()) throw MusicError("Нет доступных треков")
                val position = if (target.isEmpty()) 0 else playable.indexOfFirst { it.id == target }
                if (position < 0) throw MusicError("Трек больше недоступен")
                val queue = withContext(Dispatchers.Default) {
                    playable.map { track ->
                        val item = QueueItems.make(track, context, uid)
                        if (item.mediaMetadata.artworkUri != null) item else {
                            val art = AutoArt.uri(uid, watchLocalArtwork(track), "auto_album")
                            item.buildUpon().setMediaMetadata(item.mediaMetadata.buildUpon().setArtworkUri(art).build()).build()
                        }
                    }
                }
                if (activeUser != uid) throw MusicError("Аккаунт сменился")
                MediaSession.MediaItemsWithStartPosition(queue, position, 0)
            }
        }

        override fun onSearch(
            session: MediaLibrarySession, browser: MediaSession.ControllerInfo, query: String, params: LibraryParams?
        ): ListenableFuture<LibraryResult<Void>> = mediaResult({ LibraryResult.ofError(SessionError.ERROR_IO) }) {
            val result = searchLibrary(query)
            session.notifySearchResultChanged(browser, query, result.size, params)
            LibraryResult.ofVoid(params)
        }

        override fun onGetSearchResult(
            session: MediaLibrarySession, browser: MediaSession.ControllerInfo, query: String, page: Int, pageSize: Int, params: LibraryParams?
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = mediaResult({ LibraryResult.ofError(SessionError.ERROR_IO) }) {
            val items = searchLibrary(query)
            LibraryResult.ofItemList(items.mediaPage(page, pageSize), params)
        }

        override fun onAddMediaItems(
            mediaSession: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: List<MediaItem>
        ): ListenableFuture<List<MediaItem>> {
            val uid = activeUser
            val items = if (uid == null || !inApp(controller)) emptyList() else mediaItems.mapNotNull { item ->
                QueueItems.track(item)?.let { QueueItems.make(it, QueueItems.context(item), uid, QueueItems.nextToken(item)) }
            }
            return Futures.immediateFuture(items)
        }

        override fun onCustomCommand(
            session: MediaSession, controller: MediaSession.ControllerInfo, command: SessionCommand, args: Bundle
        ): ListenableFuture<SessionResult> {
            val rating = command.customAction in setOf(QueueItems.LIKE, QueueItems.DISLIKE)
            if (!inApp(controller) && !(rating && trusted(session, controller))) {
                return Futures.immediateFuture(SessionResult(SessionError.ERROR_PERMISSION_DENIED))
            }
            when (command.customAction) {
                QueueItems.LIKE, QueueItems.DISLIKE -> {
                    val track = QueueItems.track(player.currentMediaItem)
                        ?: return Futures.immediateFuture(SessionResult(SessionError.ERROR_INVALID_STATE))
                    if (OpenAudio.temporary(track.id)) return Futures.immediateFuture(SessionResult(SessionError.ERROR_NOT_SUPPORTED))
                    return mediaResult({ SessionResult(SessionError.ERROR_IO) }) {
                        // A widget tap may arrive after an automatic transition or sign-out.
                        if (args.containsKey("widgetTrack") &&
                            (args.getString("widgetTrack") != track.id ||
                                args.getString("widgetOwner") != store.profile.value?.uid ||
                                player.currentMediaItem?.mediaId != track.id)) {
                            return@mediaResult SessionResult(SessionError.ERROR_INVALID_STATE)
                        }
                        val dislike = command.customAction == QueueItems.DISLIKE
                        val add = store.rate(track, dislike, args.getString("widgetOwner"))
                        if (dislike && add && player.currentMediaItem?.mediaId == track.id &&
                            QueueItems.context(player.currentMediaItem).wave != null) {
                            if (player.hasNextMediaItem()) player.seekToNextMediaItem() else extendWave(play = true)
                        }
                        SessionResult(SessionResult.RESULT_SUCCESS)
                    }
                }
                QueueItems.SWIPE_PREVIOUS -> skipPrevious()
                QueueItems.SLEEP -> {
                    val minutes = args.getInt(SleepTimer.MINUTES, -1)
                    if (minutes !in 0..SleepTimer.MAX_MINUTES) {
                        return Futures.immediateFuture(SessionResult(SessionError.ERROR_BAD_VALUE))
                    }
                    setSleep(minutes, args.getBoolean(SleepTimer.FINISH_ITEM))
                }
                QueueItems.AFTER_TRACK -> startAfterTrack(args.getString("track"))
                QueueItems.EXTEND_WAVE -> {
                    if (afterTrack != null) skipForward(true)
                    else if (QueueItems.continuation(player).kind == "album") continueAlbum(manual = true)
                    else extendWave(play = true, manual = nextTap())
                }
                QueueItems.RELOAD_VERSION -> {
                    if (player.currentMediaItem?.mediaId == args.getString("track")) {
                        clearAudioChoice()
                        reloadSource()
                    }
                }
                else -> return super.onCustomCommand(session, controller, command, args)
            }
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }
    }

    private suspend fun searchLibrary(query: String): List<MediaItem> {
        val session = car
        val items = session.search(query)
        return if (autoSession === session) items else emptyList()
    }

    private fun <T> mediaResult(fallback: () -> T?, action: suspend () -> T): ListenableFuture<T> {
        val result = SettableFuture.create<T>()
        val job = scope.launch {
            try { result.set(action()) }
            catch (error: kotlinx.coroutines.CancellationException) { result.cancel(false); throw error }
            catch (error: Exception) {
                val value = fallback()
                if (value != null) result.set(value) else result.setException(error)
            }
        }
        result.addListener({ if (result.isCancelled) job.cancel() }, ContextCompat.getMainExecutor(this))
        return result
    }

    private suspend fun startLibraryWave(): Pair<List<Track>, PlayContext> {
        val uid = activeUser ?: throw MusicError("Войдите через Яндекс")
        val seeds = listOf("user:onyourwave")
        val wave = if (store.offline) null else try {
            store.startWaveWithPreferences(uid,seeds)
        } catch (error: MusicError) {
            if (error.cause !is java.io.IOException) throw error
            null
        }
        if (uid != activeUser) throw MusicError("Аккаунт сменился")
        if (wave == null) {
            return store.offlineWave() to PlayContext("radio", seeds.single(), "Моя волна")
        }
        scope.launch { optional { store.online { waveFeedback(wave.session, "radioStarted") } } }
        val source = PlayContext("radio", seeds.single(), "Моя волна", wave.session)
        val head = store.withPersonalWave(source, wave.tracks).filter(store::canPlay)
        if (head.isNotEmpty() || uid != activeUser) return head to source
        // One bounded retry if all initial songs were filtered. Never loop on an empty session.
        val next = store.online { waveMore(wave.session, PersonalWave.remoteQueue(wave.tracks)) }
        return store.withPersonalWave(source, next) to source
    }

    private fun setSleep(minutes: Int, finishItem: Boolean) {
        val restoreFade = store.sleepTimer.value.afterTrack
        clearSleep()
        if (minutes > 0) {
            val timer = SleepTimer.start(minutes, finishItem, SystemClock.elapsedRealtime())
            store.setSleepState(timer)
            sleep = scope.launch {
                // A coroutine delay uses uptime. Recheck elapsed time after standby.
                while (store.sleepTimer.value === timer) {
                    val left = SleepTimer.remaining(timer, SystemClock.elapsedRealtime()) ?: return@launch
                    if (left == 0L) {
                        val playing = player.currentMediaItem != null && player.playWhenReady &&
                            (player.isPlaying || player.playbackState == Player.STATE_BUFFERING)
                        if (SleepTimer.action(timer, SystemClock.elapsedRealtime(), playing) == SleepTimer.Action.FINISH_ITEM) {
                            sleep = null
                            store.setSleepState(timer.copy(stopAtMs = null))
                            // The renderer stops before advancing, even in repeat-one mode.
                            player.pauseAtEndOfMediaItems = true
                            crossfade?.settingsChanged()
                        } else sleepNow()
                        return@launch
                    }
                    delay(minOf(left, 30_000L))
                }
            }
        }
        if (restoreFade && crossfade?.mixing == false) crossfade?.settingsChanged()
    }

    private fun clearSleep() {
        sleep?.cancel()
        sleep = null
        store.setSleepState(SleepState())
        if (player.pauseAtEndOfMediaItems && afterTrack?.loading != true) player.pauseAtEndOfMediaItems = false
    }

    private fun sleepNow() {
        cancelAlbumRequest()
        player.pause()
        clearSleep()
        crossfade?.settingsChanged()
        store.message("Таймер сна остановил музыку")
    }

    private fun sleepDue() = SleepTimer.remaining(store.sleepTimer.value, SystemClock.elapsedRealtime()) == 0L

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        if (!playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM &&
            !sleepArmed && !sleepDue()) afterTrack?.ended()
        if (!playWhenReady) {
            cancelAlbumRequest()
            extension?.playNext = false
            extension?.manual = null
        }
        if (playWhenReady && sleepDue() ||
            !playWhenReady && sleepArmed && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM) {
            sleepNow()
        }
    }

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        previousPress.reset()
        cancelAfterTrack()
        if (!BuildConfig.IS_WATCH) PlayedSpectrum.flush()
        clearAudioChoice()
        if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED) flacSkips = 0
        cancelAlbumRequest()
        cancelWaveExtension(unlessSession = QueueItems.continuation(player).wave)
        // A seek during prefetch already satisfied a pending skip.
        if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK) extension?.playNext = false
        activeTrackId = mediaItem?.mediaId
        if (BuildConfig.IS_WATCH && mediaItem != null) player.setWakeMode(C.WAKE_MODE_NETWORK)
        scheduleShared()
        prepareVocals()
        val manualFade = crossfade?.manualTransition == true
        val automatic = !manualFade && (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO ||
            reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT ||
            crossfade?.transitioning == true)
        val manual = if (manualFade) nextTap() else nextCommand?.takeIf {
            reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK && mediaItem != null &&
                mediaItem.mediaId != listen?.track?.id && QueueItems.context(mediaItem) == listen?.source
        }
        finishListen(automatic, manual)
        // Also handle repeat, a manual skip and a deadline concurrent with a transition.
        if (sleepArmed || sleepDue()) sleepNow()
        if (forceFile != mediaItem?.mediaId) forceFile = null
        volume(QueueItems.track(mediaItem))
        updateMediaButtons()
        updateWidget()
        refreshCar(AutoMenu.HOME, AutoMenu.RECENT)
        persist()
        val source = QueueItems.context(mediaItem)
        if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED && mediaItem != null &&
            source.kind == "search" && source.item == mediaItem.mediaId && player.mediaItemCount == 1) {
            startAfterTrack(mediaItem.mediaId, fromSearch = true)
        } else if (mediaItem != null && player.mediaItemCount - player.currentMediaItemIndex <= 3) extendWave()
        if (player.isPlaying) beginListen()
    }

    private fun updateWidget(playing: Boolean = player.isPlaying) {
        NowPlayingWidget.update(this, QueueItems.track(player.currentMediaItem), playing,
            player.currentPosition, player.playbackParameters.speed, QueueItems.context(player.currentMediaItem))
    }

    private fun updateMediaButtons() {
        val track = QueueItems.track(player.currentMediaItem)
        if (track == null || OpenAudio.temporary(track.id)) {
            session?.setMediaButtonPreferences(emptyList())
            return
        }
        val liked = track.id in store.likes.value
        val disliked = track.id in store.dislikes.value
        val like = CommandButton.Builder(if (liked) CommandButton.ICON_HEART_FILLED else CommandButton.ICON_HEART_UNFILLED)
            .setDisplayName(if (liked) "Убрать из «Мне нравится»" else "Мне нравится")
            .setSessionCommand(SessionCommand(QueueItems.LIKE, Bundle.EMPTY)).setSlots(CommandButton.SLOT_BACK_SECONDARY).build()
        val dislike = CommandButton.Builder(if (disliked) CommandButton.ICON_THUMB_DOWN_FILLED else CommandButton.ICON_THUMB_DOWN_UNFILLED)
            .setDisplayName(if (disliked) "Снять дизлайк" else "Не нравится")
            .setSessionCommand(SessionCommand(QueueItems.DISLIKE, Bundle.EMPTY)).setSlots(CommandButton.SLOT_FORWARD_SECONDARY).build()
        session?.setMediaButtonPreferences(listOf(like, dislike))
    }
    override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) {
        if (reason == Player.DISCONTINUITY_REASON_SEEK) afterTrack?.repositioned()
        if (!BuildConfig.IS_WATCH) PlayedSpectrum.flush()
        listen?.position = old.positionMs
        if (reason == Player.DISCONTINUITY_REASON_SEEK) {
            cancelAlbumRequest()
            if (old.mediaItemIndex == new.mediaItemIndex) listen?.progress?.invalidate()
            listen?.seek = true
            listen?.position = new.positionMs
            musicHaptics.flush()
        }
        if (old.mediaItemIndex == new.mediaItemIndex) updateWidget()
        savePosition()
    }

    private var warmSharedJob: Job? = null
    private val warmingShared = java.util.concurrent.atomic.AtomicBoolean()

    private fun scheduleShared() {
        warmSharedJob?.cancel()
        if (BuildConfig.IS_WATCH || !player.isPlaying || player.repeatMode == Player.REPEAT_MODE_ONE) return
        warmSharedJob = scope.launch {
            delay(4500)
            if (!player.isPlaying || localDjOnly() || player.repeatMode == Player.REPEAT_MODE_ONE) return@launch
            val index = player.nextMediaItemIndex
            if (index == C.INDEX_UNSET) return@launch
            val item = player.getMediaItemAt(index)
            val track = QueueItems.track(item) ?: return@launch
            if (track.id == player.currentMediaItem?.mediaId || SharedAudio.find(track.id) == null) return@launch
            val uid = store.profile.value?.uid ?: return@launch
            val wave = QueueItems.context(item).kind == "radio"
            withContext(Dispatchers.IO) {
                if (!localDjOnly() && warmingShared.compareAndSet(false, true)) {
                    try { optional { store.files.warmShared(uid, track.id, wave) } }
                    finally { warmingShared.set(false) }
                }
            }
        }
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        checkBoostRoute(isPlaying)
        scheduleShared()
        prepareVocals()
        if (isPlaying) flacSkips = 0
        activeTrackId = player.currentMediaItem?.mediaId
        musicHaptics.setPlaying(isPlaying)
        updateWidget(isPlaying)
        if (isPlaying) beginListen()
        else {
            countTime()
            if (!player.playWhenReady) listen?.pause = true
            savePosition()
        }
    }

    override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) {
        if (reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) previousPress.reset()
        if (reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) {
            // Appending a manual request does not invalidate the seed.
            if (afterTrack?.loading == true && player.currentMediaItem != afterTrackOrigin) cancelAfterTrack()
            cancelAlbumRequest()
            cancelWaveExtension(unlessSession = QueueItems.continuation(player).wave)
            persist()
        }
    }

    private fun confirmFormat() {
        val id = player.currentMediaItem?.mediaId ?: return
        if (BuildConfig.IS_WATCH) {
            val key = player.currentMediaItem?.localConfiguration?.uri
            val scheme = synchronized(openedAudio) { openedAudio[key]?.scheme }
            player.setWakeMode(watchWakeMode(scheme == "file" || scheme == "content"))
        }
        store.files.formatReport(id, player, remember = true)
    }

    override fun onTracksChanged(tracks: androidx.media3.common.Tracks) = confirmFormat()

    override fun onPlaybackStateChanged(playbackState: Int) {
        if (playbackState == Player.STATE_READY) {
            confirmFormat()
            checkBoostRoute(player.isPlaying)
        }
        if (playbackState == Player.STATE_READY || playbackState == Player.STATE_ENDED) {
            store.files.audioConflict.value = null
            if (playbackState == Player.STATE_ENDED) onePlay = null
        }
        if (playbackState == Player.STATE_READY && crossfade?.mixing != true) {
            // The initial transition can precede source resolution. A source
            // switch or fallback can also keep the exact same media ID.
            val track = QueueItems.track(player.currentMediaItem)
            if (normalizing != (track != null && canNormalize(track))) volume(track)
        }
        if (playbackState == Player.STATE_IDLE) {
            if (!player.playWhenReady && packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_WATCH))
                cancelWaveExtension()
            cancelAlbumRequest()
            listen?.progress?.invalidate()
        }
        if (playbackState != Player.STATE_ENDED) return
        finishListen(true)
        if (afterTrack?.loading == true && !sleepArmed && !sleepDue()) {
            if (player.playWhenReady) afterTrack?.ended()
            return
        }
        if (sleepArmed || sleepDue()) {
            sleepNow()
        } else if (player.playWhenReady && QueueItems.continuation(player).wave != null) {
            if (player.hasNextMediaItem()) {
                player.seekToNextMediaItem()
                player.play()
            } else extendWave(play = true)
        } else if (player.playWhenReady) {
            continueAlbum(manual = false)
        }
    }

    private var outputRetryAt = 0L
    private var outputRetries = 0
    private fun recoverOutput(error: PlaybackException): Boolean {
        if (error.errorCode != PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED &&
            error.errorCode != PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED) return false
        val deck = player
        val item = deck.currentMediaItem ?: return false
        val now = SystemClock.elapsedRealtime()
        if (now - outputRetryAt > 15_000L) outputRetries = 0
        outputRetryAt = now
        if (!deck.playWhenReady || outputRetries >= 3) {
            deck.pause()
            store.message("Аудиовыход недоступен. Проверьте подключение и нажмите «Воспроизвести».")
            outputRetries = 0
            return true
        }
        val retry = outputRetries++
        // ExoPlayer keeps the playhead and playlist when prepare() retries a failed
        // renderer. Never call play() here. A pause or a noisy route event must win.
        scope.launch {
            kotlinx.coroutines.delay(250L shl retry)
            if (player !== deck || deck.currentMediaItem != item || deck.playerError !== error ||
                !deck.playWhenReady || sleepArmed || sleepDue()) return@launch
            deck.prepare()
        }
        return true
    }

    override fun onPlayerError(error: PlaybackException) {
        cancelAlbumRequest()
        listen?.progress?.invalidate()
        if (sleepArmed || sleepDue()) {
            sleepNow()
            return
        }
        if (recoverOutput(error)) return
        val track = QueueItems.track(player.currentMediaItem) ?: return
        val detail = generateSequence(error as Throwable) { it.cause }.filterIsInstance<MusicError>().firstOrNull()
        val from = QueueItems.context(player.currentMediaItem)
        if (detail != null && detail.status.requiresAudioChoice()) {
            val item = player.currentMediaItem
            val uri = item?.localConfiguration?.uri
            val wasPlaying = player.playWhenReady
            val uid = activeUser
            player.pause()
            val message = detail.message ?: "Не удалось подобрать запись"
            if (uri == null) {
                store.message(message)
                return
            }
            store.files.audioConflict.value = AudioConflict(track, detail.status, message) { answer ->
                if (activeUser == uid && player.currentMediaItem == item && player.playerError === error) {
                    if (answer == AudioChoice.SKIP) {
                        onePlay = null
                        if (player.hasNextMediaItem()) {
                            player.seekToNextMediaItem()
                            player.prepare()
                            player.playWhenReady = wasPlaying
                        } else if (from.wave != null) {
                            extendWave(play = wasPlaying)
                        } else store.message("В очереди больше нет треков")
                    } else {
                        onePlay = uri to answer
                        reloadSource()
                        player.playWhenReady = wasPlaying
                    }
                }
            }
            return
        }
        if (detail?.status == FLAC_UNAVAILABLE) {
            val failed = player.currentMediaItem
            if ((from.kind != "radio" && from.kind != "local-flac") || !player.playWhenReady || ++flacSkips >= 10) {
                player.pause()
                store.message(if (flacSkips >= 10) "В очереди не нашлось FLAC среди 10 треков"
                    else detail.message ?: "FLAC недоступен")
                flacSkips = 0
                return
            }
            // Wait for the player to enter IDLE before seeking. Do not count
            // format misses as manual skips or fall back to an unverified file.
            scope.launch {
                kotlinx.coroutines.yield()
                if (!player.playWhenReady || player.currentMediaItem != failed || player.playerError !== error) return@launch
                if (player.hasNextMediaItem()) {
                    player.seekToNextMediaItem()
                    player.prepare()
                } else if (from.wave != null) {
                    extendWave(play = true)
                } else {
                    player.pause()
                    store.message("В очереди больше нет доступного FLAC")
                }
            }
            return
        }
        val network = connectivity.getNetworkCapabilities(connectivity.activeNetwork)
        if (from.wave != null && !from.isArtistStation() && (store.offline || network?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) != true ||
                detail?.cause is java.io.IOException && detail.status == 0)) {
            val uid = activeUser
            val saved = store.files.downloaded().shuffled()
            val available = if (uid != null && PersonalWave.accepts(from)) store.limitOfflinePersonal(uid, saved) else saved
            if (uid != null && available.isNotEmpty()) {
                player.setMediaItems(available.map { QueueItems.make(it, from.copy(wave = null), uid) }, 0, 0)
                player.prepare()
                player.play()
                store.message("Моя волна играет из скачанных треков")
                return
            }
        }
        if (detail == null && !store.offline && forceFile != track.id) {
            forceFile = track.id
            player.prepare()
            return
        }
        store.message(detail?.message ?: "Не удалось воспроизвести «${track.title}»")
    }

    private fun restoreOnlineWave() {
        if (afterTrack != null) return
        if (store.offline || resumeWave?.isActive == true) return
        val pending = player.currentMediaItem ?: return
        val source = QueueItems.continuation(player)
        if (source.kind != "radio" || source.wave != null || !player.playWhenReady) return
        val tokens = source.item.orEmpty().split(',').filter(String::isNotBlank)
        val uid = activeUser ?: return
        resumeWave = scope.launch {
            val live = optional { store.startWaveWithPreferences(uid,tokens) } ?: return@launch
            if (activeUser != uid || store.offline || QueueItems.continuation(player) != source || !player.playWhenReady) return@launch
            val onlineSource = source.copy(wave = live.session)
            val tracks = store.withPersonalWave(onlineSource, live.tracks.filterNot { it.id == player.currentMediaItem?.mediaId })
            if (tracks.isEmpty() || activeUser != uid || store.offline ||
                player.currentMediaItem != pending || !player.playWhenReady) return@launch
            player.replaceMediaItems(QueueItems.nextInsertion(player), player.mediaItemCount,
                tracks.map { QueueItems.make(it, onlineSource, uid) })
            scope.launch { optional { store.online { waveFeedback(live.session, "radioStarted") } } }
        }
    }

    override fun onRepeatModeChanged(repeatMode: Int) {
        cancelAlbumRequest()
        store.preferences.edit().putInt("repeat", repeatMode).apply()
    }
    override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
        cancelAlbumRequest()
        if (shuffleModeEnabled) pinPendingNext()
        store.preferences.edit().putBoolean("shuffle", shuffleModeEnabled).apply()
    }
    override fun onPlaybackParametersChanged(parameters: androidx.media3.common.PlaybackParameters) {
        listen?.progress?.changeSpeed(SystemClock.elapsedRealtime(), parameters.speed)
        updateWidget()
        if (pureAudio) speed() else store.preferences.edit().putFloat("speed", parameters.speed).apply()
    }
    private fun soundRenderers(signals: DjBus) = object : DefaultRenderersFactory(this) {
        override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink {
            var clockSink: AudioClockSink? = null
            val processor = SoundProcessor(
                inputTimestampUs = { clockSink?.lastInputPresentationUs ?: C.TIME_UNSET },
                lyricTimestampUs = { clockSink?.trackInputUs ?: C.TIME_UNSET },
                onHapticBeat = musicHaptics::onBeat,
                onHapticTexture = musicHaptics::onTexture,
                onHapticsFlush = musicHaptics::flush,
                publish = { signals.foreground },
                tuning = { effects },
            )
            val baseSink = DefaultAudioSink.Builder(context)
                .setEnableFloatOutput(false)
                // Keep extra decoded PCM ready for the second decoder's startup.
                // This reservoir is independent of the compressed network buffer.
                .apply {
                    if (!BuildConfig.IS_WATCH) {
                        setAudioTrackProvider { config, attributes, session ->
                            DefaultAudioSink.AudioTrackProvider.DEFAULT
                                .getAudioTrack(config, attributes, session).also(PlayingOutputs::register)
                        }
                        val budget = DefaultAudioTrackBufferSizeProvider.Builder()
                            .setMinPcmBufferDurationUs(520_000)
                            .setMaxPcmBufferDurationUs(800_000).build()
                        setAudioTrackBufferSizeProvider { minimum, encoding, mode, frameSize, rate, bitrate, speed ->
                            // Media3 requests an 8x reserve when platform playback parameters are enabled.
                            // The PCM budget is already in output time. Retain twice the hardware minimum
                            // for ASIS's 2x speed without multiplying the entire queue (4.16 to 6.4 s).
                            val pcm = mode == DefaultAudioSink.OUTPUT_MODE_PCM
                            budget.getBufferSizeInBytes(
                                if (pcm) minimum * 2 else minimum, encoding, mode, frameSize, rate, bitrate,
                                if (pcm) 1.0 else speed
                            )
                        }
                    }
                }
                // Continuous changes on the muted deck used to flush Sonic with
                // partial pitch periods. API 26+ can change rate on AudioTrack.
                .setEnableAudioTrackPlaybackParams(true)
                .setAudioProcessors(arrayOf(
                    AudioProfileProcessor(store.audioProfiles, store.scope) { if (signals.foreground) activeTrackId else null },
                    processor,
                    DjTransitionProcessor(signals, { boostEnabled }) { clockSink?.trackInputUs ?: C.TIME_UNSET },
                ))
                .build()
            return AudioClockSink(baseSink, publishClock = signals.foreground).also {
                clockSink = it
                signals.clock = it
                if (signals.foreground) musicHaptics.attachClock(it)
            }
        }
    }

    private fun speed() {
        val speed = if (pureAudio) 1f else store.preferences.getFloat("speed", 1f).coerceIn(.5f, 2f)
        val pitch = if (store.preferences.getBoolean("pitchWithSpeed", false)) speed else 1f
        val parameters = androidx.media3.common.PlaybackParameters(speed, pitch)
        if (player.playbackParameters != parameters) player.playbackParameters = parameters
    }

    private fun canNormalize(track: Track): Boolean {
        val uid = activeUser ?: return false
        // The resolver records the chosen audio edition, including downloaded
        // files. The catalog ID and its R128 values can belong to another mix.
        val edition = store.files.playingLyricsRecording(uid, track.id)?.edition
        return SoundSettings.normalizeRecording(store.preferences, edition)
    }

    private fun volume(track: Track?) {
        levels?.cancel()
        if (crossfade?.mixing == true) return
        val original = track?.takeIf(::canNormalize)
        normalizing = original != null
        trackGain = SoundSettings.gain(original)
        player.volume = trackGain * masterGain
        if (original == null || original.loudness != null || store.offline || store.versions.isSyntheticTrackId(original.id)) return
        levels = scope.launch {
            val updated = optional { store.online { tracks(listOf(original.id)) } }?.firstOrNull { it.id == original.id }
                ?: return@launch
            if (player.currentMediaItem?.mediaId == original.id && crossfade?.mixing != true && canNormalize(original)) {
                trackGain = SoundSettings.gain(updated)
                player.volume = trackGain * masterGain
            }
        }
    }

    private fun cancelWaveExtension(unlessSession: String? = null) {
        val request = extension ?: return
        if (request.session == unlessSession) return
        extension = null
        request.job.cancel()
    }

    private var afterTrack: AfterTrack? = null
    private var afterTrackOrigin: MediaItem? = null
    private var afterTrackJob: Job? = null

    private fun cancelAfterTrack() {
        val request = afterTrack ?: return
        afterTrack = null
        afterTrackOrigin = null
        afterTrackJob?.cancel()
        afterTrackJob = null
        if (request.loading && !sleepArmed) player.pauseAtEndOfMediaItems = false
        crossfade?.settingsChanged()
    }

    private fun startAfterTrack(id: String?, fromSearch: Boolean = false) {
        val uid = activeUser ?: return
        val origin = player.currentMediaItem ?: return
        val seed = QueueItems.track(origin) ?: return
        if (id != seed.id || player.playbackState == Player.STATE_ENDED) return
        store.message(if (fromSearch) "Загружаем волну по треку…" else "Моя волна начнётся после этого трека")
        if (afterTrack != null) return
        cancelAlbumRequest()
        cancelWaveExtension()
        resumeWave?.cancel()
        if (fromSearch && player.repeatMode == Player.REPEAT_MODE_ONE) player.repeatMode = Player.REPEAT_MODE_OFF
        val request = AfterTrack(seed.id)
        afterTrackOrigin = origin
        afterTrack = request
        crossfade?.settingsChanged()
        // Keep the old queue for rollback. Hold the renderer only if the song ends before the response.
        player.pauseAtEndOfMediaItems = true
        val job = scope.launch(start = CoroutineStart.LAZY) {
            fun current() = afterTrack === request && uid == activeUser && uid == store.profile.value?.uid &&
                player.currentMediaItem == origin
            val station = "track:${seed.id}"
            val result = try {
                kotlinx.coroutines.withTimeoutOrNull(20_000L) {
                    val wave = if (store.offline) null else store.startWaveWithPreferences(uid, listOf(station))
                    val source = PlayContext("radio", station, "Волна по треку «${seed.title}»", wave?.session)
                    val incoming = if (wave == null) store.offlineWave() else store.withPersonalWave(source, wave.tracks)
                    var tracks = request.recommendations(incoming).filter(store::canPlay)
                    if (tracks.isEmpty() && wave != null && current()) {
                        val more = store.online { waveMore(wave.session, PersonalWave.remoteQueue(wave.tracks)) }
                        tracks = request.recommendations(store.withPersonalWave(source, more)).filter(store::canPlay)
                    }
                    tracks.map { QueueItems.make(it, source, uid) } to wave?.session
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) { null }
            if (!current()) {
                if (afterTrack === request) cancelAfterTrack()
                return@launch
            }
            afterTrackJob = null
            val items = result?.first.orEmpty()
            val action = request.finish(items.isNotEmpty())
            if (items.isEmpty()) {
                afterTrack = null
                afterTrackOrigin = null
                if (!sleepArmed) player.pauseAtEndOfMediaItems = false
                crossfade?.settingsChanged()
                store.message("Не удалось загрузить волну. Повторите в меню трека.")
                if (action == AfterTrack.Action.RESUME && !sleepArmed && !sleepDue()) {
                    if (player.hasNextMediaItem()) player.seekToNextMediaItem()
                    else if (player.playbackState == Player.STATE_ENDED) {
                        if (QueueItems.continuation(player).wave != null) extendWave(play = true)
                        else continueAlbum(manual = false)
                        return@launch
                    }
                    player.play()
                }
                return@launch
            }
            if (!fromSearch && player.repeatMode == Player.REPEAT_MODE_ONE) player.repeatMode = Player.REPEAT_MODE_OFF
            player.shuffleModeEnabled = false
            val next = player.currentMediaItemIndex + 1
            if (fromSearch) player.addMediaItems(items)
            else player.replaceMediaItems(next, player.mediaItemCount, items)
            if (!sleepArmed) player.pauseAtEndOfMediaItems = false
            result?.second?.let { sessionId ->
                scope.launch { optional { store.online { waveFeedback(sessionId, "radioStarted") } } }
            }
            if (current() && !sleepDue() && !sleepArmed &&
                (action != AfterTrack.Action.KEEP || player.playbackState == Player.STATE_ENDED && player.playWhenReady)) {
                player.seekToDefaultPosition(next)
                if (action == AfterTrack.Action.PLAY_NEXT) player.play()
            }
        }
        afterTrackJob = job
        job.start()
    }

    private fun nextTap() = listen?.progress?.next(SystemClock.elapsedRealtime())

    private fun skipForward(mediaItem: Boolean) {
        if (afterTrack?.requestNext() == true) return
        if (!player.hasNextMediaItem() && continueAlbum(manual = true)) return
        if (crossfade?.skipForward()==true) return
        forwardCommand(nextTap()) {
            if (mediaItem) player.seekToNextMediaItem() else player.seekToNext()
        }
    }

    private fun albumSeed(manual: Boolean): String? {
        val item = player.currentMediaItem ?: return null
        val source = QueueItems.continuation(player)
        if (source.kind != "album") return null
        return AlbumContinuation.seed(source, player.hasNextMediaItem(), player.repeatMode, manual,
            store.offline, sleepArmed || sleepDue(), QueueItems.track(item)?.isPodcastEpisode != false)
    }

    private fun cancelAlbumRequest() {
        val job = albumRequest ?: return
        albumRequest = null
        job.cancel()
    }

    private fun continueAlbum(manual: Boolean): Boolean {
        val seed = albumSeed(manual) ?: return false
        if (albumRequest != null) return true
        val uid = activeUser ?: return false
        val last = player.currentMediaItem ?: return false
        val source = QueueItems.continuation(player)
        lateinit var job: Job
        job = scope.launch(start = CoroutineStart.LAZY) {
            fun current() = isActive && albumRequest === job && activeUser == uid && store.profile.value?.uid == uid &&
                player.currentMediaItem == last && albumSeed(manual) == seed &&
                (manual || player.playWhenReady && player.playbackState == Player.STATE_ENDED)
            try {
                val ready = AlbumContinuation.prepare(seed, source.name, last.mediaId, ::current,
                    start = { selected -> store.online { startWave(listOf(selected)) } },
                    more = { wave -> store.online { waveMore(wave.session, PersonalWave.remoteQueue(wave.tracks)) } },
                    allowed = { it.id !in store.dislikes.value && store.canPlay(it) },
                ) ?: return@launch
                val items = ready.tracks.map { QueueItems.make(it, ready.source, uid) }
                if (!current()) return@launch
                // Commit only after a playable batch arrived. Transition callbacks can
                // now run without cancelling this job or another controller's queue.
                albumRequest = null
                if (player.repeatMode == Player.REPEAT_MODE_ONE) player.repeatMode = Player.REPEAT_MODE_OFF
                player.shuffleModeEnabled = false
                player.setMediaItems(items, 0, 0)
                player.prepare()
                player.play()
                ready.source.wave?.let { id ->
                    scope.launch { optional { store.online { waveFeedback(id, "radioStarted") } } }
                }
            } catch (error: java.io.IOException) {
                if (current()) store.message(error.message ?: "Не удалось запустить волну по альбому")
            } finally {
                if (albumRequest === job) albumRequest = null
            }
        }
        albumRequest = job
        job.start()
        return true
    }

    private inline fun forwardCommand(tap: WaveProgress.Next?, action: () -> Unit) {
        val previous = nextCommand
        nextCommand = tap
        try { action() } finally { nextCommand = previous }
    }

    private fun extendWave(play: Boolean = false, manual: WaveProgress.Next? = null) {
        if (afterTrack != null) return
        val context = QueueItems.continuation(player)
        cancelWaveExtension(unlessSession = context.wave)
        val wave = context.wave ?: return
        extension?.let { request ->
            if (play) {
                request.playNext = true
                request.manual = manual
            }
            return
        }
        val uid = activeUser ?: return
        val stationTracks = ArrayList<Track>()
        val queue = (0 until player.mediaItemCount).mapNotNull { i ->
            val item = player.getMediaItemAt(i)
            QueueItems.track(item)?.also { if (QueueItems.nextToken(item) == null) stationTracks.add(it) }
        }
        val index = player.currentMediaItemIndex
        val request = WaveExtension(wave, play, manual)
        // Install the owner before running on Main.immediate. A cancelled A must never
        // consume a later Next or clear its replacement, even after A -> B -> A.
        request.job = scope.launch(start = CoroutineStart.LAZY) {
            fun current() = isActive && extension === request && activeUser == uid &&
                QueueItems.continuation(player).wave == wave
            try {
                val seen = queue.takeLast(50).mapTo(mutableSetOf()) { it.id }
                var candidates = stationTracks.takeLast(50)
                var more = emptyList<Track>()
                for (attempt in 1..2) {
                    val incoming = store.online { waveMore(wave, PersonalWave.remoteQueue(candidates)) }
                    if (!current()) return@launch
                    val next = incoming.filter { seen.add(it.id) }
                    more = waveMix.incorporate(uid, context, next, queue.takeLast(80)).filter(store::canPlay)
                    if (more.isNotEmpty() || incoming.isEmpty()) break
                    if (!current()) return@launch
                    candidates = (candidates + incoming).takeLast(50)
                }
                if (!current()) return@launch
                if (more.isNotEmpty()) {
                    player.addMediaItems(more.map { QueueItems.make(it, context, uid) })
                    if (!current()) return@launch
                    if (index > 50 && player.currentMediaItemIndex > 50) {
                        // Do not trim away the station origin of a long manual block.
                        var keep = player.currentMediaItemIndex - 30
                        while (keep > 0 && QueueItems.nextToken(player.getMediaItemAt(keep)) != null) keep--
                        if (keep > 0) player.removeMediaItems(0, keep)
                    }
                    if (!current()) return@launch
                    if (request.playNext || player.playbackState == Player.STATE_ENDED && player.playWhenReady) {
                        if (!request.playNext || crossfade?.skipForward() != true)
                            forwardCommand(request.manual) { player.seekToNextMediaItem() }
                        if (current() && player.playbackState == Player.STATE_IDLE) player.prepare()
                        if (current()) player.play()
                    }
                } else if (request.playNext) {
                    player.pause()
                    store.message("Волна пока не предложила новых треков")
                }
            } catch (error: java.io.IOException) {
                if (current() && request.playNext) store.message(error.message ?: "Не удалось продолжить волну")
            } finally {
                if (extension === request) extension = null
            }
        }
        extension = request
        request.job.start()
    }

    private fun beginListen() {
        val item = player.currentMediaItem ?: return
        val track = QueueItems.track(item) ?: return
        if (OpenAudio.temporary(track.id)) return
        val progress = if (listen == null && !track.isPodcastEpisode && store.learningEnabled()) {
            WaveProgress(track.duration, player.currentPosition)
        } else listen?.progress
        progress?.start(SystemClock.elapsedRealtime(), player.playbackParameters.speed, player.duration)
        if (startedAt == null) startedAt = SystemClock.elapsedRealtime()
        if (listen != null) return
        val isRemote = !store.versions.isSyntheticTrackId(track.id)
        val api = if (isRemote) optional { store.api() } else null
        val current = Listen(track, QueueItems.context(item), api, activeUser, position = player.currentPosition, progress = progress)
        listen = current
        activeUser?.let { uid ->
            val recorded = store.listening.recordStart(uid, track.id)
            val isCatalog = store.catalogEnabled && store.versions.isCatalogTrack(track.id)
            if (recorded || isCatalog || isRemote) {
                store.scope.launch(Dispatchers.IO) {
                    if (recorded) store.listening.flushPlayTimes()
                    if (isRemote) optional { store.catalogLibrary.recordRemotePlayTime(uid, track.id) }
                    if (isCatalog) optional { store.catalogLibrary.mutate(uid) { it.recordHistory(track.id) } }
                }
            }
        }
        report(current, first = true, finished = false)
    }

    private fun countTime() {
        listen?.progress?.pause(SystemClock.elapsedRealtime())
        startedAt?.let { start -> listen?.let { it.played += SystemClock.elapsedRealtime() - start } }
        startedAt = null
    }

    private fun finishListen(finished: Boolean, manual: WaveProgress.Next? = null) {
        countTime()
        val last = listen ?: return
        listen = null
        if (finished) last.position = last.track.duration
        last.uid?.let { uid ->
            val progress = last.progress
            progress?.result(finished, manual)?.let { signal ->
                val group = last.djGroup?.takeIf {
                    !pureAudio && djEnabled(store.preferences) &&
                        (signal == WaveSignal.COMPLETED || (manual?.heardMs ?: Double.MAX_VALUE) <= 20_000.0)
                }
                store.recordWaveSignal(uid, last.track, signal, progress.generation, group)
            }
            store.scope.launch { optional { store.listening.add(uid, last.track, last.played, last.source.kind == "radio") } }
        }
        report(last, first = false, finished = finished)
    }

    private fun report(listen: Listen, first: Boolean, finished: Boolean) {
        if (store.versions.isSyntheticTrackId(listen.track.id)) return
        val api = listen.api ?: return
        val play = listen.report(first)
        val feedback = if (first) "trackStarted" else if (finished) "trackFinished" else "skip"
        val played = if (first) 0.0 else listen.played / 1000.0
        store.scope.launch(Dispatchers.IO) {
            if (!first) store.waveTaste.react(feedback, listen.track, played)
            optional { api.report(play) }
            listen.source.wave?.let { optional { api.waveFeedback(it, feedback, listen.track, played) } }
        }
    }

    private fun savePosition() {
        val uid = activeUser ?: return
        if (player.mediaItemCount == 0 || OpenAudio.temporary(player.currentMediaItem?.mediaId.orEmpty())) return
        val index = player.currentMediaItemIndex
        val position = player.currentPosition
        store.preferences.edit().putInt("queueIndex:$uid", index)
            .putLong("queuePosition:$uid", position).apply()
    }

    private fun pinPendingNext() {
        if (!player.shuffleModeEnabled) return
        val index = player.currentMediaItemIndex
        val end = QueueItems.nextInsertion(player)
        if (end <= index + 1) return
        val timeline = player.currentTimeline
        val order = IntArray(timeline.windowCount)
        var cursor = timeline.getFirstWindowIndex(true)
        for (i in order.indices) {
            if (cursor !in order.indices) return
            order[i] = cursor
            cursor = timeline.getNextWindowIndex(cursor, Player.REPEAT_MODE_OFF, true)
        }
        val pinned = pinNextInShuffle(order, index, end) ?: return
        player.setShuffleOrder(ShuffleOrder.DefaultShuffleOrder(pinned, System.nanoTime()))
    }

    private fun persist() {
        val uid = activeUser ?: return
        snapshot?.cancel()
        val queue = List(player.mediaItemCount) { player.getMediaItemAt(it) }
        val pending = QueueItems.nextSnapshot(player.currentMediaItemIndex, queue)
        pinPendingNext()
        val previews = queue.mapNotNull { it.mediaId.takeIf(OpenAudio::temporary) }.toSet()
        if (previews.isNotEmpty()) {
            scope.launch(Dispatchers.IO) { OpenAudio.trim(this@PlaybackService, uid, previews) }
            if (previews.size == queue.size) return
        }
        savePosition()
        snapshot = scope.launch {
            val serialized = withContext(Dispatchers.Default) {
                JSONArray(queue.mapIndexedNotNull { i, item ->
                    if (item.mediaId in previews) return@mapIndexedNotNull null
                    val data = item.mediaMetadata.extras ?: return@mapIndexedNotNull null
                    val track = data.getString("tune.track") ?: return@mapIndexedNotNull null
                    JSONObject().put("track", track).put("context", data.getString("tune.context"))
                        .put("playNext", pending[i])
                }).toString()
            }
            store.preferences.edit().putString("queue:$uid", serialized).apply()
        }
    }

    private fun restore(uid: String) {
        val raw = store.preferences.getString("queue:$uid", null) ?: return
        val items = optional {
            JSONArray(raw).objects().mapNotNull { entry ->
                val track = Track.parse(JSONObject(entry.getString("track"))) ?: return@mapNotNull null
                val source = JSONObject(entry.getString("context"))
                QueueItems.make(track, PlayContext(source.text("kind") ?: "various", source.text("item"),
                    source.text("name").orEmpty(), source.text("wave"), source.text("color")), uid,
                    if (entry.has("playNext")) entry.getString("playNext") else null)
            }
        }.orEmpty()
        if (items.isEmpty()) return
        val index = store.preferences.getInt("queueIndex:$uid", 0).coerceIn(items.indices)
        val position = store.preferences.getLong("queuePosition:$uid", 0)
        player.setMediaItems(items, index, position)
        activeTrackId = items[index].mediaId
        // Opening the wrist remote must not stream the last local track over LTE.
        if (!packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_WATCH)) player.prepare()
    }

    override fun onDestroy() {
        clearAudioChoice()
        store.ynison.bind(null, null)
        savePosition()
        updateWidget(playing = false)
        listen?.position = player.currentPosition
        finishListen(false)
        delayMonitor.stop()
        store.preferences.unregisterOnSharedPreferenceChangeListener(settingsListener)
        optional { connectivity.unregisterNetworkCallback(networkCallback) }
        store.setSleepState(SleepState())
        crossfade?.release()
        synchronized(openedAudio) { openedAudio.clear() }
        musicHaptics.release()
        scope.cancel()
        player.removeListener(this)
        session?.release()
        AutoArt.reset(null)
        player.release()
        super.onDestroy()
    }
}

private class Listen(
    val track: Track, val source: PlayContext, val api: MusicApi?, val uid: String?,
    var position: Long, val progress: WaveProgress?,
) {
    private val id = UUID.randomUUID().toString()
    private val start = MusicApi.now()
    private val added = "${SystemClock.elapsedRealtime()}-${System.currentTimeMillis() / 1000}"
    var played = 0L
    var djGroup: Int? = null
    var seek = false
    var pause = false

    fun report(first: Boolean): JSONObject = JSONObject().put("playId", id).put("from", MusicApi.FROM)
        .put("trackId", track.id).put("albumId", track.album?.id?.takeUnless { AlternateVersions.isSyntheticAlbumId(it) })
        .put("timestamp", MusicApi.now())
        .put("startTimestamp", start).put("totalPlayedSeconds", if (first) 0.0 else played / 1000.0)
        .put("endPositionSeconds", if (first) 0.0 else position.coerceAtLeast(0) / 1000.0)
        .put("trackLengthSeconds", track.duration / 1000.0).put("context", source.kind)
        .put("contextItem", PersonalWave.remoteContext(source.item) ?: JSONObject.NULL).put("addTracksToPlayerTime", added)
        .put("seek", seek).put("pause", pause).put("fromCache", false).put("isRestored", false)
        .put("audioAuto", "none").put("audioOutputType", "Speaker").put("isRepeated", false)
        .put("isLivePlayableIndex", source.wave != null).put("radioSessionId", source.wave).put("batchId", track.batch)
        .also { if (!first) it.put("maxPlayerStage", "play") }
}
