package music.tune.android

import android.graphics.Color
import android.graphics.Rect
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.media3.common.Player
import java.util.Locale
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

internal fun MainActivity.showHqAudio(references: Boolean = false) {
    if (store.localRole() != null && !isFinishing && !isDestroyed) SqStudio(this, references).show()
}

private class SqStudio(private val host: MainActivity, private val references: Boolean) {
    private val ui = TuneUi(host)
    private val prefs = host.store.preferences
    private val owner = host.store.profile.value?.uid
    private val player get() = host.hqController()
    private val pure get() = !references && prefs.getBoolean("pureAudio", false)
    private val panel = ui.column().apply { setBackgroundColor(0xff0c0d10.toInt()) }
    private val sheet = host.bottomSheet(panel, dark = true, scrollContent = false)
    private val content = ui.column().apply {
        setPadding(ui.dp(16), 0, ui.dp(16), ui.dp(24))
    }
    private val signal = SqOutput(host) { failed ->
        if (failed) alert("Не удалось воспроизвести сигнал")
        updateSignal()
    }
    private var mix = SqMix()
    private var automatic = false
    private var autoAt = 0L
    private var a = -1L
    private var b = -1L
    private var repeatId: String? = null
    private var seekAfter = 0L
    private var hz = 1000
    private var source = SqSignal.TONE
    private var profile = 0
    private var endAt = 0L
    private val title = ui.line("", 15, bold = true)
    private val caption = ui.line("", 12, Palette.muted)
    private val car = SqCarView(ui) { setMix(mix.copy(point = it)) }
    private val stageLabel = ui.text("", 14, bold = true).apply { gravity = Gravity.CENTER }
    private val play = ui.glassCircleIcon(Symbol.PLAY, "Воспроизведение", 46, 20) {
        signal.stop()
        val p = player
        if (p?.currentMediaItem == null) alert("Сначала выберите трек или эталонную запись")
        else if (p.playWhenReady) p.pause()
        else {
            if (p.playbackState == Player.STATE_ENDED) p.seekTo(0)
            p.play()
        }
        updatePlayer()
    }
    private val stereo = button("Стерео") { setMix(SqMix()) }
    private val auto = button("Авто") {
        if (automatic) setMix(mix)
        else setMix(mix.copy(point = SqPoint.L), cycle = true)
    }
    private val phase = button("Инверсия R") { setMix(mix.copy(invertRight = !mix.invertRight)) }
    private val delayLabel = ui.text("", 14, bold = true)
    private val delay = slider(200, 100) { value ->
        if (pure) itIsPure() else setMix(mix.copy(delay = value - 100), automatic)
    }
    private val pureButton = button("Pure Audio") {
        if (!pure) {
            signal.stop()
            setMix(SqMix())
            clearLoop()
        }
        prefs.edit().putBoolean("pureAudio", !pure).apply()
        refresh()
    }
    private val start = button("Точка A") {
        val p = player
        if (p?.currentMediaItem == null || !p.isCurrentMediaItemSeekable) alert("Выберите трек с перемоткой")
        else {
            repeatId = currentId(p)
            a = p.currentPosition.coerceAtLeast(0)
            b = -1
            refreshLoop()
        }
    }
    private val finish = button("Точка B") {
        val p = player
        if (a < 0 || p == null || currentId(p) != repeatId) alert("Сначала отметьте точку A")
        else if (p.currentPosition < a + 750) alert("Между точками нужно хотя бы 0,75 секунды")
        else {
            b = p.currentPosition
            p.seekTo(a)
            refreshLoop()
        }
    }
    private val slots = (0..2).map { index ->
        button("Авто ${index+1}") {
            profile = index
            val saved = SqMix.decode(prefs.getString("sqProfile$index", null))
            if (saved == null) {
                refresh()
                alert("Пустой профиль. Настройте сцену и нажмите «Сохранить»")
            } else setMix(saved)
        }
    }
    private val frequency = ui.text("1 000 Гц", 15, Palette.accent, true)
    private val frequencyBar = slider(1000, (ln(50.0)/ln(1000.0)*1000).roundToInt()) {
        hz = (20 * 1000.0.pow(it / 1000.0)).roundToInt()
        frequency.text = "$hz Гц"
    }
    private val signals = SqSignal.entries.map { signalType ->
        button(signalType.label) {
            signal.stop()
            source = signalType
            updateSignal()
        }
    }
    private val generate = button("") { toggleSignal() }
    private val life = LifecycleEventObserver { _, event ->
        if (event == Lifecycle.Event.ON_PAUSE) {
            signal.stop()
            if (automatic) setMix(mix)
        }
        if (event == Lifecycle.Event.ON_STOP) sheet.dismiss()
    }

    private fun alert(message: String) = Toast.makeText(host, message, Toast.LENGTH_SHORT).show()
    private fun itIsPure() = alert("Для проверки сцены выключите Pure Audio")

    private fun setMix(value: SqMix, cycle: Boolean = false) {
        if (pure && value.active) {
            itIsPure()
            delay.progress = 100
            return
        }
        automatic = cycle
        autoAt = SystemClock.elapsedRealtime() + 3000
        mix = value
        SqScene.mix = value
        refresh()
    }

    private fun refresh() {
        car.setPoint(mix.point)
        stageLabel.text = when {
            pure -> "Pure Audio · Исходное стерео"
            automatic -> "Авто · ${mix.point?.title}"
            mix.point != null -> mix.point?.title
            else -> "Стерео · Выберите точку"
        }
        mark(auto, automatic)
        auto.text = if (automatic) "Стоп" else "Авто"
        mark(stereo, !mix.active)
        mark(phase, mix.invertRight)
        mark(pureButton, pure)
        pureButton.text = if (pure) "Pure Audio включён" else "Включить Pure Audio"
        delay.progress = mix.delay + 100
        delay.isEnabled = !pure
        val side = if (mix.delay < 0) "L" else "R"
        delayLabel.text = if (mix.delay == 0) "Задержка · 0 мс" else
            String.format(Locale.getDefault(), "Задержка %s · %.1f мс", side, abs(mix.delay) / 10f)
        slots.forEachIndexed { index, v -> mark(v, index == profile) }
        updateSignal()
    }

    private fun toggleSignal() {
        if (pure) { itIsPure(); return }
        if (signal.active) {
            signal.stop()
            return
        }
        player?.pause()
        endAt = SystemClock.elapsedRealtime() + if (source == SqSignal.SWEEP) 12000 else 6000
        signal.play(source, hz)
        updateSignal()
    }

    private fun updateSignal() {
        val active = signal.active
        signals.forEachIndexed { index, v -> mark(v, index == source.ordinal) }
        val tone = source == SqSignal.TONE
        frequency.visibility = if (tone) View.VISIBLE else View.GONE
        frequencyBar.visibility = frequency.visibility
        frequencyBar.isEnabled = !active
        mark(generate, active)
        generate.text = if (active) "Остановить сигнал" else
            "Включить на " + (if (source == SqSignal.SWEEP) "12 с" else "6 с")
    }

    private fun currentId(p: Player) = p.currentMediaItem?.let { "${p.currentMediaItemIndex}/${it.mediaId}" }
    private fun time(ms: Long): String {
        val s = ms.coerceAtLeast(0) / 1000
        return "${s / 60}:" + (s % 60).toString().padStart(2, '0')
    }

    private fun updatePlayer() {
        val p = player
        val isPlaying = p?.playWhenReady == true && p.playbackState != Player.STATE_ENDED
        if (isPlaying && signal.active) signal.stop()
        val icon = if (isPlaying) Symbol.PAUSE else Symbol.PLAY
        if (play.symbol != icon) {
            play.symbol = icon
            play.contentDescription = if (isPlaying) "Пауза" else "Воспроизвести"
            play.invalidate()
        }
        val name = p?.currentMediaItem?.mediaMetadata?.title?.toString()?.takeIf { it.isNotBlank() }
            ?: if (references) "Эталонная запись" else "Музыка"
        if (title.text != name) title.text = name
        val label = if (p?.currentMediaItem != null) time(p.currentPosition) + "  /  " + time(p.duration)
            else "Выберите трек в плеере"
        if (caption.text != label) caption.text = label
    }

    private val ticker = object : Runnable {
        override fun run() {
            if (!sheet.isShowing) return
            if (host.store.profile.value?.uid != owner || host.store.localRole() == null) {
                sheet.dismiss()
                return
            }
            val now = SystemClock.elapsedRealtime()
            if (automatic && now >= autoAt) {
                val next = ((mix.point?.ordinal ?: -1) + 1) % SqPoint.entries.size
                setMix(mix.copy(point = SqPoint.entries[next]), cycle = true)
            }
            val p = player
            if (a >= 0 && (p == null || repeatId != currentId(p))) clearLoop()
            if (b > a && a >= 0 && p?.isPlaying == true && now > seekAfter && p.currentPosition >= b) {
                seekAfter = now + 300
                p.seekTo(a)
            }
            if (signal.active) {
                val label = "Остановить · ${((endAt - now + 999) / 1000).coerceAtLeast(0)} с"
                if (generate.text != label) generate.text = label
            }
            updatePlayer()
            panel.postDelayed(this, if (b > a) 50L else 350L)
        }
    }

    private fun clearLoop() {
        a = -1
        b = -1
        repeatId = null
        refreshLoop()
    }

    private fun refreshLoop() {
        mark(start, a >= 0)
        mark(finish, b >= 0)
        start.text = if (a >= 0) "A  " + time(a) else "Точка A"
        finish.text = if (b >= 0) "B  " + time(b) else "Точка B"
    }

    private fun button(label: String, action: () -> Unit) = ui.button(label, click = action).apply {
        textSize = 13f
        setPadding(ui.dp(4),ui.dp(7),ui.dp(4),ui.dp(7))
        background = ui.touch(Palette.lifted, 14)
        minHeight = ui.dp(46)
    }
    private fun mark(button: TextView, selected: Boolean) {
        if (selected == button.isSelected) return
        button.isSelected = selected
        button.setTextColor(if (selected) Color.BLACK else Color.WHITE)
        button.background = ui.touch(if (selected) Palette.accent else Palette.lifted, 14)
    }
    private fun slider(limit: Int, value: Int, changed: (Int) -> Unit) = SeekBar(host).apply {
        max = limit
        progress = value
        thumbTintList = android.content.res.ColorStateList.valueOf(Palette.accent)
        progressTintList = thumbTintList
        splitTrack = false
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) changed(progress)
            }
            override fun onStartTrackingTouch(bar: SeekBar?) = Unit
            override fun onStopTrackingTouch(bar: SeekBar?) = Unit
        })
    }
    private fun group(vararg controls: View) {
        content.addView(ui.row().apply {
            controls.forEachIndexed { index, view ->
                addView(view,ui.weight().apply { if (index > 0) marginStart = ui.dp(6) })
            }
        },ui.full().apply { topMargin = ui.dp(7) })
    }
    private fun heading(text: String) {
        content.addView(ui.text(text, 17, bold = true), ui.full().apply { topMargin = ui.dp(22) })
    }
    private fun note(text: String) {
        content.addView(ui.text(text, 13, Palette.muted).apply { setLineSpacing(ui.dp(2).toFloat(),1f) },
            ui.full().apply { topMargin = ui.dp(6); bottomMargin = ui.dp(5) })
    }

    fun show() {
        panel.addView(ui.row().apply {
            setPadding(ui.dp(18),ui.dp(6),ui.dp(6),ui.dp(6))
            addView(ui.text("HQ Audio", 23, bold = true),ui.weight())
            addView(ui.line("SQ  /  СЦЕНА", 11, Palette.accent, true))
            addView(ui.icon(Symbol.CLOSE, "Закрыть студию") { sheet.dismiss() })
        },ui.full())
        panel.addView(ScrollView(host).apply {
            addView(content)
            isVerticalScrollBarEnabled = false
        }, LinearLayout.LayoutParams(-1,0,1f))
        content.addView(car, ui.full())
        content.addView(stageLabel, ui.full().apply { topMargin = ui.dp(6); bottomMargin = ui.dp(4) })
        group(stereo,auto,phase)
        note("Коснитесь точки на торпеде или зеркале. Для проверки позиции каналы сводятся в моно. Авто меняет точку каждые 3 секунды.")
        content.addView(ui.row().apply {
            background = ui.shape(0xff1b1c22.toInt(),18)
            setPadding(ui.dp(14),ui.dp(8),ui.dp(9),ui.dp(8))
            addView(ui.column().apply {
                addView(title)
                addView(ui.space(3))
                addView(caption)
            }, ui.weight())
            addView(play)
        },ui.full().apply { topMargin = ui.dp(8) })
        group(start, finish, button("Сброс A-B") { clearLoop() })
        if (!references) {
            group(button("Эталонные записи SQ") {
                signal.stop()
                sheet.dismiss()
                host.showSqReferences()
            })
            heading("Чистое воспроизведение")
            note("Только FLAC в основном плеере. Без эффектов, нормализации и переходов. Скорость 1×. Обработка в плеере идёт в PCM 16 бит. Формат выхода зависит от Android и подключения.")
            group(pureButton)
            val levels = SettingsGroup(ui, "", "").apply { normalization(prefs) }.view
            levels.setPadding(0,ui.dp(10),0,0)
            content.addView(levels,ui.full())
        }
        heading("Задержка каналов")
        note("Коррекция стереопары действует, пока открыта студия. Отдельные динамики регулируются на процессоре автомобиля.")
        content.addView(delayLabel,ui.full().apply { topMargin = ui.dp(8) })
        delay.contentDescription = "Задержка левого или правого канала"
        content.addView(delay, ui.full(46))
        group(button("L  +0,1 мс") { setMix(mix.copy(delay = (mix.delay-1).coerceAtLeast(-100))) },
            button("Сброс") { setMix(mix.copy(delay = 0)) },
            button("R  +0,1 мс") { setMix(mix.copy(delay = (mix.delay+1).coerceAtMost(100))) })
        heading("Профили автомобилей")
        note("Профиль хранит точку сцены, задержку и инверсию. Выберите номер, настройте звук и сохраните.")
        group(*slots.toTypedArray())
        group(button("Сохранить в выбранный профиль") {
            prefs.edit().putString("sqProfile$profile",mix.encode()).apply()
            alert("Профиль ${profile+1} сохранён")
        })
        heading("Тестовые сигналы")
        note("Перед запуском уменьшите громкость. Тест поставит трек на паузу. Уровень сигнала ограничен до −26 дБ относительно цифрового максимума.")
        group(signals[0],signals[1])
        group(signals[2],signals[3])
        content.addView(frequency,ui.full().apply { topMargin = ui.dp(12) })
        frequencyBar.contentDescription = "Частота тона"
        content.addView(frequencyBar,ui.full(46))
        group(generate)
        note("Сигнал остановится сам или при закрытии студии. Режим инверсии меняет полярность правого канала.")
        host.lifecycle.addObserver(life)
        sheet.setOnDismissListener {
            panel.removeCallbacks(ticker)
            host.lifecycle.removeObserver(life)
            signal.stop()
            SqScene.mix = SqMix()
        }
        sheet.window?.setWindowAnimations(R.style.TuneSheetAnimation)
        refresh()
        updatePlayer()
        sheet.show()
        val usable = Rect().also(host.window.decorView::getWindowVisibleDisplayFrame)
        sheet.window?.setLayout(min(usable.width(), ui.dp(560)),(usable.height()*.94f).roundToInt())
        panel.post(ticker)
    }
}
