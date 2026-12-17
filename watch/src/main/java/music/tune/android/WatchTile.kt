package music.tune.android

import androidx.concurrent.futures.CallbackToFutureAdapter
import androidx.wear.protolayout.ActionBuilders as Action
import androidx.wear.protolayout.DimensionBuilders.dp
import androidx.wear.protolayout.LayoutElementBuilders as Layout
import androidx.wear.protolayout.ModifiersBuilders as Mod
import androidx.wear.protolayout.ResourceBuilders as Res
import androidx.wear.protolayout.TimelineBuilders
import androidx.wear.tiles.EventBuilders
import androidx.wear.tiles.RequestBuilders
import androidx.wear.tiles.TileBuilders.Tile
import androidx.wear.tiles.TileService
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.Executor

/** Standalone and remote playback use the same Media3 commands as the ASIS phone remote.
 * A click belongs to one track, one playback source and one rendered state. */
class WatchTile : TileService() {
    private val store get() = (application as TuneApp).store
    private val link by lazy { WatchLink(this) }

    internal companion object {
        const val FOCUS = "asis.watch.tile.focus"
        private const val MODE = "watch.tile.phoneOwner"
        private val serial = Mutex()
        private val frames = linkedMapOf<String, ByteArray>()
        private val buttons = linkedMapOf<Int, TileButtons>()
        private var visibleJob: Job? = null
        private var lastUpdate = 0L

        fun phoneMode(store: MusicStore): Boolean {
            val user = store.profile.value?.uid ?: return false
            return store.preferences.getString(MODE,null) == digest(user)
        }
        fun setMode(store: MusicStore, phone: Boolean) {
            val owner = if (phone) store.profile.value?.uid?.let(::digest) else null
            if (owner == store.preferences.getString(MODE,null)) return
            store.preferences.edit().putString(MODE,owner).apply()
            buttons.clear()
            update(store)
        }
        private fun update(store: MusicStore) {
            runCatching { getUpdater(store.context).requestUpdate(WatchTile::class.java) }
        }
    }

    override fun onTileEnterEvent(requestParams: EventBuilders.TileEnterEvent) {
        val app = store
        visibleJob?.cancel()
        visibleJob = app.scope.launch {
            if (android.os.SystemClock.elapsedRealtime() - lastUpdate > 1500) update(app)
            // Bound work even if Wear OS drops a leave callback.
            repeat(12) {
                delay(if (phoneMode(app)) 6000L else 4000L)
                update(app)
            }
        }
    }
    private fun stopPolling() {
        visibleJob?.cancel()
        visibleJob = null
    }
    override fun onTileLeaveEvent(requestParams: EventBuilders.TileLeaveEvent) = stopPolling()
    override fun onTileRemoveEvent(requestParams: EventBuilders.TileRemoveEvent) {
        stopPolling()
        buttons.clear()
        synchronized(frames) { frames.clear() }
    }

    private fun <T> future(block: suspend () -> T): ListenableFuture<T> =
        CallbackToFutureAdapter.getFuture { out ->
            val task = store.scope.launch {
                try { out.set(block()) } catch (e: Exception) { out.setException(e) }
            }
            out.addCancellationListener({ task.cancel() }, Executor { it.run() })
            "ASIS Watch tile"
        }

    private suspend fun read(remote: Boolean, owner: String, cmd: TileCommand?): Pair<WatchPhoneState, WatchArtwork?> {
        val op = cmd?.action ?: "state"
        if (remote) {
            // Older phone builds also support the remote, but do not validate tile commands.
            if (cmd != null) {
                val current = link.command("state")
                if (!tileActionCurrent(op,cmd.track,current.trackId,cmd.state,current.playing,current.liked))
                    return current to watchRemoteArtwork(current.cover)
            }
            val snap = link.command(op,trackId=cmd?.track,tileState=cmd?.state)
            return snap to watchRemoteArtwork(snap.cover)
        }
        var artwork: WatchArtwork? = null
        val args = JSONObject()
        if (cmd != null) args.put("tileTrack",cmd.track).put("tileState",cmd.state)
        val packet = PhoneRemote.control(applicationContext, store, op, WatchWire.id(), args,
            { store.profile.value?.uid == owner && !phoneMode(store) },
            { song -> artwork = watchLocalArtwork(song) })
        return WatchWire.state(packet) to artwork
    }

    override fun onTileRequest(requestParams: RequestBuilders.TileRequest): ListenableFuture<Tile> = future {
        serial.withLock {
            val owner = store.profile.value?.uid
            var remote = phoneMode(store)
            val slot = requestParams.tileId
            fun target() = owner?.let { digest(it) + if (remote) "/phone" else "/watch" }.orEmpty()
            val click = requestParams.currentState.lastClickableId
            val gesture = buttons[slot]?.command(click,target())
            if (gesture != null) buttons.remove(slot)
            if (gesture?.action == "mode" && (remote || link.paired())) {
                remote = !remote
                setMode(store,remote)
            }
            val cmd = gesture?.takeUnless { it.action == "mode" }
            val snap = if (owner == null) null else withTimeoutOrNull(5800L) {
                try { read(remote, owner, cmd) }
                catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) {
                    // A stale gesture can refresh the display but must never repeat an action.
                    if (cmd == null) null else try { read(remote, owner, null) }
                    catch (cancel: CancellationException) { throw cancel }
                    catch (_: Exception) { null }
                }
            }
            val art = snap?.second?.let {
                withTimeoutOrNull(1450L) {
                    loadWatchCover(store,WatchCoverView.loader(applicationContext),it,160)
                }
            }
            val state = snap?.first?.takeIf { it.trackId.isNotBlank() &&
                owner == store.profile.value?.uid && remote == phoneMode(store) }
            val ctl = owner?.let { TileButtons(WatchWire.id(),target(),state?.trackId.orEmpty(),
                state?.playing == true,state?.liked == true) }
            if (ctl == null) buttons.remove(slot) else buttons[slot] = ctl
            val size = requestParams.deviceConfiguration.let { minOf(it.screenWidthDp,it.screenHeightDp) }
                .takeIf { it in 100..600 }?.toFloat() ?: 192f
            val message = when {
                owner == null -> "Войти в ASIS"
                remote -> "Открыть пульт"
                else -> "Открыть ASIS"
            }
            val bitmap = withContext(Dispatchers.Default) {
                TileArtwork.draw(state,art.takeIf { state != null },message, remote, owner!=null)
            }
            val pixels = ByteBuffer.allocate(bitmap.byteCount).also { bitmap.copyPixelsToBuffer(it) }.array()
            bitmap.recycle()
            val version = MessageDigest.getInstance("SHA-256").digest(pixels).take(16)
                .joinToString("") { "%02x".format(it) }
            synchronized(frames) {
                frames[version] = pixels
                if (frames.size > 3) frames.remove(frames.keys.first())
            }
            val layout = Layout.Layout.Builder().setRoot(layout(size, state, ctl, message)).build()
            val entry = TimelineBuilders.TimelineEntry.Builder().setLayout(layout).build()
            lastUpdate = android.os.SystemClock.elapsedRealtime()
            Tile.Builder().setResourcesVersion(version)
                .setTileTimeline(TimelineBuilders.Timeline.Builder().addTimelineEntry(entry).build()).build()
        }
    }

    override fun onTileResourcesRequest(params: RequestBuilders.ResourcesRequest): ListenableFuture<Res.Resources> = future {
        val bytes = synchronized(frames) { frames[params.version] }
        val builder = Res.Resources.Builder().setVersion(params.version)
        if (bytes != null) {
            val image = Res.InlineImageResource.Builder().setData(bytes)
                .setWidthPx(TileArtwork.SIZE).setHeightPx(TileArtwork.SIZE)
                .setFormat(Res.IMAGE_FORMAT_RGB_565).build()
            builder.addIdToImageMapping("player", Res.ImageResource.Builder().setInlineResource(image).build())
        } else update(store)
        builder.build()
    }

    private fun layout(size: Float, state: WatchPhoneState?, ctl: TileButtons?, hint: String): Layout.Box {
        val scale = size / 192f
        fun hit(label: String, op: String, w: Int, h: Int): Layout.Box {
            val launch = op == "open" || ctl == null
            val action = if (launch) Action.LaunchAction.Builder().setAndroidActivity(Action.AndroidActivity.Builder()
                .setPackageName(packageName).setClassName(WatchActivity::class.java.name)
                .addKeyToExtraMapping(FOCUS, Action.AndroidBooleanExtra.Builder().setValue(true).build()).build()).build()
                else Action.LoadAction.Builder().build()
            val touch = Mod.Clickable.Builder().setId(if (launch) "open" else ctl!!.id(op)).setOnClick(action)
                .setMinimumClickableWidth(dp(w*scale)).setMinimumClickableHeight(dp(h*scale)).build()
            val info = Mod.Semantics.Builder().setContentDescription(label).build()
            return Layout.Box.Builder().setWidth(dp(w*scale)).setHeight(dp(h*scale))
                .setModifiers(Mod.Modifiers.Builder().setClickable(touch).setSemantics(info).build()).build()
        }
        val root = Layout.Box.Builder().setWidth(dp(size)).setHeight(dp(size))
            .addContent(Layout.Image.Builder().setResourceId("player").setWidth(dp(size)).setHeight(dp(size)).build())
        val mode = hit(if (phoneMode(store)) "Управлять часами" else "Управлять телефоном",
            if (phoneMode(store) || link.paired()) "mode" else "open",90,32)
        if (state == null) {
            val idle = Layout.Column.Builder().addContent(hit(hint,"open",156,134))
            if (ctl != null) idle.addContent(mode)
            return root.addContent(idle.build()).build()
        }
        val top = Layout.Row.Builder()
            .addContent(hit("Открыть управление безелем", "open",74,64))
            .addContent(hit(if (state.liked) "Убрать из любимых" else "Мне нравится", "like",56,64)).build()
        val transport = Layout.Row.Builder()
            .addContent(hit("Предыдущий трек","previous",48,44))
            .addContent(hit(if (state.playing) "Пауза" else "Играть","toggle",50,44))
            .addContent(hit("Следующий трек","next",48,44)).build()
        val controls = Layout.Column.Builder().addContent(top)
            .addContent(hit(state.title + ", " + state.artist,"open",164,34)).addContent(transport).addContent(mode).build()
        return root.addContent(controls).build()
    }
}

internal data class TileCommand(val action: String,val track: String,val state: Boolean)
internal class TileButtons(private val nonce: String, private val target: String, private val track: String,
                          private val playing: Boolean, private val liked: Boolean) {
    fun id(op: String) = "$nonce/$op"
    fun command(click: String, current: String): TileCommand? {
        if (current != target || target.isBlank()) return null
        if (click == id("mode")) return TileCommand("mode",track,false)
        if (track.isBlank()) return null
        val action = listOf("like","toggle","next","previous").firstOrNull { id(it) == click } ?: return null
        return TileCommand(action, track, if (action == "like") liked else playing)
    }
}

