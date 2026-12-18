package music.tune.android

import android.app.Dialog
import android.graphics.Color
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.media3.common.Player
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

internal fun MainActivity.showHqAudio(references: Boolean = false, startAt: SqMix? = null) {
    if (store.localRole() != null && !isFinishing && !isDestroyed) SqStudio(this, references).show(startAt)
}

private class SqStudio(private val host: MainActivity, private val references: Boolean) {
    private val ui = TuneUi(host)
    private val prefs = host.store.preferences
    private val owner = host.store.profile.value?.uid
    private val originalOutput = host.store.sqDevice()?.key
    private var lastRouteCheck = 0L
    private val player get() = host.hqController()
    private val pure get() = !references && prefs.getBoolean("pureAudio", false)
    private val panel = ui.column().apply { setBackgroundColor(0xff0c0d10.toInt()) }
    private val studio = Dialog(host, R.style.TuneTheme).apply {
        setOwnerActivity(host)
        window?.let { WindowCompat.setDecorFitsSystemWindows(it, false) }
    }
    private val content = ui.column().apply {
        setPadding(ui.dp(10), 0, ui.dp(10), ui.dp(24))
    }
    private val signal = SqOutput(host) { failed ->
        if (failed) alert("Не удалось воспроизвести сигнал")
        updateSignal()
    }
    private val preview = SqPreview()
    private val mix get() = preview.mix
    private var automatic = false
    private var autoAt = 0L
    private var a = -1L
    private var b = -1L
    private var repeatId: String? = null
    private var seekAfter = 0L
    private var hz = 1000
    private var source = SqSignal.TONE
    private var device = host.store.sqDevice()
    private var bank = device?.bank ?: SqBank()
    private var profile = bank.active
    private var drafts = bank.slots.toMutableList()
    private var comparing = false
    private val compare = button("Сравнить со стерео") {
        if (pure) itIsPure() else {
            comparing = !comparing
            if (comparing) preview.apply(SqMix(eq = SqEqualizer()))
            else preview.apply(drafts[profile].mix)
            refresh()
        }
    }
    private val enabled = button("SQ включён") {
        if (pure) itIsPure() else {
            val p = drafts[profile]
            drafts[profile] = p.copy(enabled = !p.enabled)
            applyDraft()
        }
    }
    private val eqLabel = ui.text("", 13, Palette.muted)
    private fun applyDraft() {
        comparing = false
        automatic = false
        val slot = drafts[profile]
        preview.apply(if (slot.enabled && !pure) slot.mix else SqMix())
        refresh()
    }
    private fun persist(data: SqBank, reset: Boolean = false): Boolean {
        val route = device ?: return false
        if (pure || !host.store.saveSqBank(route, data, reset)) {
            alert("Проверьте выход и режим Pure Audio")
            return false
        }
        device = route.copy(bank = data, pure = false)
        bank = data
        profile = data.active
        return true
    }
    private fun resetProfiles(all: Boolean) {
        android.app.AlertDialog.Builder(host)
            .setMessage(if (all) "Сбросить все профили SQ и черновики для всех выходов этого аккаунта на устройстве?" else "Удалить настройки только выбранного профиля?")
            .setNegativeButton("Отмена", null).setPositiveButton("Сбросить") { _, _ ->
                val data = if (all) SqBank() else bank.save(SqProfile.initial(profile))
                if (persist(data, all)) {
                    if (all) drafts = data.slots.toMutableList() else drafts[profile] = data.selected
                    applyDraft()
                }
            }.show()
    }
    private fun rename() {
        val input = android.widget.EditText(host).apply { setSingleLine(); setText(drafts[profile].name); selectAll() }
        android.app.AlertDialog.Builder(host).setTitle("Название профиля").setView(input)
            .setNegativeButton("Отмена", null).setPositiveButton("Применить") { _, _ ->
                val name = input.text.toString().trim().take(24)
                if (name.isNotBlank()) {
                    drafts[profile] = drafts[profile].copy(name = name)
                    refresh()
                }
            }.show()
    }
    private var endAt = 0L
    private val title = ui.line("", 17, bold = true)
    private val caption = ui.line("", 13, Palette.muted)
    private val car = SqCarView(ui) { if (!pure) setMix(mix.stageAt(it)) }
    private val stageLabel = ui.line("", 15, Palette.accent, true).apply { gravity = Gravity.CENTER }
    private val pureNotice = button("Выключить Pure Audio для настройки сцены", ::togglePure).apply {
        maxLines = 2
        background = ui.touch(AppAccents.tint(0x26), 16)
    }
    private val play = ui.glassCircleIcon(Symbol.PLAY, "Воспроизведение", 52, 23) {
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
    private val stereo = button("Стерео") { setMix(mix.stageAt(1000)) }
    private val auto = button("Авто") {
        if (automatic) setMix(mix)
        else setMix(mix.stageAt(1000-drafts[profile].anchors[0]), cycle = true)
    }
    private val delayLabel = ui.text("", 14, bold = true)
    private val delay = slider(2000, 1000) { value ->
        if (pure) itIsPure() else setMix(mix.copy(delay = value - 1000), automatic)
    }
    private inner class ChannelLevel(private val left: Boolean) {
        private val name = if (left) "Левый канал · L" else "Правый канал · R"
        private val value get() = if (left) mix.leftLevel else mix.rightLevel
        private val label = ui.text("", 14, bold = true)
        private val bar = slider(-SQ_MIN_LEVEL, -SQ_MIN_LEVEL) { adjust(it + SQ_MIN_LEVEL) }.apply {
            keyProgressIncrement = 1
        }
        private val minus = button("−") { adjust(value - 1) }.apply {
            contentDescription = "$name · Тише на 0,1 дБ"
        }
        private val plus = button("+") { adjust(value + 1) }.apply {
            contentDescription = "$name · Громче на 0,1 дБ"
        }

        private fun adjust(next: Int) {
            if (pure) return
            val level = next.coerceIn(SQ_MIN_LEVEL, 0)
            setMix(if (left) mix.copy(leftLevel = level) else mix.copy(rightLevel = level), automatic)
        }

        fun attach() {
            content.addView(label, ui.full().apply { topMargin = ui.dp(10) })
            content.addView(ui.row().apply {
                addView(minus, LinearLayout.LayoutParams(ui.dp(48), ui.dp(50)))
                addView(bar, LinearLayout.LayoutParams(0, ui.dp(50), 1f))
                addView(plus, LinearLayout.LayoutParams(ui.dp(48), ui.dp(50)))
            }, ui.full(50))
        }

        fun refresh() {
            label.text = "$name · " + sqLevelText(value)
            bar.contentDescription = label.text
            bar.progress = value - SQ_MIN_LEVEL
            bar.isEnabled = !pure
            minus.isEnabled = !pure && value > SQ_MIN_LEVEL
            plus.isEnabled = !pure && value < 0
            minus.alpha = if (minus.isEnabled) 1f else .4f
            plus.alpha = if (plus.isEnabled) 1f else .4f
        }
    }

    private val leftControl = ChannelLevel(true)
    private val rightControl = ChannelLevel(false)
    private val resetLevels = button("Сбросить уровни L/R") {
        setMix(mix.copy(leftLevel = 0, rightLevel = 0), automatic)
    }
    private val pureButton = button("Pure Audio", ::togglePure)
    private fun togglePure() {
        if (!pure) {
            signal.stop()
            setMix(SqMix())
            clearLoop()
        }
        prefs.edit().putBoolean("pureAudio", !pure).apply()
        if (!pure) setMix(host.store.sqDevice()?.effective() ?: SqMix()) else refresh()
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
        button(drafts[index].name) {
            if (index == profile) rename()
            else if (persist(bank.copy(active = index))) applyDraft()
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
        if (event == Lifecycle.Event.ON_STOP) studio.dismiss()
    }

    private fun alert(message: String) = Toast.makeText(host, message, Toast.LENGTH_SHORT).show()
    private fun itIsPure() = alert("Для проверки сцены выключите Pure Audio")

    private fun setMix(value: SqMix, cycle: Boolean = false) {
        if (pure && value.active) {
            itIsPure()
            delay.progress = 1000
            return
        }
        automatic = cycle
        autoAt = SystemClock.elapsedRealtime() + 3000
        comparing = false
        drafts[profile] = drafts[profile].copy(mix = value, enabled = true)
        preview.apply(value)
        refresh()
    }

    private fun refresh() {
        car.visibility = if (pure) View.GONE else View.VISIBLE
        pureNotice.visibility = if (pure) View.VISIBLE else View.GONE
        val p = drafts[profile]
        car.anchors = p.anchors
        car.setPosition(mix.speaker, offsetText(mix.delay))
        stageLabel.text = when {
            pure -> "Pure Audio блокирует обработку"
            comparing -> "Сравнение · без коррекции"
            !p.enabled -> "SQ выключен"
            else -> p.name + (if (p != bank.slots[profile]) " *" else "") + " · " + if (mix.delay == 0) "Стерео" else offsetText(mix.delay)
        }
        compare.text = if (comparing) "Вернуть SQ" else "Сравнить со стерео"
        enabled.text = if (p.enabled) "SQ включён" else "SQ выключен"
        eqLabel.text = when {
            p.mix.eq == null -> "Работают общие настройки эквалайзера ASIS."
            !p.mix.eq.active -> "Эквалайзер ASIS в профиле выключен."
            else -> "Работают полосы профиля SQ вместо общего эквалайзера."
        }
        mark(auto, automatic)
        auto.text = if (automatic) "Стоп" else "Авто"
        mark(stereo, mix.delay == 0)
        mark(pureButton, pure)
        pureButton.text = if (pure) "Выключить Pure Audio" else "Включить Pure Audio"
        leftControl.refresh()
        rightControl.refresh()
        resetLevels.isEnabled = !pure && mix.hasLevels
        resetLevels.alpha = if (resetLevels.isEnabled) 1f else .4f
        delay.progress = mix.delay + 1000
        delay.isEnabled = !pure
        val side = if (mix.delay < 0) "L" else "R"
        delayLabel.text = if (mix.delay == 0) "Задержка · 0,00 мс" else
            String.format(Locale.getDefault(), "Задержка %s · %.2f мс", side, abs(mix.delay) / 100f)
        slots.forEachIndexed { index, v ->
            v.text = drafts[index].name + if (drafts[index] != bank.slots[index]) " *" else ""
            mark(v, index == profile)
        }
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
        val label = if (p?.currentMediaItem != null) {
            val artist = p.currentMediaItem?.mediaMetadata?.artist?.takeIf { it.isNotBlank() }
            time(p.currentPosition) + "  /  " + time(p.duration) + (artist?.let { "  ·  $it" } ?: "")
        } else "Выберите трек в плеере"
        if (caption.text != label) caption.text = label
    }

    private val ticker = object : Runnable {
        override fun run() {
            if (!studio.isShowing) return
            if (host.store.profile.value?.uid != owner || host.store.localRole() == null) {
                studio.dismiss()
                return
            }
            val now = SystemClock.elapsedRealtime()
            if (now - lastRouteCheck >= 1200L) {
                lastRouteCheck = now
                if (host.store.sqDevice()?.key != originalOutput) {
                    studio.dismiss()
                    alert("Аудиовыход изменился. Откройте студию заново.")
                    return
                }
            }
            if (automatic && now >= autoAt) {
                val next = (drafts[profile].anchors.indexOf(mix.delay) + 1) % SqPoint.entries.size
                setMix(mix.stageAt(1000 - drafts[profile].anchors[next]), cycle = true)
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
        maxLines = 1
        setAutoSizeTextTypeUniformWithConfiguration(11, 15, 1, TypedValue.COMPLEX_UNIT_DIP)
        setPadding(ui.dp(3),ui.dp(6),ui.dp(3),ui.dp(6))
        background = ui.touch(Palette.lifted, 14)
        minHeight = ui.dp(50)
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
        content.addView(ui.text(text, 18, bold = true), ui.full().apply { topMargin = ui.dp(16) })
    }
    private fun note(text: String) {
        content.addView(ui.text(text, 13, Palette.muted).apply { setLineSpacing(ui.dp(2).toFloat(),1f) },
            ui.full().apply { topMargin = ui.dp(6); bottomMargin = ui.dp(5) })
    }

    private fun header() = ui.row().apply {
        setPadding(ui.dp(4), ui.dp(6), 0, ui.dp(6))
        val wide = resources.configuration.screenWidthDp >= 480
        addView(ui.line(if (wide) "Сцена SQ" else "SQ", if (wide) 21 else 16, Palette.accent, true).apply {
            contentDescription = "Настройка сцены SQ"
            setPadding(0, 0, ui.dp(if (wide) 22 else 12), 0)
        })
        addView(ui.column().apply {
            addView(title, ui.full())
            addView(ui.space(2))
            addView(caption, ui.full())
        }, ui.weight().apply { marginEnd = ui.dp(6) })
        addView(play)
        addView(ui.glassCircleIcon(Symbol.CLOSE, "Закрыть студию", 52, 23) { studio.dismiss() },
            LinearLayout.LayoutParams(ui.dp(52), ui.dp(52)).apply { marginStart = ui.dp(10) })
    }

    private fun workspace(): View {
        val stage = ui.column().apply {
            addView(FrameLayout(host).apply {
                addView(car, FrameLayout.LayoutParams(-1, -1))
                addView(pureNotice, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
            }, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(stageLabel, ui.full(32))
            addView(ui.row().apply {
                addView(stereo, ui.weight())
                addView(auto, ui.weight().apply { marginStart = ui.dp(8) })
            }, ui.full())
        }
        val tools = ScrollView(host).apply {
            background = ui.shape(0xff18191f.toInt(), 18)
            clipToOutline = true
            addView(content)
        }
        return object : FrameLayout(host) {
            init {
                addView(stage)
                addView(tools)
            }

            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val w = MeasureSpec.getSize(widthMeasureSpec)
                val h = MeasureSpec.getSize(heightMeasureSpec)
                with(SqLayout(w, h, resources.displayMetrics.density, quick = false)) {
                    stage.sqBounds(0, 0, stageWidth, stageHeight)
                    tools.sqBounds(w - controlsWidth, h - controlsHeight, controlsWidth, controlsHeight)
                }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }
    }

    fun show(startAt: SqMix?) {
        ViewCompat.setOnApplyWindowInsetsListener(panel) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val pad = ui.dp(10)
            view.setPadding(bars.left + pad, bars.top, bars.right + pad, bars.bottom + pad)
            insets
        }
        panel.addView(header(), ui.full())
        if (device != null) panel.addView(ui.row().apply {
            slots.forEachIndexed { index, v -> addView(v,ui.weight().apply { if (index>0) marginStart = ui.dp(5) }) }
        },ui.full(46).apply { bottomMargin = ui.dp(6) })
        panel.addView(workspace(), LinearLayout.LayoutParams(-1, 0, 1f))
        heading("Настройка сцены")
        note("Сдвиг меняет задержку без смешивания каналов. Перетащите динамик или выберите точку. Повторное нажатие на профиль меняет название. Звёздочка означает несохранённые изменения.")
        if (device?.legacyTest == true) {
            note("Задержка и уровни перенесены. Калибровочное моно и инверсия отключены.")
            prefs.edit().remove("$originalOutput.notice").apply()
        }
        content.addView(delayLabel, ui.full().apply { topMargin = ui.dp(14) })
        delay.contentDescription = "Задержка левого или правого канала"
        content.addView(delay, ui.full(50))
        group(button("L +0,01") { setMix(mix.copy(delay = (mix.delay-1).coerceAtLeast(-1000))) },
            button("Сброс") { setMix(mix.copy(delay = 0)) },
            button("R +0,01") { setMix(mix.copy(delay = (mix.delay+1).coerceAtMost(1000))) })
        heading("Уровни каналов")
        note("От −12 до 0 дБ, шаг кнопок 0,1 дБ. В режиме «Стерео» можно приглушить одну сторону, сохранив разделение каналов.")
        leftControl.attach()
        rightControl.attach()
        group(resetLevels)
        if (device != null) {
            note(device?.name.orEmpty())
            group(enabled,compare)
            group(button("Сохранить") {
                if (persist(bank.save(drafts[profile]))) {
                    applyDraft()
                    alert("Профиль сохранён · " + device?.name)
                }
            },button("Отменить изменения") {
                drafts[profile] = bank.selected
                applyDraft()
            })
            heading("Калибровка точек")
            note("Подберите задержку и назначьте точку между соседними позициями. Центр всегда равен нулю.")
            group(*listOf(0,1,3,4).map { i ->
                button(SqPoint.entries[i].name) {
                    val updated = drafts[profile].calibrate(i)
                    if (updated == null) alert("Точка должна оставаться между соседними позициями")
                    else { drafts[profile] = updated; refresh() }
                }
            }.toTypedArray())
            heading("Эквалайзер SQ")
            content.addView(eqLabel,ui.full())
            group(button("Скопировать текущий EQ") {
                val eq = SoundSettings.tuning(prefs)
                setMix(mix.copy(eq = SqEqualizer(eq.gains, eq.preamp)))
            }, button("Вернуть общий EQ") { setMix(mix.copy(eq = null)) })
            group(button("Сбросить профиль") { resetProfiles(false) },button("Сбросить всё SQ") { resetProfiles(true) })
        } else note("Сохранение доступно, когда Android сообщает постоянный идентификатор одного аудиовыхода.")
        heading("Повтор отрезка")
        group(start, finish, button("Сброс A-B") { clearLoop() })
        if (!references) {
            group(button("Эталонные записи SQ") {
                signal.stop()
                studio.dismiss()
                host.showSqReferences()
            })
            heading("Чистое воспроизведение")
            note("Только FLAC в основном плеере. Без эффектов, нормализации и переходов. Скорость 1×. Обработка в плеере идёт в PCM 16 бит. Формат выхода зависит от Android и подключения.")
            group(pureButton)
            val levels = SettingsGroup(ui, "", "").apply { normalization(prefs) }.view
            levels.setPadding(0,ui.dp(10),0,0)
            content.addView(levels,ui.full())
        }
        heading("Тестовые сигналы")
        note("Перед запуском уменьшите громкость. Тест поставит трек на паузу. Уровень сигнала ограничен до −26 дБ относительно цифрового максимума.")
        group(signals[0],signals[1])
        group(signals[2],signals[3])
        content.addView(frequency,ui.full().apply { topMargin = ui.dp(12) })
        frequencyBar.contentDescription = "Частота тона"
        content.addView(frequencyBar,ui.full(50))
        group(generate)
        note("Сигнал остановится сам или при закрытии студии.")
        host.lifecycle.addObserver(life)
        studio.setOnDismissListener {
            panel.removeCallbacks(ticker)
            host.lifecycle.removeObserver(life)
            signal.stop()
            preview.clear()
        }
        studio.setContentView(panel)
        studio.window?.setLayout(-1, -1)
        studio.show()
        if (!pure && startAt != null) setMix(startAt) else applyDraft()
        updatePlayer()
        panel.post(ticker)
    }
}
