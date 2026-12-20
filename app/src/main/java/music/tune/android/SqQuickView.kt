package music.tune.android

import android.content.SharedPreferences
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import kotlin.math.roundToInt
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Size a child of a FrameLayout before its measure pass, without scheduling another pass. */
internal fun View.sqBounds(x: Int, y: Int, w: Int, h: Int) {
    (layoutParams as FrameLayout.LayoutParams).apply {
        gravity = Gravity.LEFT or Gravity.TOP
        leftMargin = x
        topMargin = y
        width = w.coerceAtLeast(0)
        height = h.coerceAtLeast(0)
    }
}

/** Occupies only the artwork/lyrics region. Transport, queue and seek remain owned by PlayerPanel. */
internal class SqQuickView(
    private val host: MainActivity,
    private val close: () -> Unit
) : FrameLayout(host) {
    private val ui = TuneUi(host)
    private val prefs = host.store.preferences
    private val owner = host.store.profile.value?.uid
    private val preview = SqPreview()
    private var device: SqDevice? = null
    private var dragging = false
    private var origin: SqDevice? = null
    private var draft: SqBank? = null
    private var delay = prefs.getBoolean("sq.quick.delay", false)
    private val step get() = if (delay) 1 else 10
    private val car = SqCarView(ui, embedded = true, beginDrag = {
        dragging = true
        origin = device
    }, endDrag = ::finishDrag, select = ::move)
    private val leftStep = action("‹  Левее") { move(position() - step) }
    private val rightStep = action("Правее  ›") { move(position() + step) }
    private val caption = ui.text("", 15, Palette.accent, bold = true).apply {
        gravity = Gravity.CENTER
        maxLines = 1
        setAutoSizeTextTypeUniformWithConfiguration(11, 16, 1, TypedValue.COMPLEX_UNIT_DIP)
    }
    private val warning = ui.text("", 15, bold = true).apply {
        background = ui.shape(0x88000000.toInt(), 16)
        gravity = Gravity.CENTER
        setPadding(ui.dp(8), 0, ui.dp(8), 0)
    }
    private val balanceTab = action("Баланс") { switch(false) }
    private val delayTab = action("Задержка") { switch(true) }
    private val tabs = ui.row().apply {
        background = ui.shape(0x55000000, 16)
        addView(balanceTab, ui.weight().apply { height = -1 })
        addView(delayTab, ui.weight().apply { height = -1 })
    }
    private val studio = action("SQ") {
        if (allowed()) host.showHqAudio()
    }.apply { contentDescription = "Студия SQ" }
    private val exit = ui.glassCircleIcon(Symbol.CLOSE, "Закрыть настройку сцены", 50, 23) { close() }
    private var profileJob: Job? = null
    private val settings = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key == "pureAudio" || key.startsWith("studio.grant.") || key.startsWith("sq3.")) refresh()
    }
    private val life = LifecycleEventObserver { _, event ->
        if (event == Lifecycle.Event.ON_STOP) cancelDrag()
    }
    private val poll = object : Runnable {
        override fun run() {
            if (isShown && host.store.sqDevice() != device) refresh()
            postDelayed(this, 1200L)
        }
    }

    init {
        addView(car)
        addView(leftStep)
        addView(rightStep)
        addView(caption)
        addView(warning)
        addView(tabs)
        addView(studio)
        addView(exit)
        switch(delay)
    }

    private fun action(text: String, onClick: () -> Unit) = ui.button(text, click = onClick).apply {
        setPadding(ui.dp(3), 0, ui.dp(3), 0)
        maxLines = 1
        setAutoSizeTextTypeUniformWithConfiguration(11, 16, 1, TypedValue.COMPLEX_UNIT_DIP)
        background = ui.glassTouch(16)
    }

    private fun allowed() = host.store.profile.value?.uid == owner && host.store.localRole() != null
    private fun switch(next: Boolean) {
        if (dragging) return
        if (delay != next) prefs.edit().putBoolean("sq.quick.delay", next).apply()
        delay = next
        car.setStep(step)
        for (tab in listOf(balanceTab, delayTab)) {
            tab.isSelected = (tab === delayTab) == delay
            tab.setTextColor(if (tab.isSelected) Palette.background else Palette.text)
            tab.background = if (tab.isSelected) ui.touch(Palette.accent, 16) else null
        }
        refresh()
    }

    private fun position(): Int {
        val mix = (draft ?: device?.bank)?.selected?.mix ?: return 1000
        return if (delay) mix.speaker else 1000 + mix.balance * 10
    }

    private fun move(pos: Int) {
        val d = device ?: return
        if (!d.enabled || d.pure || (dragging && d != origin)) return
        val bank = if (delay) d.bank.withSpeaker(pos)
            else d.bank.withBalance(((pos.coerceIn(0,2000) - 1000) / 10f).roundToInt())
        if (!dragging) return commit(d, bank)
        if (draft == bank) return
        if (SqScene.mix !== preview.mix && host.store.sqDevice() != d) {
            refresh()
            return
        }
        draft = bank
        preview.apply(bank.selected.mix)
        render(bank.selected)
    }

    // Do not write preferences on every MOVE or commit to a new route after a disconnect.
    private fun finishDrag(save: Boolean) {
        val before = origin
        val next = draft
        cancelDrag()
        if (save && before != null && next != null) commit(before, next) else refresh()
    }

    private fun cancelDrag() {
        dragging = false
        origin = null
        draft = null
        preview.clear()
    }

    private fun commit(before: SqDevice, bank: SqBank) {
        if (!allowed() || !host.store.saveSqBank(before, bank))
            host.toast("Сцена не сохранена. Проверьте выход и профиль SQ")
        refresh()
    }

    private fun refresh() {
        if (!allowed()) {
            cancelDrag()
            if (isAttachedToWindow) post { if (isAttachedToWindow && !allowed()) close() }
            return
        }
        val d = host.store.sqDevice()
        if (dragging && origin == d) return
        // Keep ignoring this pointer until ACTION_UP/CANCEL if the route changed.
        if (dragging) {
            origin = null
            draft = null
            preview.clear()
        }
        device = d
        val blocked = when {
            prefs.getBoolean("pureAudio", false) -> "Для настройки сцены выключите чистый звук в студии SQ"
            d == null -> "Привяжите аудиовыход в студии SQ"
            !d.enabled -> "Включите профиль в студии SQ"
            else -> null
        }
        warning.visibility = if (blocked == null) GONE else VISIBLE
        warning.text = blocked
        car.visibility = if (blocked == null) VISIBLE else GONE
        leftStep.visibility = car.visibility
        rightStep.visibility = car.visibility
        caption.visibility = car.visibility
        if (d != null && blocked == null) render(d.bank.selected)
    }

    private fun render(profile: SqProfile) {
        val mix = profile.mix
        val pos = position()
        car.anchors = if (delay) profile.anchors else balanceAnchors
        val label = when {
            delay -> offsetText(mix.delay)
            mix.balance == 0 -> "Центр · 0%"
            else -> SqImageScale.label(mix.balance)
        }
        caption.text = label
        car.setPosition(pos, label)
        leftStep.isEnabled = pos > 0
        rightStep.isEnabled = pos < 2000
        val amount = if (delay) "0,01 мс" else "1%"
        leftStep.contentDescription = "Левее на $amount"
        rightStep.contentDescription = "Правее на $amount"
        leftStep.alpha = if (leftStep.isEnabled) 1f else .4f
        rightStep.alpha = if (rightStep.isEnabled) 1f else .4f
        if (compact) leftStep.text = "‹  $label"
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        prefs.registerOnSharedPreferenceChangeListener(settings)
        host.lifecycle.addObserver(life)
        profileJob = host.lifecycleScope.launch { host.store.profile.collect { refresh() } }
        post(poll)
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (isVisible) refresh() else cancelDrag()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(poll)
        profileJob?.cancel()
        profileJob = null
        host.lifecycle.removeObserver(life)
        prefs.unregisterOnSharedPreferenceChangeListener(settings)
        cancelDrag()
        super.onDetachedFromWindow()
    }

    private var compact = false
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        val layout = SqQuickLayout(w, h, resources.displayMetrics.density)
        fun View.place(box: SqBox) = sqBounds(box.x, box.y, box.width, box.height)
        compact = layout.caption.height == 0
        val leftLabel = if (compact) "‹  " + caption.text else "‹  Левее"
        if (leftStep.text != leftLabel) leftStep.text = leftLabel
        val studioLabel = if (layout.studio.width >= ui.dp(110)) "Студия SQ" else "SQ"
        if (studio.text != studioLabel) studio.text = studioLabel
        car.place(layout.car)
        leftStep.place(layout.leftStep)
        rightStep.place(layout.rightStep)
        caption.place(layout.caption)
        warning.place(layout.car)
        tabs.place(layout.stereo)
        studio.place(layout.studio)
        exit.place(layout.close)
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    private companion object {
        val balanceAnchors = listOf(1000, 500, 0, -500, -1000)
    }
}
