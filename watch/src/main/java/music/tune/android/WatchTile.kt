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
        // The system can outlive our process and still display a clickable frame.
        // Store only its nonce, target/track digests and two flags, never artwork or titles.
        private fun controls(store: MusicStore) = store.context.getSharedPreferences("asis.watch.tile.buttons",0)
        private var visibleJob: Job? = null
        private var lastUpdate = 0L
        private var lastPlaying = false

        fun phoneMode(store: MusicStore): Boolean {
            val user = store.profile.value?.uid ?: return false
            return store.preferences.getString(MODE,null) == digest(user)
        }
        fun setMode(store: MusicStore, phone: Boolean) {
            val owner = if (phone) store.profile.value?.uid?.let(::digest) else null
            if (owner == store.preferences.getString(MODE,null)) return
            store.preferences.edit().putString(MODE,owner).apply()
            controls(store).edit().clear().apply()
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
            val until = android.os.SystemClock.elapsedRealtime() + 72_000L
            val power = app.context.getSystemService(android.os.PowerManager::class.java)
            while (isActive && app.profile.value != null) {
                delay(WatchEnginePolicy.tileDelay(phoneMode(app), lastPlaying))
                if (power?.isInteractive == false || app.profile.value == null ||
                    android.os.SystemClock.elapsedRealtime() >= until) break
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
        controls(store).edit().clear().apply()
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
            val prefs = controls(store)
            val key = "slot.$slot"
            val saved = prefs.getString(key,null)
            val previous = TileButtons.restore(saved,target())
            val gesture = previous?.command(click,target())
            // Consume before any suspension. A later request carrying lastClickableId
            // must never toggle back or skip a second track.
            if (gesture != null) prefs.edit().remove(key).apply()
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
            val ctl = owner?.takeIf { it==store.profile.value?.uid && remote==phoneMode(store) }?.let {
                TileButtons.frame(previous.takeIf { gesture==null },target(),state)
            }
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
            val packed = ctl?.pack()
            if (owner==store.profile.value?.uid && remote==phoneMode(store) &&
                (gesture!=null || packed!=saved)) prefs.edit().putString(key,packed).apply()
            val layout = Layout.Layout.Builder().setRoot(layout(size, state, ctl, message)).build()
            val entry = TimelineBuilders.TimelineEntry.Builder().setLayout(layout).build()
            lastUpdate = android.os.SystemClock.elapsedRealtime()
            lastPlaying = state?.playing == true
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
        // A non-overlapping grid covers the whole dial. No parent click handler
        // competes with the actual buttons for taps on Wear OS.
        fun open(w:Int,h:Int) = hit("Открыть управление безелем","open",w,h)
        val mode = hit(if (phoneMode(store)) "Управлять часами" else "Управлять телефоном",
            if (phoneMode(store) || link.paired()) "mode" else "open",90,32)
        val bottom = Layout.Row.Builder().addContent(open(51,32)).addContent(mode)
            .addContent(open(51,32)).build()
        if (state == null) {
            if (ctl==null) return root.addContent(hit(hint,"open",192,192)).build()
            return root.addContent(Layout.Column.Builder().addContent(hit(hint,"open",192,152))
                .addContent(bottom).addContent(open(192,8)).build()).build()
        }
        val heart = Layout.Column.Builder().addContent(open(54,12))
            .addContent(hit(if (state.liked) "Убрать из любимых" else "Мне нравится", "like",54,54))
            .addContent(open(54,8)).build()
        val top = Layout.Row.Builder().addContent(open(103,74)).addContent(heart)
            .addContent(open(35,74)).build()
        val transport = Layout.Row.Builder()
            .addContent(open(23,46))
            .addContent(hit("Предыдущий трек","previous",48,46))
            .addContent(hit(if (state.playing) "Пауза" else "Играть","toggle",50,46))
            .addContent(hit("Следующий трек","next",48,46))
            .addContent(open(23,46)).build()
        val controls = Layout.Column.Builder().addContent(top)
            .addContent(hit(state.title + ", " + state.artist,"open",192,32))
            .addContent(transport).addContent(bottom).addContent(open(192,8)).build()
        return root.addContent(controls).build()
    }
}

internal data class TileCommand(val action: String,val track: String,val state: Boolean)
internal class TileButtons(private val nonce: String, private val target: String, private val track: String,
                          private val playing: Boolean, private val liked: Boolean) {
    companion object {
        // Refreshing elapsed time, volume or art must not invalidate the visible controls.
        fun frame(previous: TileButtons?, target: String, song: WatchPhoneState?): TileButtons {
            val track=song?.trackId.orEmpty()
            val playing=song?.playing==true
            val liked=song?.liked==true
            return previous?.takeIf { it.target==target && it.track==track &&
                it.playing==playing && it.liked==liked }
                ?: TileButtons(WatchWire.id(),target,track,playing,liked)
        }
        fun restore(saved: String?, current: String): TileButtons? {
            if (saved==null || current.isBlank() || saved.length>220) return null
            val f=saved.split('|')
            if(f.size!=5 || f[1]!=current || !WatchWire.validId(f[0]) ||
                (f[2].isNotEmpty() && !f[2].matches(Regex("[a-f0-9]{64}")))) return null
            return TileButtons(f[0],current,f[2],f[3].toBooleanStrictOrNull() ?: return null,
                f[4].toBooleanStrictOrNull() ?: return null)
        }
    }
    fun pack() = "$nonce|$target|$track|$playing|$liked"
    fun id(op: String) = "$nonce/$op"
    fun command(click: String, current: String): TileCommand? {
        if (current != target || target.isBlank()) return null
        if (click == id("mode")) return TileCommand("mode",track,false)
        if (track.isBlank()) return null
        val action = listOf("like","toggle","next","previous").firstOrNull { id(it) == click } ?: return null
        return TileCommand(action, track, if (action == "like") liked else playing)
    }
}

