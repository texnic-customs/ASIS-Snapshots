package music.tune.android

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.widget.RemoteViews
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import coil.imageLoader
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

// Keep the original component and broadcast actions for widgets already on the launcher.
class CompactPlayingWidget : NowPlayingWidget()
class LargePlayingWidget : NowPlayingWidget()
class CoverAsisWidget : NowPlayingWidget()
class GridAsisWidget : NowPlayingWidget()
class ConsoleAsisWidget : NowPlayingWidget()
class WaveAsisWidget : NowPlayingWidget()
class RecentAsisWidget : NowPlayingWidget()

@OptIn(UnstableApi::class)
open class NowPlayingWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) = redraw(context)

    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, options: Bundle) =
        redraw(context)

    override fun onDisabled(context: Context) = redraw(context)

    private fun redraw(context: Context) {
        val pending = goAsync()
        Widgets.refresh(context, rescan = true)?.invokeOnCompletion { pending?.finish() } ?: pending?.finish()
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action.orEmpty() !in ACTIONS) {
            super.onReceive(context, intent)
            return
        }
        val app = context.applicationContext as? TuneApp ?: return
        val pending = goAsync()
        app.store.scope.launch {
            try {
                withTimeoutOrNull(7_000L) {
                    val token = SessionToken(app, ComponentName(app, PlaybackService::class.java))
                    val future = MediaController.Builder(app, token).buildAsync()
                    try {
                        val player = future.await(app)
                        val item = player.currentMediaItem ?: return@withTimeoutOrNull
                        when (intent.action) {
                            PREVIOUS -> if (player.hasPreviousMediaItem()) player.seekToPreviousMediaItem() else player.seekTo(0)
                            NEXT -> if (player.hasNextMediaItem()) player.seekToNextMediaItem()
                                else player.sendCustomCommand(SessionCommand(QueueItems.EXTEND_WAVE, Bundle.EMPTY), Bundle.EMPTY).await(app)
                            LIKE -> {
                                // A launcher can keep showing an old card for a moment after a skip.
                                val uid = app.store.profile.value?.uid ?: return@withTimeoutOrNull
                                if (intent.data != likeKey(uid, item.mediaId) || OpenAudio.temporary(item.mediaId)) return@withTimeoutOrNull
                                val target = Bundle().apply {
                                    putString("widgetTrack", item.mediaId)
                                    putString("widgetOwner", uid)
                                }
                                player.sendCustomCommand(SessionCommand(QueueItems.LIKE, Bundle.EMPTY), target).await(app)
                            }
                            TOGGLE -> if (player.playWhenReady && player.playbackState != Player.STATE_ENDED) player.pause()
                            else {
                                if (player.playbackState == Player.STATE_ENDED) player.seekTo(0)
                                if (player.playbackState == Player.STATE_IDLE) player.prepare()
                                player.play()
                            }
                            else -> Unit
                        }
                        Unit
                    } finally {
                        MediaController.releaseFuture(future)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // The account or session may have gone away since the launcher last rendered.
            } finally {
                pending?.finish()
            }
        }
    }

    private suspend fun <T> ListenableFuture<T>.await(context: Context): T =
        suspendCancellableCoroutine { continuation ->
            addListener({
                if (continuation.isActive) continuation.resumeWith(runCatching { get() })
            }, ContextCompat.getMainExecutor(context))
        }

    companion object {
        internal fun update(context: Context, track: Track?, playing: Boolean, position: Long = 0L, speed: Float = 1f,
                            source: PlayContext = PlayContext()) {
            Widgets.changed(context, track, playing, position, speed, source)
        }

        internal fun refresh(context: Context) { Widgets.refresh(context) }
    }
}

private const val TOGGLE = "music.tune.android.WIDGET_TOGGLE"
private const val NEXT = "music.tune.android.WIDGET_NEXT"
private const val PREVIOUS = "music.tune.android.WIDGET_PREVIOUS"
private const val LIKE = "music.tune.android.WIDGET_LIKE"
private const val WAVE = "music.tune.android.SHORTCUT_WAVE"
private val ACTIONS = setOf(TOGGLE, NEXT, PREVIOUS, LIKE)
private fun likeKey(uid: String, track: String) = Uri.parse("asis-widget://like/" + digest("$uid:$track"))

internal data class WidgetState(
    val owner: String?, val track: Track?, val playing: Boolean = false, val position: Long = 0L,
    val speed: Float = 1f, val sampledAt: Long = SystemClock.elapsedRealtime(),
) {
    fun positionAt(now: Long): Long {
        val progress = if (playing) ((now - sampledAt).coerceAtLeast(0L) * speed).toLong() else 0L
        return (position + progress).coerceIn(0L, track?.duration?.takeIf { it > 0L } ?: Long.MAX_VALUE)
    }
}

internal enum class WidgetSize(val provider: Class<out NowPlayingWidget>, val width: Int, val height: Int, val layout: Int) {
    COMPACT(CompactPlayingWidget::class.java, 180, 48, R.layout.compact_playing_widget),
    CLASSIC(NowPlayingWidget::class.java, 250, 110, R.layout.now_playing_widget),
    LARGE(LargePlayingWidget::class.java, 250, 180, R.layout.large_playing_widget),
    COVER(CoverAsisWidget::class.java, 150, 126, R.layout.cover_asis_widget),
    GRID(GridAsisWidget::class.java, 110, 110, R.layout.grid_asis_widget),
    CONSOLE(ConsoleAsisWidget::class.java, 224, 64, R.layout.console_asis_widget),
    WAVE(WaveAsisWidget::class.java, 232, 108, R.layout.wave_asis_widget),
    RECENT(RecentAsisWidget::class.java, 246, 134, R.layout.recent_asis_widget);

    fun resized(width: Int, height: Int) = when (this) {
        COMPACT, CLASSIC, LARGE -> fit(width, height)
        else -> this
    }

    val hasCover get() = this == COMPACT || this == CLASSIC || this == LARGE || this == COVER || this == GRID

    companion object {
        fun fit(width: Int, height: Int) = when {
            width >= 240 && height >= 164 -> LARGE
            width >= 220 && height >= 96 -> CLASSIC
            else -> COMPACT
        }
    }
}

/** Event driven. The launcher runs its own chronometer, no periodic alarm or playback polling. */
private object Widgets {
    private var current: WidgetState? = null
    private var installed: List<Pair<Int,WidgetSize>>? = null
    private var scannedAt=0L
    private var refreshJob: Job? = null
    private var accountChanges: Job? = null
    private var coverKey: WatchArtwork? = null
    private var cover: Bitmap? = null

    private val slots = intArrayOf(R.id.widget_slot1, R.id.widget_slot2, R.id.widget_slot3)
    private val labels = intArrayOf(R.id.widget_label1, R.id.widget_label2, R.id.widget_label3)
    private val images = intArrayOf(R.id.widget_image1, R.id.widget_image2, R.id.widget_image3)

    fun changed(context: Context, track: Track?, playing: Boolean, position: Long, speed: Float, source: PlayContext) {
        val store = (context.applicationContext as? TuneApp)?.store ?: return
        val uid = store.profile.value?.uid
        val display = when {
            uid == null || track == null -> null
            // Temporary files can have personal filenames. Do not copy their metadata to a launcher.
            OpenAudio.temporary(track.id) -> Track(track.id, "Аудио с устройства", duration = track.duration)
            else -> track
        }
        if (playing && uid != null && display != null &&
            (current?.track?.id != display.id || current?.playing != true || current?.owner != uid)) {
            WidgetShelf.current(display, source)?.let { WidgetShelf.record(store, uid, it) }
        }
        current = WidgetState(uid, display, playing, position, speed)
        refresh(context)
    }

    fun refresh(context: Context, rescan: Boolean = false): Job? {
        val app = context.applicationContext as? TuneApp ?: return null
        // A launcher update can be coalesced with the next playback event.
        // Invalidate before debouncing so a new widget never misses its first draw.
        if(rescan || SystemClock.elapsedRealtime()-scannedAt>=120_000L)installed=null
        if(installed?.isEmpty()==true)return null
        if (!app.packageManager.hasSystemFeature(PackageManager.FEATURE_APP_WIDGETS)) return null
        val manager = AppWidgetManager.getInstance(app) ?: return null
        val store = app.store
        refreshJob?.cancel()
        return store.scope.launch {
            // Media3 often emits a transition, a seek and play state in the same frame.
            delay(40)
            try {
                val targets = installed ?: withContext(Dispatchers.IO) {
                    WidgetSize.values().flatMap { size ->
                        manager.getAppWidgetIds(ComponentName(app, size.provider)).map { id -> id to size }
                    }
                }.also {
                    installed=it
                    scannedAt=SystemClock.elapsedRealtime()
                }
                if (targets.isEmpty()) {
                    cover = null
                    coverKey = null
                    accountChanges?.cancel()
                    accountChanges = null
                    return@launch
                }
                if (accountChanges == null) accountChanges = store.scope.launch {
                    combine(store.profile, store.likes) { profile, likes ->
                        profile?.uid to likes
                    }.drop(1).collect { (account, _) ->
                        if (current?.owner != account) {
                            current = null
                            cover = null
                            coverKey = null
                        }
                        refresh(app)
                    }
                }
                val uid = store.profile.value?.uid
                val state = current?.takeIf { it.owner == uid } ?: withContext(Dispatchers.IO) { restore(store, uid) }
                if (store.profile.value?.uid != uid) return@launch
                current = state
                val artwork = watchLocalArtwork(state.track)
                if (coverKey != artwork) {
                    coverKey = artwork
                    cover = null
                }
                val thumbnail = cover
                val liked = state.track?.id?.let { it in store.likes.value } == true
                val accent = WidgetArt.accent(app)
                val recent = if (uid != null && targets.any { it.second == WidgetSize.RECENT })
                    WidgetShelf.recents(store, uid) else emptyList()
                val layouts = withContext(Dispatchers.IO) {
                    val rendered = mutableMapOf<Int, Int>()
                    for ((id, preferred) in targets) try {
                        val options = manager.getAppWidgetOptions(id)
                        val landscape = app.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
                        val width = options.getInt(if (landscape) AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH
                            else AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH).takeIf { it > 0 } ?: preferred.width
                        val height = options.getInt(if (landscape) AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT
                            else AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT).takeIf { it > 0 } ?: preferred.height
                        val size = preferred.resized(width, height)
                        val views = render(app, size, state, liked, accent, thumbnail, width, recent)
                        WidgetArt.background(app, width, height)?.let { views.setImageViewBitmap(R.id.widget_background, it) }
                        currentCoroutineContext().ensureActive()
                        if(store.profile.value?.uid!=uid)break
                        manager.updateAppWidget(id, views)
                        if (size.hasCover) rendered[id] = size.layout
                    } catch(cancelled:CancellationException) {
                        throw cancelled
                    } catch(_:RuntimeException) {
                        // A widget can disappear while Android is supplying its size.
                        // Continue updating other widgets and rescan on the next change.
                        installed=null
                    }
                    rendered
                }
                // The first draw never waits for the network. Only a bounded thumbnail
                // crosses the launcher boundary, never the original URI or the user's token.
                recent.forEachIndexed { index, card ->
                    val url = card.cover ?: return@forEachIndexed
                    launch(Dispatchers.IO) {
                        try {
                            val src = withTimeoutOrNull(3_500L) {
                                loadWatchCover(store, app.imageLoader, WatchArtwork(url), 112)
                            } ?: return@launch
                            val edge = maxOf(src.width, src.height)
                            val icon = if (edge <= 112) src else Bitmap.createScaledBitmap(src,
                                (src.width * 112 / edge).coerceAtLeast(1), (src.height * 112 / edge).coerceAtLeast(1), true)
                            val patch = RemoteViews(app.packageName, WidgetSize.RECENT.layout)
                            patch.setImageViewBitmap(images[index], icon)
                            for ((id, type) in targets) if (type == WidgetSize.RECENT) {
                                currentCoroutineContext().ensureActive()
                                if (store.profile.value?.uid == uid) manager.partiallyUpdateAppWidget(id, patch)
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            // Keep the readable label if a cover is missing or the widget was removed.
                        }
                    }
                }
                if (layouts.isNotEmpty() && artwork != null && thumbnail == null) {
                    val image = withTimeoutOrNull(3_500L) {
                        withContext(Dispatchers.IO) {
                            val src = loadWatchCover(store, app.imageLoader, artwork, 160) ?: return@withContext null
                            val edge = maxOf(src.width, src.height)
                            if (edge <= 160) src else Bitmap.createScaledBitmap(src,
                                (src.width * 160 / edge).coerceAtLeast(1), (src.height * 160 / edge).coerceAtLeast(1), true)
                        }
                    } ?: return@launch
                    if (store.profile.value?.uid != uid || coverKey != artwork) return@launch
                    cover = image
                    withContext(Dispatchers.IO) {
                        for ((id, layout) in layouts) {
                            currentCoroutineContext().ensureActive()
                            val patch = RemoteViews(app.packageName, layout)
                            patch.setImageViewBitmap(R.id.widget_cover, image)
                            manager.partiallyUpdateAppWidget(id, patch)
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // A removed widget or a restarting launcher must never interrupt playback.
            }
        }.also { refreshJob = it }
    }

    // Do not revive the player or copy metadata into new, account-independent preferences.
    private fun restore(store: MusicStore, uid: String?): WidgetState {
        if (uid == null) return WidgetState(null, null)
        val prefs = store.preferences
        val raw = prefs.getString("queue:$uid", null) ?: return WidgetState(uid, null)
        val track = optional {
            val queue = JSONArray(raw)
            if (queue.length() == 0) return@optional null
            val row = queue.optJSONObject(prefs.getInt("queueIndex:$uid", 0).coerceIn(0, queue.length() - 1))
            row?.optString("track")?.let { Track.parse(JSONObject(it)) }
        }
        return WidgetState(uid, track?.takeUnless { OpenAudio.temporary(it.id) },
            position = prefs.getLong("queuePosition:$uid", 0L))
    }

    private fun render(
        context: TuneApp, size: WidgetSize, state: WidgetState, liked: Boolean, accent: Int, image: Bitmap?, width: Int,
        recent: List<Card>
    ): RemoteViews {
        fun launch(action: String, id: Int) = PendingIntent.getActivity(context, id,
            Intent(context, MainActivity::class.java).setAction(action).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        fun command(action: String, id: Int, key: Uri? = null) = PendingIntent.getBroadcast(context, id,
            Intent(context, NowPlayingWidget::class.java).setAction(action).setData(key), PendingIntent.FLAG_IMMUTABLE)

        val track = state.track
        val playing = track != null && state.playing
        val views = RemoteViews(context.packageName, size.layout)
        fun select(token: String) = PendingIntent.getActivity(context, 49,
            Intent(context, MainActivity::class.java).setAction(WIDGET_SHORTCUT)
                .setData(Uri.parse("asis-widget://selection/" + token)).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE)
        val open = launch(MainActivity.OPEN_PLAYER, 40)
        val startWave = launch(WAVE, 41)
        val uid = state.owner
        if (size == WidgetSize.WAVE) {
            views.setTextColor(R.id.widget_wave, accent)
            views.setInt(R.id.widget_play, "setColorFilter", accent)
            views.setImageViewResource(R.id.widget_play, R.drawable.widget_play)
            views.setOnClickPendingIntent(R.id.widget_open, startWave)
            views.setOnClickPendingIntent(R.id.widget_play, startWave)
            views.setOnClickPendingIntent(R.id.widget_edit, select("edit"))
            listOf(R.id.widget_first, R.id.widget_second).forEachIndexed { index, id ->
                val card = uid?.let { WidgetShelf.pin(context.store, it, index) }
                views.setTextViewText(id, card?.title?.take(120) ?: context.getString(R.string.widget_pin))
                val token = if (uid != null && card != null) WidgetShelf.token(uid, card) else "pin" + index
                views.setOnClickPendingIntent(id, select(token))
            }
            return views
        }
        if (size == WidgetSize.RECENT) {
            views.setTextColor(R.id.widget_recent, accent)
            views.setOnClickPendingIntent(R.id.widget_recent, select("history"))
            slots.forEachIndexed { index, id ->
                val card = recent.getOrNull(index)
                views.setViewVisibility(id, if (card == null && index != 0) View.GONE else View.VISIBLE)
                views.setTextViewText(labels[index], card?.title?.take(120) ?: "Открыть историю")
                views.setImageViewResource(images[index], R.drawable.asis_mono)
                val token = if (uid != null && card != null) WidgetShelf.token(uid, card) else "history"
                views.setOnClickPendingIntent(id, select(token))
            }
            return views
        }
        // Below these widths a thumbnail would leave only two or three letters.
        val showCover = when (size) {
            WidgetSize.COMPACT -> width >= 216
            WidgetSize.CLASSIC -> width >= 248
            else -> true
        }
        if (size == WidgetSize.GRID) {
            if (image == null) views.setImageViewResource(R.id.widget_cover, R.drawable.asis_mono)
            else views.setImageViewBitmap(R.id.widget_cover, image)
            views.setContentDescription(R.id.widget_cover, track?.let { it.title + " · " + it.artistText } ?: "ASIS")
            views.setOnClickPendingIntent(R.id.widget_cover, open)
        } else if (size.hasCover) {
            views.setViewVisibility(R.id.widget_cover, if (showCover) View.VISIBLE else View.GONE)
            views.setTextViewText(R.id.widget_title, track?.title?.take(240) ?: "ASIS")
            views.setTextViewText(R.id.widget_artist, track?.artistText?.take(240) ?: context.getString(R.string.shortcut_wave))
            if (image == null) views.setImageViewResource(R.id.widget_cover, R.drawable.asis_mono)
            else views.setImageViewBitmap(R.id.widget_cover, image)
            views.setOnClickPendingIntent(R.id.widget_open, open)
        }
        views.setImageViewResource(R.id.widget_play, if (playing) R.drawable.widget_pause else R.drawable.widget_play)
        views.setInt(R.id.widget_play, "setColorFilter", accent)
        views.setContentDescription(R.id.widget_play, context.getString(when {
            track == null -> R.string.shortcut_wave
            playing -> R.string.widget_pause
            else -> R.string.widget_play
        }))
        views.setOnClickPendingIntent(R.id.widget_play, if (track == null) startWave else command(TOGGLE, 45))
        if (size == WidgetSize.COVER) return views
        views.setOnClickPendingIntent(R.id.widget_next, if (track == null) startWave else command(NEXT, 46))
        if (size == WidgetSize.CLASSIC || size == WidgetSize.LARGE) {
            views.setInt(R.id.widget_brand, "setColorFilter", accent)
            views.setTextColor(R.id.widget_wave, accent)
            views.setOnClickPendingIntent(R.id.widget_brand, open)
            views.setOnClickPendingIntent(R.id.widget_wave, startWave)
            views.setOnClickPendingIntent(R.id.widget_search, launch("music.tune.android.SHORTCUT_SEARCH", 42))
            views.setOnClickPendingIntent(R.id.widget_likes, launch("music.tune.android.SHORTCUT_LIKES", 43))
        }
        if (size == WidgetSize.LARGE || size == WidgetSize.CONSOLE || size == WidgetSize.GRID) {
            if (size != WidgetSize.GRID) views.setOnClickPendingIntent(R.id.widget_previous, if (track == null) startWave else command(PREVIOUS, 47))
            if (state.owner != null && track != null && !OpenAudio.temporary(track.id)) {
                views.setViewVisibility(R.id.widget_like, View.VISIBLE)
                views.setImageViewResource(R.id.widget_like, if (liked) R.drawable.widget_liked else R.drawable.widget_like)
                views.setInt(R.id.widget_like, "setColorFilter", if (liked) accent else Color.WHITE)
                views.setContentDescription(R.id.widget_like, context.getString(if (liked) R.string.widget_unlike else R.string.widget_like))
                views.setOnClickPendingIntent(R.id.widget_like, command(LIKE, 48, likeKey(state.owner, track.id)))
            } else views.setViewVisibility(R.id.widget_like, if (size == WidgetSize.GRID) View.INVISIBLE else View.GONE)
        }
        if (size == WidgetSize.LARGE) {
            val album = track?.album?.title?.take(240)
            views.setViewVisibility(R.id.widget_album, if (album.isNullOrBlank()) View.GONE else View.VISIBLE)
            views.setTextViewText(R.id.widget_album, album.orEmpty())
            val now = SystemClock.elapsedRealtime()
            val position = state.positionAt(now)
            val ticking = playing && state.speed == 1f
            views.setChronometer(R.id.widget_elapsed, now - position, null, ticking)
            if (!ticking) views.setTextViewText(R.id.widget_elapsed, timeLabel(position))
            views.setTextViewText(R.id.widget_duration, timeLabel(track?.duration ?: 0L))
        }
        return views
    }
}
