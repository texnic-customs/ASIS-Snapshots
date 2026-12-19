package music.tune.android

import android.app.Dialog
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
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
    private val originalRoute = host.store.sqRoute()
    private val localOutput = originalRoute == SqRoute.local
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
    private val originalOutput = device?.key
    private var bank = device?.bank ?: SqBank()
    private var profile = bank.active
    private var drafts = bank.slots.toMutableList()
    private var comparing = false
    private var editing: SqPoint? = null
    private val anchorInfo = ui.text("", 14)
    private val stageHint = ui.text("Здесь сдвигается вся сцена. Выберите точку на схеме и подстройте задержку стрелками. Кнопка C убирает общую задержку.", 13, Palette.muted)
    private val saveAnchor = button("") { editing?.let { saveProfile(it) } }
    private val tools = ScrollView(host)
    private val columns = ui.column()
    private val images = ui.column().apply { setPadding(ui.dp(10),0,ui.dp(10),0) }
    private val delayControls = ui.column()
    private val advanced = ui.column().apply { visibility = View.GONE }
    private lateinit var stage: LinearLayout
    private var imageMode = true
    private val imageTab = button("Образы LC и RC") { switchMode(true) }
    private val delayTab = button("Задержка всей сцены") { switchMode(false) }
    private val imageState = ui.text("",13,Palette.muted)
    private val delayWarning = ui.text("",14,Palette.accent)
    private val clearDelay = button("Убрать только общую задержку") {
        setMix(drafts[profile].mix.copy(delay = 0))
    }
    private val imagePure = button("Выключить Pure Audio",::togglePure)
    private val saveImages = button(if (localOutput) "Сохранить на устройстве" else "Сохранить профиль") { saveProfile() }
    private val leftImage = ImageControl(true)
    private val rightImage = ImageControl(false)

    private fun switchMode(imagesFirst: Boolean) {
        if (imageMode == imagesFirst) return
        automatic = false
        editing = null
        imageMode = imagesFirst
        refresh()
        tools.scrollTo(0,0)
    }

    private inner class ImageControl(private val left: Boolean) {
        private val name = if (left) "LC · Лево-центр" else "RC · Право-центр"
        private val value get() = if (left) drafts[profile].mix.lcShift else drafts[profile].mix.rcShift
        private val label = ui.text("",15,bold=true).apply {
            maxLines = 1
            setAutoSizeTextTypeUniformWithConfiguration(10,15,1,TypedValue.COMPLEX_UNIT_DIP)
        }
        private val bar = object : SeekBar(host) {
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
            init {
                layoutDirection = View.LAYOUT_DIRECTION_LTR
                progressDrawable = null
                thumbTintList = android.content.res.ColorStateList.valueOf(Palette.accent)
                setPadding(ui.dp(12), 0, ui.dp(12), 0)
                max = 2 * SqImageScale.CENTER
                progress = SqImageScale.CENTER
                keyProgressIncrement = 1
                onUserChange { adjust(SqImageScale.shift(it)) }
            }

            override fun onDraw(canvas: Canvas) {
                val start = paddingLeft.toFloat()
                val end = (width - paddingRight).toFloat()
                val mid = (start + end) / 2f
                val y = height / 2f
                val x = start + (end - start) * progress / max
                paint.strokeWidth = ui.dp(3).toFloat()
                paint.color = Palette.muted
                paint.alpha = 100
                canvas.drawLine(start, y, end, y, paint)
                paint.color = Palette.accent
                canvas.drawLine(mid, y, x, y, paint)
                paint.strokeWidth = ui.dp(2).toFloat()
                paint.color = Palette.text
                canvas.drawLine(mid, y - ui.dp(7), mid, y + ui.dp(7), paint)
                super.onDraw(canvas)
            }
        }
        private val minus = button("← Левее") { adjust(value-1) }.apply {
            maxLines = 1
            contentDescription = "$name. Левее на 1%"
        }
        private val plus = button("Правее →") { adjust(value+1) }.apply {
            maxLines = 1
            contentDescription = "$name. Правее на 1%"
        }
        private val zero = button("Сброс") { adjust(0) }.apply { contentDescription = "$name. Убрать сдвиг" }

        private fun adjust(next: Int) {
            if (pure) return
            setMix(SqImageScale.adjust(drafts[profile].mix, left, next))
        }

        fun attach() {
            images.addView(ui.row().apply {
                addView(label,ui.weight().apply { marginEnd = ui.dp(4) })
                addView(zero,LinearLayout.LayoutParams(ui.dp(72),ui.dp(46)))
            },ui.full().apply { topMargin = ui.dp(8) })
            images.addView(ui.row().apply {
                layoutDirection = View.LAYOUT_DIRECTION_LTR
                addView(minus,LinearLayout.LayoutParams(ui.dp(72),ui.dp(48)))
                addView(bar,LinearLayout.LayoutParams(0,ui.dp(48),1f))
                addView(plus,LinearLayout.LayoutParams(ui.dp(72),ui.dp(48)))
            },ui.full(48).apply { topMargin = ui.dp(6) })
        }

        fun refresh() {
            val shift = value
            val direction = if (shift == 0) "0% · Без сдвига" else SqImageScale.label(shift)
            label.text = "$name   $direction"
            label.setTextColor(if (shift == 0) Palette.text else Palette.accent)
            bar.contentDescription = name
            ViewCompat.setStateDescription(bar, direction)
            bar.progress = SqImageScale.progress(shift)
            bar.isEnabled = !pure
            bar.alpha = if (pure) .45f else 1f
            minus.isEnabled = !pure && shift > -100
            plus.isEnabled = !pure && shift < 100
            zero.isEnabled = !pure && shift != 0
            minus.alpha = if (minus.isEnabled) 1f else .4f
            plus.alpha = if (plus.isEnabled) 1f else .4f
            zero.alpha = if (zero.isEnabled) 1f else .4f
        }
    }

    private fun refreshMode(p: SqProfile) {
        mark(imageTab,imageMode)
        mark(delayTab,!imageMode)
        stage.visibility = if (imageMode) View.GONE else View.VISIBLE
        delayControls.visibility = stage.visibility
        images.visibility = if (imageMode) View.VISIBLE else View.GONE
        imagePure.visibility = if (pure) View.VISIBLE else View.GONE
        leftImage.refresh()
        rightImage.refresh()
        imageState.text = when {
            pure -> "Pure Audio отключает коррекцию SQ."
            comparing -> "Сейчас для сравнения играет исходное стерео."
            !p.enabled -> "SQ выключен. Перемещение любого образа включит обработку."
            device == null && originalRoute.manual -> "Привяжите выход ниже, чтобы сохранить профиль."
            device == null -> "Не удалось открыть профиль SQ."
            localOutput -> if (p != bank.selected) "Сохраните «${p.name}», чтобы слушать с этими настройками после перезапуска."
                else "Профиль «${p.name}» на этом устройстве"
            p != bank.selected -> "Изменения слышны сразу. Сохраните оба образа в профиле «" + p.name + "»."
            else -> "Профиль «" + p.name + "» · " + device?.name.orEmpty()
        }
        val hasDelay = p.mix.delay != 0
        delayWarning.visibility = if (hasDelay) View.VISIBLE else View.GONE
        clearDelay.visibility = delayWarning.visibility
        if (hasDelay) delayWarning.text = "Общая задержка " + offsetText(p.mix.delay) +
            " сдвигает и L, C, R. Можно убрать её, сохранив подстройку LC и RC."
        clearDelay.isEnabled = !pure
        saveImages.isEnabled = !pure
        mark(saveImages,!pure)
        saveImages.alpha = if (pure) .45f else 1f
    }

    private val compare = button("Сравнить со стерео") {
        if (pure) itIsPure() else {
            if (comparing) applyDraft() else {
                editing = null
                automatic = false
                comparing = true
                preview.apply(SqMix(eq = SqEqualizer()))
                refresh()
            }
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
        editing = null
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
    private fun saveProfile(point: SqPoint? = null) {
        val p = drafts[profile]
        val next = if (point == null) p else {
            if (editing != point) return
            p.calibrate(point.ordinal) ?: return
        }
        if (persist(bank.save(next))) {
            drafts[profile] = next
            applyDraft()
            val message = if (point == null) (if (imageMode) "LC и RC сохранены" else "Профиль сохранён") else
                "Сохранено " + point.name + " · " + offsetText(next.mix.delay)
            alert(message + " · " + next.name + " · " + device?.name)
        }
    }

    private fun showAnchor(p: SqProfile) {
        val point = editing
        val range = point?.let { p.anchorRange(it.ordinal) }
        val visible = if (range == null) View.GONE else View.VISIBLE
        stageHint.visibility = if (range == null) View.VISIBLE else View.GONE
        stereo.visibility = stageHint.visibility
        anchorInfo.visibility = visible
        saveAnchor.visibility = visible
        if (point == null || range == null) return
        val valid = p.mix.delay in range
        val min = minOf(abs(range.first), abs(range.last))
        val max = maxOf(abs(range.first), abs(range.last))
        val side = if (range.first > 0) "справа" else "слева"
        val limits = String.format(Locale.forLanguageTag("ru"), "от %.2f до %.2f мс %s", min / 100f, max / 100f, side)
        anchorInfo.text = point.name + " · " + p.name +
            "\nБыло " + offsetText(p.anchors[point.ordinal]) + " · Сейчас " + offsetText(p.mix.delay) +
            "\n" + (if (valid) "Допустимо " else "Верните задержку в диапазон ") + limits + "."
        anchorInfo.setTextColor(if (valid) Palette.text else Palette.accent)
        saveAnchor.text = "Запомнить задержку " + point.name
        saveAnchor.isEnabled = valid
        mark(saveAnchor, valid)
        saveAnchor.alpha = if (valid) 1f else .45f
    }

    private fun toggleRouteLink(route: SqRoute) {
        val uid = owner ?: return
        val link = device == null
        android.app.AlertDialog.Builder(host)
            .setTitle(if (link) "Привязать SQ к «${route.name}»?" else "Отвязать SQ от «${route.name}»?")
            .setMessage(if (link) "Android не даёт постоянный ID. ASIS узнает выход по названию и типу. Одинаково названные устройства этого типа получат те же три профиля. После привязки сохраните изменения в профиле."
                else "Профили останутся на этом устройстве. Для повторного включения привяжите выход снова. Несохранённые правки будут отменены.")
            .setNegativeButton("Отмена",null)
            .setPositiveButton(if (link) "Привязать" else "Отвязать") { _,_ ->
                if (!studio.isShowing || !host.store.linkSqRoute(uid,route,link)) {
                    alert("Выход изменился. Откройте студию заново.")
                    return@setPositiveButton
                }
                val keep = drafts[profile].mix.takeIf { link && it != SqMix() }
                studio.dismiss()
                host.showHqAudio(references,keep)
            }.show()
    }

    private fun resetProfiles(all: Boolean) {
        val outputs = if (all) device?.let { host.store.sqResetNames(it) }.orEmpty() else emptyList()
        android.app.AlertDialog.Builder(host)
            .setMessage(if (all) "Сбросить профили SQ, ручные привязки и черновики этого аккаунта на устройстве?\n\n"+outputs.joinToString("\n") { "• $it" } else "Сбросить LC и RC, общую задержку, позиции, уровни, эквалайзер и название профиля «" + drafts[profile].name + "» на этом выходе?")
            .setNegativeButton("Отмена", null).setPositiveButton("Сбросить") { _, _ ->
                val data = if (all) SqBank() else bank.save(SqProfile.initial(profile))
                if (persist(data, all)) {
                    if (all && originalRoute.manual) {
                        studio.dismiss()
                        host.showHqAudio(references)
                        return@setPositiveButton
                    }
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
    private val car = SqCarView(ui, onPreset = { point ->
        editing = point.takeIf { device != null && !pure && it != SqPoint.C }
        tools.scrollTo(0, 0)
    }) { if (!pure) setMix(drafts[profile].mix.stageAt(it)) }
    private val stageLabel = ui.line("", 15, Palette.accent, true).apply { gravity = Gravity.CENTER }
    private val pureNotice = button("Выключить Pure Audio для настройки сцены", ::togglePure).apply {
        maxLines = 2
        background = ui.touch(AppAccents.tint(0x26), 16)
    }
    private val play = ui.glassCircleIcon(Symbol.PLAY, "Воспроизведение", 52, 23) {
        if (signal.playing == SqSignal.IMAGES) {
            signal.stop()
            updatePlayer()
            return@glassCircleIcon
        }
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
    private fun centre() {
        editing = null
        setMix(drafts[profile].mix.stageAt(1000))
    }
    private val stereo = button("Без задержки") { centre() }
    private val auto = button("Авто") {
        editing = null
        if (signal.playing == SqSignal.IMAGES) signal.stop()
        if (automatic) setMix(mix)
        else setMix(drafts[profile].mix.stageAt(1000 - drafts[profile].anchors[0]), cycle = true)
    }
    private val delayLabel = ui.text("", 14, bold = true)
    private val delay = slider(2000, 1000) { value ->
        setMix(drafts[profile].mix.stageAt(value))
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
            setMix(if (left) drafts[profile].mix.copy(leftLevel = level) else drafts[profile].mix.copy(rightLevel = level), automatic)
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
            clearLoop()
        }
        prefs.edit().putBoolean("pureAudio", !pure).apply()
        applyDraft()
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
    private val imageTest = button(SqSignal.IMAGES.label) {
        if (signal.active && signal.playing != SqSignal.IMAGES) signal.stop()
        toggleSignal(SqSignal.IMAGES)
    }
    private val signals = SqSignal.entries.filterNot { it == SqSignal.IMAGES }.map { signalType ->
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
        if (pure) {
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
        refreshMode(p)
        car.anchors = p.anchors
        car.setPosition(mix.speaker, offsetText(mix.delay), editing)
        showAnchor(p)
        stageLabel.text = when {
            pure -> "Pure Audio блокирует обработку"
            comparing -> "Сравнение · без коррекции"
            !p.enabled -> "SQ выключен"
            else -> p.name + (if (p != bank.slots[profile]) " *" else "") + " · " + if (mix.delay == 0) "Без задержки" else offsetText(mix.delay)
        }
        compare.text = if (comparing) "Вернуть SQ" else "Послушать без SQ"
        enabled.text = if (p.enabled) "SQ включён" else "SQ выключен"
        eqLabel.text = when {
            p.mix.eq == null -> "Профиль следует общим настройкам ASIS."
            p.mix.eq.gains.isEmpty() -> "В профиле сохранена копия выключенного эквалайзера."
            else -> "В профиле своя копия настроек эквалайзера."
        }
        mark(auto, automatic)
        auto.text = if (automatic) "Стоп" else "Авто · по кругу"
        mark(stereo, mix.delay == 0)
        mark(pureButton, pure)
        pureButton.text = if (pure) "Выключить Pure Audio" else "Включить Pure Audio"
        leftControl.refresh()
        rightControl.refresh()
        resetLevels.isEnabled = !pure && mix.hasLevels
        resetLevels.alpha = if (resetLevels.isEnabled) 1f else .4f
        delay.progress = mix.speaker
        delay.isEnabled = !pure
        delayLabel.text = if (mix.delay == 0) "Центр · без задержки" else
            "Задержка " + (if (mix.delay < 0) "слева · " else "справа · ") + offsetText(mix.delay)
        slots.forEachIndexed { index, v ->
            v.text = drafts[index].name + if (drafts[index] != bank.slots[index]) " *" else ""
            mark(v, index == profile)
        }
        updateSignal()
    }

    private fun toggleSignal(test: SqSignal = source) {
        if (pure) { itIsPure(); return }
        if (signal.active) {
            signal.stop()
            return
        }
        if (test == SqSignal.IMAGES && automatic) setMix(mix)
        player?.pause()
        endAt = SystemClock.elapsedRealtime() + test.seconds * 1000L
        signal.play(test, hz)
        updateSignal()
    }

    private fun updateSignal() {
        val active = signal.active
        val checking = signal.playing == SqSignal.IMAGES
        mark(imageTest,checking)
        imageTest.text = if (checking) "Остановить проверку" else SqSignal.IMAGES.label
        imageTest.isEnabled = !pure
        imageTest.alpha = if (pure) .45f else 1f
        signals.forEachIndexed { index, v -> mark(v, !checking && index == source.ordinal) }
        val tone = source == SqSignal.TONE
        frequency.visibility = if (tone) View.VISIBLE else View.GONE
        frequencyBar.visibility = frequency.visibility
        frequencyBar.isEnabled = !active
        mark(generate, active)
        generate.text = if (active) "Остановить сигнал" else
            "Включить на " + source.seconds + " с"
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
        val checking = signal.playing == SqSignal.IMAGES
        val icon = if (isPlaying || checking) Symbol.PAUSE else Symbol.PLAY
        val playLabel = when {
            checking -> "Остановить проверку"
            isPlaying -> "Пауза"
            else -> "Воспроизвести"
        }
        if (play.symbol != icon || play.contentDescription != playLabel) {
            play.symbol = icon
            play.contentDescription = playLabel
            play.invalidate()
        }
        if (signal.playing == SqSignal.IMAGES) {
            val position = SqGenerator.imagePoint(signal.playedFrames)
            val heading = position?.let { it.name + " · " + it.title } ?: "Пауза"
            if (title.text != heading) title.text = heading
            if (caption.text != "L → LC → C → RC → R") caption.text = "L → LC → C → RC → R"
            return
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
                if (host.store.sqDevice()?.key != originalOutput || (originalOutput==null && host.store.sqRoute()!=originalRoute)) {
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
            panel.postDelayed(this, when {
                b > a -> 50L
                signal.playing == SqSignal.IMAGES -> 80L
                else -> 350L
            })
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
        maxLines = 2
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
        onUserChange(changed)
    }

    private fun SeekBar.onUserChange(changed: (Int) -> Unit) {
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) changed(progress)
            }
            override fun onStartTrackingTouch(bar: SeekBar?) = Unit
            override fun onStopTrackingTouch(bar: SeekBar?) = Unit
        })
    }
    private fun LinearLayout.group(vararg controls: View) {
        addView(ui.row().apply {
            controls.forEachIndexed { index, view ->
                addView(view,ui.weight().apply { if (index > 0) marginStart = ui.dp(6) })
            }
        },ui.full().apply { topMargin = ui.dp(7) })
    }
    private fun LinearLayout.heading(text: String) {
        addView(ui.text(text, 18, bold = true), ui.full().apply { topMargin = ui.dp(16) })
    }
    private fun LinearLayout.note(text: String) {
        addView(ui.text(text, 13, Palette.muted).apply { setLineSpacing(ui.dp(2).toFloat(),1f) },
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
        stage = ui.column().apply {
            addView(FrameLayout(host).apply {
                addView(car, FrameLayout.LayoutParams(-1, -1))
                addView(pureNotice, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
            }, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(stageLabel, ui.full(32))
            addView(ui.row().apply {
                addView(stereo, ui.weight())
                addView(saveAnchor, ui.weight())
                addView(auto, ui.weight().apply { marginStart = ui.dp(8) })
            }, ui.full())
        }
        tools.apply {
            background = ui.shape(0xff18191f.toInt(), 18)
            clipToOutline = true
            addView(ui.column().apply {
                if (device != null) addView(ui.row().apply {
                    slots.forEachIndexed { index, v -> addView(v,ui.weight().apply { if (index>0) marginStart = ui.dp(5) }) }
                },ui.full(48).apply {
                    topMargin = ui.dp(8)
                    marginStart = ui.dp(10)
                    marginEnd = ui.dp(10)
                })
                columns.addView(images,ui.full())
                columns.addView(content,ui.full())
                addView(columns,ui.full())
            },FrameLayout.LayoutParams(-1,-2))
        }
        return object : FrameLayout(host) {
            init {
                addView(stage)
                addView(tools)
            }

            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val w = MeasureSpec.getSize(widthMeasureSpec)
                val h = MeasureSpec.getSize(heightMeasureSpec)
                val split = imageMode && w >= ui.dp(640)
                val orientation = if (split) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
                if (columns.orientation != orientation) {
                    columns.orientation = orientation
                    images.layoutParams = if (split) ui.weight() else ui.full()
                    content.layoutParams = if (split) ui.weight() else ui.full()
                }
                if (imageMode) tools.sqBounds(0,0,w,h)
                else with(SqLayout(w, h, resources.displayMetrics.density, quick = false)) {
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
        panel.addView(ui.row().apply {
            addView(imageTab,ui.weight())
            addView(delayTab,ui.weight().apply { marginStart = ui.dp(6) })
        },ui.full().apply { bottomMargin = ui.dp(6) })
        panel.addView(workspace(), LinearLayout.LayoutParams(-1, 0, 1f))
        images.apply {
            note("В центре 0%. Кнопки сдвигают образ на 1%.")
            addView(imagePure,ui.full())
            leftImage.attach()
            rightImage.attach()
            addView(delayWarning,ui.full().apply { topMargin = ui.dp(12); bottomMargin = ui.dp(6) })
            addView(clearDelay,ui.full())
            addView(imageState,ui.full().apply { topMargin = ui.dp(10) })
            if (device != null) group(saveImages)
            note("В стереозаписи разделение образов приблизительное. Если LC сливается с левым краем, сдвиньте его вправо. Значение RC при этом не изменится.")
            note("Перед проверкой убавьте громкость. За 10 секунд сигнал пройдёт от L до R. Текущая позиция появится вверху. Музыка останется на паузе.")
            group(imageTest)
        }
        delayControls.apply {
            addView(stageHint, ui.full().apply { topMargin = ui.dp(10) })
            addView(anchorInfo, ui.full().apply { topMargin = ui.dp(10) })
            group(button("← 0,01 мс") { setMix(drafts[profile].mix.stageAt(mix.speaker - 1)) },
                button("Центр") { centre() },
                button("0,01 мс →") { setMix(drafts[profile].mix.stageAt(mix.speaker + 1)) })
            addView(delayLabel, ui.full().apply { topMargin = ui.dp(14) })
            delay.contentDescription = "Задержка левого или правого канала"
            addView(delay, ui.full(50))
            if (device != null) {
                group(button("Сохранить профиль") { saveProfile() })
                note("«Сохранить профиль» оставит текущую задержку и настройки обоих образов. Чтобы переназначить кнопку на схеме, нажмите «Запомнить задержку» под ней.")
            }
        }
        content.apply {
            addView(delayControls,ui.full())
            if (device?.legacyTest == true) {
                note("Задержка и уровни перенесены. Калибровочное моно и инверсия отключены.")
                prefs.edit().remove("$originalOutput.notice").apply()
            }
            if (device != null) {
                group(enabled,compare)
                group(button("Отменить правки профиля") {
                    drafts[profile] = bank.selected
                    applyDraft()
                })
                if (localOutput) note("Android не сообщил выход. Три профиля хранятся на устройстве. Для распознанных выходов действуют свои настройки.")
                else note("Выход · " + device?.name.orEmpty() + ". Звёздочка означает несохранённые изменения. Нажмите активный профиль для переименования.")
            }
            originalRoute.takeIf { it.manual }?.let { route ->
                group(button(if (device == null) "Привязать выход · " + route.name else "Отвязать выход SQ") {
                    toggleRouteLink(route)
                })
            }
            heading("Повтор отрезка")
            group(start, finish, button("Сброс A-B") { clearLoop() })
            if (!references) group(button("Эталонные записи SQ") {
                signal.stop()
                studio.dismiss()
                host.showSqReferences()
            })
            heading("Тестовые сигналы")
            note("Перед запуском уменьшите громкость. Тест поставит трек на паузу. Уровень сигнала ограничен до −26 дБ относительно цифрового максимума.")
            group(signals[0],signals[1])
            group(signals[2],signals[3])
            addView(frequency,ui.full().apply { topMargin = ui.dp(12) })
            frequencyBar.contentDescription = "Частота тона"
            addView(frequencyBar,ui.full(50))
            group(generate)
            note("У тона и шумов оба канала одинаковы. Для проверки пяти позиций откройте «Образы LC и RC» и нажмите «Проверка LC и RC».")
            heading("Уровни каналов")
            note("От −12 до 0 дБ, шаг кнопок 0,1 дБ. Каналы остаются раздельными.")
            leftControl.attach()
            rightControl.attach()
            group(resetLevels)
            if (device != null || !references) {
                val more = button("Дополнительно  ▾") {}
                more.setOnClickListener {
                    val expand = advanced.visibility == View.GONE
                    advanced.visibility = if (expand) View.VISIBLE else View.GONE
                    more.text = if (expand) "Свернуть  ▴" else "Дополнительно  ▾"
                    if (expand) tools.post {
                        val rect = android.graphics.Rect(0,0,more.width,more.height + ui.dp(110))
                        more.requestRectangleOnScreen(rect,false)
                    }
                }
                group(more)
                addView(advanced,ui.full())
            }
        }
        advanced.apply {
            if (device != null) {
                heading("Эквалайзер профиля")
                addView(eqLabel,ui.full())
                note("Копия сохранит текущие значения, даже если позже изменить общий эквалайзер. Сохраните изменения в выбранном профиле.")
                group(button("Скопировать эквалайзер ASIS в профиль") {
                    val eq = SoundSettings.tuning(prefs)
                    setMix(drafts[profile].mix.copy(eq = SqEqualizer(eq.gains, eq.preamp)))
                })
                group(button("Использовать общий эквалайзер ASIS") { setMix(drafts[profile].mix.copy(eq = null)) })
                heading("Сброс настроек SQ")
                group(button("Сбросить этот профиль") { resetProfiles(false) })
                group(button("Сбросить SQ на всех выходах") { resetProfiles(true) })
            }
            if (!references) {
                heading("Чистое воспроизведение")
                note("Только FLAC в основном плеере. Без эффектов, нормализации и переходов. Скорость 1×. Обработка в плеере идёт в PCM 16 бит. Формат выхода зависит от Android и подключения.")
                group(pureButton)
                val levels = SettingsGroup(ui, "", "").apply { normalization(prefs) }.view
                levels.setPadding(0,ui.dp(10),0,0)
                addView(levels,ui.full())
            }
        }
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
