package music.tune.android

import android.content.res.ColorStateList
import android.graphics.Color
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch

internal fun MainActivity.pcRemotePanel() {
    val uid = store.profile.value?.uid ?: return toast("Войдите в ASIS")
    if (pcRemoteSheet?.isShowing != true) ComputerPanel(this, uid).show()
}

private class ComputerPanel(private val host: MainActivity, private val uid: String) {
    private val ui = host.ui
    private val colors = ui.palette
    private val remote = host.store.pcRemote
    private val transfers = host.store.pcTransfers
    private val content = ui.column().apply { setPadding(ui.dp(20), ui.dp(14), ui.dp(20), ui.dp(24)) }
    private val dialog = host.bottomSheet(content)
    private val setup = ui.column()
    private val consent = ui.column()
    private val controls = ui.column()
    private val linkActions = ui.column()
    private val mirror = ui.button("Показать плеер телефона") { remote.toggleMirror() }
    private val status = ui.text("", 14, colors.muted)
    private val address = ui.text("", 15, colors.accentText, true)
    private val sync = ui.button("Подключить и сверить библиотеку", true) { connect(true) }
    private val transfer = ui.text("", 14, colors.muted)
    private val stopTransfer = ui.button("Остановить обмен") {
        if (transfers.state.value.uid == uid) transfers.stop()
    }
    private var pairing: Pair<String, String>? = null
    private var shown = remote.state.value
    private var transferSeen = false
    private var boundCover: String? = null
    private val art = ui.art(null, 240, corner = 10)
    private val title = ui.text("", 22, bold = true).apply {
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
    }
    private val artist = ui.line("", 15, colors.muted)
    private val like = ui.icon(Symbol.HEART, "Нравится") { send("like") }
    private val toggle = ui.icon(Symbol.PLAY, "Воспроизвести", Color.BLACK) {
        send(if (shown.playing) "pause" else "play")
    }.apply {
        background = ui.touch(colors.accent, 30)
        iconSize = 30
    }
    private val elapsed = ui.line("", 13, colors.muted)
    private val length = ui.line("", 13, colors.muted)
    private val percent = ui.line("", 14, colors.accentText, true)
    private val seek = slider("Позиция в треке", 1000, true)
    private val volume = slider("Громкость ASIS на ПК", 100, false)
    private val transport = ui.column()

    private fun View.showIf(show: Boolean) {
        visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun TextView.label(s: String) {
        if (text.toString() != s) text = s
    }

    private fun LinearLayout.item(view: View, gap: Int = 10) =
        addView(view, ui.full().apply { topMargin = ui.dp(gap) })

    private fun scan() {
        if (remote.state.value.let { it.connecting || it.connected }) return
        pairing = null
        consent.showIf(false)
        host.scanPcCode(remote = true) { raw ->
            if (!dialog.isShowing || host.store.profile.value?.uid != uid ||
                remote.state.value.let { it.connecting || it.connected }) return@scanPcCode
            val pair = raw?.let(BridgeWire::remotePairing)
            pairing = pair
            if (pair != null) {
                address.text = "ПК ${pair.first}"
                status.showIf(false)
                consent.showIf(true)
            } else {
                status.text = when {
                    raw == null -> "Сканирование отменено или камера недоступна."
                    BridgeWire.pairing(raw) != null -> "Это код для переноса файлов. На компьютере откройте код пульта."
                    else -> "Откройте свежий QR-код пульта в ASIS на компьютере."
                }
                status.showIf(true)
            }
        }
    }

    private fun connect(withFiles: Boolean) {
        val pair = pairing ?: return
        if (host.store.profile.value?.uid != uid) return
        if (remote.connect(pair.first, pair.second, withFiles)) {
            pairing = null
            consent.showIf(false)
        } else {
            status.text = remote.state.value.message.ifBlank { "Проверьте адрес и обновите код на компьютере." }
            status.showIf(true)
        }
    }

    private fun send(command: String, value: Long = 0, expected: String = shown.trackId) {
        val state = remote.state.value
        if (!state.connected || host.store.profile.value?.uid != uid) return
        if (command != "volume" && (expected.isBlank() || expected != state.trackId)) return
        if (command == "like" && !state.canLike) return
        if (!remote.send(command, value)) {
            status.text = state.message.ifBlank { "Команда не отправлена. Проверьте соединение с ПК." }
            status.showIf(true)
        }
    }

    private fun slider(name: String, limit: Int, timeline: Boolean) = SeekBar(host).apply {
        max = limit
        contentDescription = name
        thumbTintList = ColorStateList.valueOf(colors.accentText)
        progressTintList = thumbTintList
        splitTrack = false
        isSaveEnabled = false
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            private var track: String? = null
            private var duration = 0L

            override fun onStartTrackingTouch(bar: SeekBar) {
                track = shown.trackId
                duration = shown.duration
            }

            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                if (timeline) elapsed.label(timeLabel((if (track == null) shown.duration else duration) * progress / limit))
                else percent.label("$progress%")
                if (track == null) commit(progress, shown.duration, shown.trackId) // keyboard or accessibility
            }

            override fun onStopTrackingTouch(bar: SeekBar) {
                val id = track ?: return
                track = null
                commit(bar.progress, duration, id)
            }

            private fun commit(progress: Int, total: Long, id: String) {
                if (!timeline) send("volume", progress.toLong())
                else if (total > 0 && id == shown.trackId) send("seek", total * progress / limit, id)
                else render(remote.state.value)
            }
        })
    }

    private fun render(state: PcRemoteState) {
        shown = state
        val active = state.connected || state.connecting
        setup.showIf(!active)
        linkActions.showIf(active)
        controls.showIf(state.connected)
        if (active) pairing = null
        consent.showIf(pairing != null && !active)
        status.label(state.message)
        status.showIf(state.message.isNotBlank())
        if (!state.connected) return
        mirror.label(if (state.mirror) "Показать плеер телефона" else "Показать плеер ПК")
        val hasSong = state.hasTrack
        art.showIf(hasSong && state.cover != null)
        if (boundCover != state.cover) {
            art.bind(state.cover, 240)
            boundCover = state.cover
        }
        title.label(if (hasSong) state.title.ifBlank { "Без названия" } else "Выберите трек на ПК")
        artist.label(state.artist)
        artist.showIf(hasSong && state.artist.isNotBlank())
        transport.showIf(hasSong)
        like.showIf(hasSong && state.canLike)
        like.symbol = if (state.liked) Symbol.HEART_FILLED else Symbol.HEART
        like.tint = if (state.liked) colors.accentText else colors.text
        like.contentDescription = if (state.liked) "Убрать из избранного" else "Нравится"
        like.tooltipText = like.contentDescription
        like.invalidate()
        toggle.symbol = if (state.playing) Symbol.PAUSE else Symbol.PLAY
        toggle.contentDescription = if (state.playing) "Пауза" else "Продолжить"
        toggle.tooltipText = toggle.contentDescription
        toggle.invalidate()
        seek.isEnabled = state.duration > 0
        if (!seek.isPressed) {
            seek.progress = if (state.duration > 0) (state.position * seek.max / state.duration).toInt() else 0
            elapsed.label(timeLabel(state.position))
        }
        length.label(timeLabel(state.duration))
        if (!volume.isPressed) {
            volume.progress = state.volume
            percent.label("${state.volume}%")
        }
    }

    private fun renderTransfer(state: PcTransferState) {
        val active = state.active && state.uid == uid
        if (active) transferSeen = true
        sync.isEnabled = !state.active
        sync.alpha = if (state.active) .5f else 1f
        transfer.label(state.message)
        transfer.showIf(transferSeen && state.uid == uid && state.message.isNotEmpty())
        stopTransfer.showIf(active)
    }

    fun show() {
        content.item(ui.row().apply {
            addView(ui.text("Пульт компьютера", 21, bold = true), ui.weight())
            addView(ui.icon(Symbol.DOWN, "Свернуть пульт") { dialog.dismiss() })
        }, 0)
        content.item(status, 4)
        content.item(setup, 0)
        setup.item(ui.text("Войдите в один аккаунт и подключите устройства к одной сети Wi-Fi. На компьютере откройте QR-код пульта в настройках ASIS.", 15))
        setup.item(ui.button("Сканировать QR-код пульта") { scan() })
        setup.item(consent)
        consent.item(address, 0)
        consent.item(ui.text("Проверьте адрес на экране ПК. При сверке ASIS передаст личные треки, обложки и тексты в обе стороны в фоне. При совпадении записей приоритет у ПК.", 14, colors.muted))
        consent.item(sync)
        consent.item(ui.button("Только пульт") { connect(false) })
        content.item(controls, 0)
        controls.item(ui.row().apply {
            addView(art, LinearLayout.LayoutParams(ui.dp(62), ui.dp(62)).apply { marginEnd = ui.dp(12) })
            addView(ui.column().apply {
                item(title, 0)
                item(artist, 3)
            }, ui.weight())
            addView(like)
        })
        controls.item(transport, 0)
        transport.addView(seek, ui.full(44))
        transport.item(ui.row().apply {
            addView(elapsed, ui.weight())
            addView(length)
        }, 0)
        transport.item(ui.row().apply {
            gravity = Gravity.CENTER
            addView(ui.icon(Symbol.PREVIOUS, "Предыдущий трек") { send("previous") })
            addView(toggle, LinearLayout.LayoutParams(ui.dp(56), ui.dp(56)).apply {
                marginStart = ui.dp(16)
                marginEnd = ui.dp(16)
            })
            addView(ui.icon(Symbol.NEXT, "Следующий трек") { send("next") })
        })
        controls.item(ui.row().apply {
            addView(ui.line("Громкость на ПК", 14, colors.muted), ui.weight())
            addView(percent)
        }, 16)
        controls.addView(volume, ui.full(44))
        controls.item(mirror)
        content.item(transfer)
        content.item(stopTransfer)
        content.item(linkActions, 0)
        linkActions.item(ui.button("Свернуть", true) { dialog.dismiss() })
        linkActions.item(ui.button("Отключить пульт") { remote.disconnect() })
        render(remote.state.value)
        renderTransfer(transfers.state.value)
        host.pcRemoteSheet = dialog
        dialog.show()
        dialog.window?.setLayout(minOf(ui.dp(520), host.resources.displayMetrics.widthPixels), -2)
        val observer = host.lifecycleScope.launch {
            host.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { host.store.profile.collect { if (it?.uid != uid) dialog.dismiss() } }
                launch { remote.state.collect(::render) }
                launch { transfers.state.collect(::renderTransfer) }
            }
        }
        dialog.setOnDismissListener {
            observer.cancel()
            pairing = null
            if (host.pcRemoteSheet === dialog) {
                host.bridgeScanResult = null
                host.pcRemoteSheet = null
            }
        }
    }
}
