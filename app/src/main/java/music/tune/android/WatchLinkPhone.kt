package music.tune.android

import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Context
import android.media.AudioManager
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.WindowManager
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import androidx.media3.session.SessionResult
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.WearableListenerService
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** No request can authorize a different node, account, public key or expired session. */
internal class WatchRequest(
    val node: String, val id: String, val key: String, val owner: String, val deadline: Long,
    val grant: String? = null,
) {
    fun pending(now: Long, account: String?) = now < deadline && account == owner
    fun approved() = WatchRequest(node, id, key, owner, deadline, WatchWire.id())
    fun completes(now: Long, account: String?, source: String, proof: String): Boolean =
        pending(now, account) && grant != null && grant == proof && source == node
}

// State is accessed only on the main dispatcher. A process restart cancels unanswered requests.
private object PhonePairing {
    val request = MutableStateFlow<WatchRequest?>(null)
    private var expiry: Job? = null

    fun clear(expected: WatchRequest?) {
        if (request.value !== expected) return
        request.value = null
        expiry?.cancel()
        expiry = null
    }

    private fun receive(store: MusicStore, source: String, id: String, key: String): String? {
        val owner = store.profile.value?.uid ?: return "logout"
        if (store.offline) return "logout"
        if (request.value != null) return "busy"
        if (runCatching { WatchWire.recipient(key) }.isFailure) return "denied"
        val entry = WatchRequest(source, id, key, digest(owner), SystemClock.elapsedRealtime() + WatchWire.WINDOW_MS)
        request.value = entry
        expiry = store.scope.launch {
            delay(WatchWire.WINDOW_MS)
            if (request.value?.id == id) request.value = null
        }
        // Only the explicit confirmation in the foreground may send an approval.
        return null
    }

    suspend fun handle(ctx: Context, store: MusicStore, source: String, data: JSONObject) {
        val id = data.getString("id")
        val action = data.optString("action")
        val uid = store.profile.value?.uid
        val owner = uid?.let(::digest)
        val now = SystemClock.elapsedRealtime()
        val entry = request.value
        if (entry != null && !entry.pending(now, owner)) clear(entry)
        val binding = WatchBinding(ctx)
        fun response(status: String) = WatchWire.reply(id, status)
        val result = when (action) {
            "cancel" -> {
                if (entry != null && entry.node == source && entry.id == id) clear(entry)
                return
            }
            "pair" -> response(receive(store, source, id, data.optString("key")) ?: return)
            "finish" -> {
                val proof = data.optString("link")
                if (uid != null && entry?.completes(now, owner, source, proof) == true) {
                    binding.set(source, uid, proof)
                    clear(entry)
                    response("linked")
                } else response("denied")
            }
            else -> {
                if (!WatchWire.action(action)) return
                val instance = data.optString("link")
                fun permitted() = binding.get()?.permits(source, store.profile.value?.uid?.let(::digest), instance) == true
                when {
                    uid == null -> response("logout")
                    !permitted() -> response("revoked")
                    else -> PhoneRemote.control(ctx, store, action, id, data, ::permitted)
                }
            }
        }
        ctx.sendWatch(source, WatchWire.REPLY, result)
    }

    fun reject(ctx: Context, store: MusicStore, entry: WatchRequest) {
        if (request.value !== entry) return
        clear(entry)
        val app = ctx.applicationContext
        store.scope.launch {
            runCatching { withTimeout(3_000) {
                app.sendWatch(entry.node, WatchWire.REPLY, WatchWire.reply(entry.id, "denied"))
            } }
        }
    }

    suspend fun approve(host: MainActivity, entry: WatchRequest, visible: () -> Boolean) {
        if (request.value !== entry || entry.grant != null) return
        val store = host.store
        val next = entry.approved()
        request.value = next
        fun valid() = visible() && host.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
            host.getSystemService(KeyguardManager::class.java)?.isDeviceLocked == false &&
            next === request.value && next.pending(SystemClock.elapsedRealtime(), store.profile.value?.uid?.let(::digest))
        try {
            withTimeout(8_000L) {
                check(valid() && host.localWatchNodes().any { it.id == next.node })
                check(valid())
                val session = requireNotNull(store.ynisonToken())
                val encrypted = withContext(Dispatchers.Default) {
                    WatchWire.seal(next.id, next.key, session, requireNotNull(next.grant))
                }
                check(valid() && session == store.ynisonToken())
                host.sendWatch(next.node, WatchWire.REPLY, encrypted)
            }
        } catch (_: Exception) {
            reject(host, store, next)
            if (visible()) host.toast("Не удалось связать устройства. Повторите на часах")
        }
    }
}

/** Google Play services authenticates the binder and the matching signed application.
 * Keep the callback alive for the bounded exchange even when ASIS has no visible activity. */
class WatchLinkPhoneService : WearableListenerService() {
    override fun onMessageReceived(event: MessageEvent) {
        if (event.path != WatchWire.REQUEST || event.sourceNodeId.isNullOrBlank()) return
        val data = WatchWire.read(event.data, 8192) ?: return
        if (event.data.size > 1024 && data.optString("action")!="movePlay") return
        val source = event.sourceNodeId
        val ctx = applicationContext
        val store = (application as TuneApp).store
        suspend fun deliver() {
            try {
                withTimeout(11_000L) {
                    if (ctx.localWatchNodes().any { it.id == source }) PhonePairing.handle(ctx, store, source, data)
                }
            } catch (_: Exception) {
                // Out-of-range devices receive no data. Never enqueue, persist or log messages.
            }
        }
        if (Looper.getMainLooper() == Looper.myLooper()) store.scope.launch { deliver() }
        else runBlocking { withContext(Dispatchers.Main.immediate) { deliver() } }
    }
}

@OptIn(UnstableApi::class)
internal object PhoneRemote {
    private val lock = Mutex()
    private var connection: ListenableFuture<MediaController>? = null
    private var release: Job? = null

    private suspend fun <T> ListenableFuture<T>.result(ctx: Context): T = suspendCancellableCoroutine { cont ->
        addListener({
            if (cont.isActive) {
                try { cont.resume(get()) }
                catch (e: Exception) { cont.resumeWithException(e) }
            }
        }, ContextCompat.getMainExecutor(ctx))
    }

    private fun disconnect() {
        PhoneWatchArtwork.clear()
        connection?.let { MediaController.releaseFuture(it) }
        connection = null
    }

    private suspend fun controller(ctx: Context): MediaController {
        val existing = connection
        if (existing != null) {
            val current = runCatching { existing.result(ctx) }.getOrNull()
            if (current?.isConnected == true) return current
            disconnect()
        }
        val session = SessionToken(ctx, ComponentName(ctx, PlaybackService::class.java))
        val future = MediaController.Builder(ctx,session).buildAsync()
        connection = future
        return future.result(ctx)
    }

    suspend fun control(ctx: Context, store: MusicStore, action: String, id: String, data: JSONObject,
                        permitted: () -> Boolean, localSong: ((Track?) -> Unit)? = null): JSONObject = lock.withLock {
        fun answer(status: String) = WatchWire.reply(id, status)
        if (!permitted()) return@withLock answer("revoked")
        release?.cancel()
        try {
            val player = controller(ctx)
            if (!permitted()) return@withLock answer("revoked")
            val current = player.currentMediaItem
            if (data.has("tileTrack")) {
                val track = QueueItems.track(current) ?: return@withLock answer("empty")
                val playing = player.playWhenReady && player.playbackState != Player.STATE_ENDED
                val expected = data.opt("tileState") as? Boolean
                if (!tileActionCurrent(action, data.optString("tileTrack"), digest(track.id),
                        expected, playing, track.id in store.likes.value)) return@withLock answer("changed")
            }
            when (action) {
                "moveRead","movePause" -> {
                    val info=QueueHandoff.snapshot(player) ?: return@withLock answer("empty")
                    if(action=="movePause") {
                        if(data.optString("expected")!=info.current) return@withLock answer("changed")
                        player.pause()
                    }
                    return@withLock answer("handoff").put("queue",info.pack())
                }
                "movePlay" -> {
                    val info=QueueHandoff.parse(data.optJSONObject("queue")) ?: return@withLock answer("empty")
                    val ready=try { info.resolve(store) } catch(e:CancellationException){throw e}
                        catch(_:Exception){return@withLock answer("empty")}
                    if(!permitted()) return@withLock answer("revoked")
                    ready.start(player,info.ms,info.playing)
                    return@withLock answer("handoff")
                }
                "wave" -> {
                    // Route through the phone's authenticated radio implementation and preferences.
                    player.shuffleModeEnabled = false
                    player.repeatMode = Player.REPEAT_MODE_OFF
                    player.setMediaItem(MediaItem.Builder().setMediaId("tune:wave").build())
                    player.prepare()
                    player.play()
                    withTimeoutOrNull(3_500) {
                        while (permitted() && QueueItems.track(player.currentMediaItem) == null) delay(100)
                    }
                }
                "toggle" -> {
                    if (current == null) return@withLock answer("empty")
                    if (player.playWhenReady && player.playbackState != Player.STATE_ENDED) player.pause()
                    else {
                        if (player.playbackState == Player.STATE_ENDED) player.seekTo(0)
                        if (player.playbackState == Player.STATE_IDLE) player.prepare()
                        player.play()
                    }
                }
                "next" -> {
                    if (current == null) return@withLock answer("empty")
                    if (player.hasNextMediaItem()) player.seekToNextMediaItem()
                    else if (QueueItems.context(current).let { it.wave != null || it.kind == "album" }) {
                        player.sendCustomCommand(SessionCommand(QueueItems.EXTEND_WAVE, Bundle.EMPTY), Bundle.EMPTY)
                    } else return@withLock answer("empty")
                }
                "previous" -> {
                    if (current == null) return@withLock answer("empty")
                    if (player.hasPreviousMediaItem()) player.seekToPreviousMediaItem() else player.seekTo(0)
                }
                "like" -> {
                    if (current == null) return@withLock answer("empty")
                    val args = Bundle().apply {
                        putString("widgetTrack", QueueItems.track(current)?.id)
                        putString("widgetOwner", store.profile.value?.uid)
                    }
                    val result = player.sendCustomCommand(SessionCommand(QueueItems.LIKE,Bundle.EMPTY), args).result(ctx)
                    if (result.resultCode != SessionResult.RESULT_SUCCESS) return@withLock answer("error")
                }
                "seek" -> {
                    val track = QueueItems.track(current) ?: return@withLock answer("empty")
                    val duration = player.duration.takeIf { it > 0 } ?: track.duration
                    if (player.isCurrentMediaItemSeekable) {
                        WatchWire.seekTarget(data, digest(track.id), duration)?.let { player.seekTo(it) }
                    }
                    // A stale gesture is acknowledged with the new song's actual state.
                }
                "volumeUp", "volumeDown" -> {
                    val audio = ctx.getSystemService(AudioManager::class.java) ?: return@withLock answer("error")
                    val step = if (action == "volumeUp") AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
                    audio.adjustStreamVolume(AudioManager.STREAM_MUSIC,step,0)
                }
                "state" -> Unit
                else -> return@withLock answer("denied")
            }
            if (!permitted()) return@withLock answer("revoked")
            val song = QueueItems.track(player.currentMediaItem)
            val playing = player.playWhenReady && player.playbackState != Player.STATE_ENDED
            val volume = runCatching {
                ctx.getSystemService(AudioManager::class.java)?.let { audio ->
                    val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                    if (max > 0) (100 * audio.getStreamVolume(AudioManager.STREAM_MUSIC) + max / 2) / max else null
                }
            }.getOrNull()
            answer("state").put("title",song?.title.orEmpty().take(260))
                .put("artist",song?.artistText.orEmpty().take(260))
                .put("trackId",song?.id?.let(::digest)).put("volumePercent",volume)
                .put("playing",playing).put("liked",song != null && song.id in store.likes.value)
                .put("position",player.currentPosition.coerceAtLeast(0))
                .put("duration",player.duration.takeIf { it > 0 } ?: song?.duration ?: 0L)
                .also {
                    if (action == "state" && data.optBoolean("lyrics") && song != null) {
                        val owner = store.profile.value?.uid
                        val edition = owner?.let { user -> store.files.playingLyricsRecording(user, song.id) }
                        if (owner != null && edition?.edition != AudioEdition.LOCAL) {
                            val marks = VocalSync.forPairedWatch(owner, song.id, edition, it.optLong("duration"))
                            WatchWire.withLyricEdition(it, song, marks)
                        }
                    }
                    if (localSong != null) localSong(song) else PhoneWatchArtwork.attach(store, song, data, it)
                }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            answer("error")
        } finally {
            // Polling reuses a single controller and leaves playback running when the watch sleeps.
            release = store.scope.launch {
                delay(12_000)
                disconnect()
            }
        }
    }
}

internal fun MainActivity.showWatchLink() {
    val uid = store.profile.value?.uid ?: return
    val binding = WatchBinding(this)
    var panelJob: Job? = null
    var downloadJob: Job? = null
    val panel = ToolPanel(this,"Часы Galaxy Watch") { panelJob?.cancel(); downloadJob?.cancel() }
    panel.sheet.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    panel.show()
    fun visible() = panel.sheet.isShowing && !isDestroyed && !isFinishing && uid == store.profile.value?.uid
    fun render(entry: WatchRequest?) {
        downloadJob?.cancel()
        panel.list.removeAllViews()
        val remote = binding.get()
        if (entry != null && entry.owner == digest(uid)) {
            if (entry.grant == null) {
                panel.section("Сверьте код на часах")
                panel.list.addView(ui.text(WatchWire.code(entry.id,entry.key),34,ui.palette.accentText,true).apply {
                    gravity = Gravity.CENTER
                    letterSpacing = .14f
                    background = ui.shape(ui.palette.lifted,18)
                    contentDescription = text.toString().toList().joinToString(" ")
                },ui.full(84).apply { topMargin = ui.dp(8); bottomMargin = ui.dp(8) })
                panel.note("Подтверждайте только свои часы с таким же кодом. Они получат доступ к текущему аккаунту Яндекса и смогут играть самостоятельно, в том числе через LTE.")
                if (remote != null) panel.note("После подключения прежний пульт будет отключён.")
                panel.list.addView(ui.button("Подтвердить вход",true) {
                    if (visible()) lifecycleScope.launch { PhonePairing.approve(this@showWatchLink,entry,::visible) }
                }.apply { filterTouchesWhenObscured = true },ui.full())
                panel.row("Отклонить",icon=Symbol.CLOSE) { PhonePairing.reject(this,store,entry) }
            } else {
                panel.section("Подключаем часы…")
                panel.note("Оставьте ASIS открытым на часах. Часы проверят вход через интернет.")
            }
        } else {
            val heading = ui.text("ASIS Watch",17,ui.palette.accentText,true).apply {
                setPadding(0,ui.dp(16),0,ui.dp(6))
            }
            panel.list.addView(heading,ui.full())
            var selected: AppUpdate? = null
            val download = ui.button("Установить APK на часы", true) {}
            panel.list.addView(download,ui.full())
            val hint = panel.note("Сохраните APK из GitHub в «Загрузки». Затем выберите его в WearPlay и отправьте на часы. Устанавливайте этот файл только на часы.")
            val original = hint.text
            // Show the exact release that will be passed to the verifier and exported.
            suspend fun resolveWatch(): AppUpdate {
                val release = selected ?: AppUpdates.companionApk()
                selected = release
                heading.text = release.watchHeading()
                return release
            }
            if (!store.offline) {
                download.isEnabled = false
                download.text = "Проверяю выпуск…"
                downloadJob = lifecycleScope.launch {
                    try {
                        resolveWatch()
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        hint.text = "Не удалось проверить версию часов. Нажмите кнопку, чтобы повторить."
                    } finally {
                        download.isEnabled = true
                        download.text = "Установить APK на часы"
                    }
                }
            }
            download.setOnClickListener {
                if (!visible() || downloadJob?.isActive == true) return@setOnClickListener
                downloadJob = lifecycleScope.launch {
                    download.isEnabled = false
                    download.text = "Проверяю выпуск…"
                    hint.text = original
                    try {
                        val apk = UpdateInstaller.watchApk(applicationContext, resolveWatch()) { progress ->
                            download.post {
                                if (download.isAttachedToWindow && !download.isEnabled)
                                    download.text = if (progress < 100) "Загрузка · $progress%" else "Проверяю подпись…"
                            }
                        }
                        if (visible() && download.isAttachedToWindow) saveWatchPackage.launch(apk.name)
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (e: MusicError) {
                        selected = null
                        heading.text = "ASIS Watch"
                        hint.text = e.message
                    } catch (_: Exception) {
                        hint.text = "Не удалось сохранить ASIS Watch. Попробуйте скачать APK часов со страницы релиза на GitHub."
                    } finally {
                        download.isEnabled = true
                        download.text = "Установить APK на часы"
                    }
                }
            }
            panel.section(if (remote?.owner == digest(uid)) "Пульт подключён" else "Подключение часов")
            panel.note("Откройте ASIS на часах рядом с телефоном и запустите вход. Включите Bluetooth на обоих устройствах. Здесь появится код для сверки.")
            panel.note("После входа можно слушать музыку на часах через Wi-Fi или LTE. Для управления плеером телефона держите устройства рядом.")
        }
        if (remote != null) {
            panel.row("Отключить пульт", "Убрать доступ к плееру телефона", Symbol.UNLOCK) {
                tuneConfirm("Отключить пульт?", "Отключить",
                    "Чтобы завершить и самостоятельный сеанс, выйдите из ASIS на часах.") {
                    if (visible() && binding.get() == remote) {
                        PhonePairing.request.value?.let { PhonePairing.reject(this,store,it) }
                        binding.forget()
                        render(null)
                    }
                }
            }
        }
        panel.section("Доступ к аккаунту")
        panel.note("Сеанс Яндекса передаётся однократно в зашифрованном виде. Отключение пульта или выход на телефоне не завершает вход на часах. Перед передачей часов другому человеку выйдите из ASIS на самих часах.")
        panel.scroll.scrollTo(0,0)
    }
    panelJob = lifecycleScope.launch {
        repeatOnLifecycle(Lifecycle.State.STARTED) {
            combine(PhonePairing.request, store.profile) { pending, user -> pending to user?.uid }.collect { (entry,user) ->
                if (user != uid) panel.sheet.dismiss()
                else if (visible()) render(entry)
            }
        }
    }
}

internal fun tileActionCurrent(action: String, expectedTrack: String, actual: String, state: Boolean?,
                              playing: Boolean, liked: Boolean): Boolean {
    if (expectedTrack.isBlank() || expectedTrack != actual || state == null) return false
    return when (action) {
        "like" -> liked == state
        "toggle" -> playing == state
        "previous", "next" -> true
        else -> false
    }
}
