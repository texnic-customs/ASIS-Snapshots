package music.tune.android

import android.content.res.ColorStateList
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.SeekBar

/** The player and Studio edit the same saved slot. Other Studio edits stay in its draft. */
internal class SqBalanceView(
    private val host: MainActivity,
    private val studioDraft: (() -> SqProfile)? = null,
    private val onSaved: ((SqDevice) -> Unit)? = null
) : LinearLayout(host) {
    private val ui = TuneUi(host)
    private val preview = SqPreview()
    private var route: SqDevice? = null
    private var tracking = false
    private var failed: Pair<SqDevice, Int>? = null
    private val heading = ui.text("Сцена", 17, bold = true)
    private val status = ui.text("", 13, Palette.muted)
    private val value = ui.line("", 14, Palette.accent, true).apply { gravity = Gravity.CENTER }
    private val center = ui.button("В центр") { save(0) }
    private val retry = ui.button("Повторить") { failed?.let { save(it.second) } }
    private val labels = listOf("Слева", "Лево-центр", "Центр", "Право-центр", "Справа")
    private val points = SqPoint.entries.mapIndexed { i, point ->
        ui.button(point.name) { save(i * 50 - 100) }.apply {
            setPadding(0, 0, 0, 0)
            contentDescription = labels[i]
        }
    }
    private val slider = SeekBar(host).apply {
        layoutDirection = View.LAYOUT_DIRECTION_LTR
        max = 200
        progressTintList = ColorStateList.valueOf(Palette.accent)
        thumbTintList = progressTintList
        contentDescription = "Баланс сцены"
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(bar: SeekBar) { tracking = true }
            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser || !bar.isEnabled) return
                val percent = progress - 100
                if (!tracking) return save(percent) // Keyboard or accessibility.
                val d = route ?: return
                if (SqScene.mix !== preview.mix && host.store.sqDevice() != d) {
                    tracking = false
                    refresh()
                    return
                }
                preview.apply((studioDraft?.invoke() ?: d.bank.selected).mix.copy(balance = percent))
                display(percent, true)
            }
            override fun onStopTrackingTouch(bar: SeekBar) {
                if (tracking) {
                    tracking = false
                    save(bar.progress - 100)
                }
            }
        })
    }

    init {
        orientation = VERTICAL
        val pad = ui.dp(12)
        setPadding(pad, pad, pad, pad)
        background = ui.shape(0xff19191f.toInt(), 18)
        addView(ui.row().apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(heading, ui.weight())
            addView(center)
        })
        addView(status, ui.full())
        addView(retry, ui.full())
        addView(ui.row().apply {
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            points.forEachIndexed { index, button ->
                addView(button, ui.weight().apply { if (index != 0) marginStart = ui.dp(4) })
            }
        }, ui.full().apply { topMargin = ui.dp(8) })
        addView(slider, ui.full(44))
        addView(ui.row().apply {
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            addView(ui.text("Левее", 12, Palette.muted))
            addView(value, ui.weight())
            addView(ui.text("Правее", 12, Palette.muted))
        }, ui.full())
        if (studioDraft == null) addView(ui.button("Студия SQ") {
            if (host.store.localRole() != null) host.showHqAudio()
        }, ui.full().apply { topMargin = ui.dp(10) })
        refresh()
    }

    private fun display(percent: Int, enabled: Boolean) {
        val index = if (percent % 50 == 0) (percent + 100) / 50 else -1
        value.text = when {
            !enabled -> ""
            index < 0 -> SqImageScale.label(percent)
            else -> labels[index] + " · " + kotlin.math.abs(percent) + "%"
        }
        points.forEachIndexed { i, button ->
            val selected = enabled && i == index
            if (button.tag != selected) {
                button.tag = selected
                button.isSelected = selected
                button.setTextColor(if (selected) Palette.accent else Palette.text)
                button.background = if (selected) ui.touch(AppAccents.tint(0x33), 14) else ui.glassTouch(14)
            }
        }
    }

    private fun save(percent: Int) {
        val d = route ?: return
        val bank = d.bank.withBalance(percent)
        val ok = d.enabled && !d.pure && runCatching { host.store.saveSqBank(d, bank) }.getOrDefault(false)
        preview.clear()
        failed = if (ok) null else d to percent
        if (ok) onSaved?.invoke(d.copy(bank = bank, scene = bank.selected.mix))
        refresh()
    }

    fun refresh() {
        val d = host.store.sqDevice()
        if (tracking && route == d) return
        if (tracking) {
            tracking = false
            preview.clear()
        }
        route = d
        val blocked = when {
            host.store.preferences.getBoolean("pureAudio", false) -> "Чистый звук · обработка отключена"
            d == null -> "Проверьте доступ и привязку выхода в студии SQ"
            !d.enabled || studioDraft?.invoke()?.enabled == false -> "Профиль SQ отключён"
            else -> null
        }
        val enabled = blocked == null
        val label = d?.let { it.name + " · " + it.bank.selected.name }
        if (failed?.first != d) failed = null
        retry.visibility = if (failed != null && enabled) VISIBLE else GONE
        status.text = when {
            blocked != null -> blocked
            failed != null -> "Не удалось сохранить · $label"
            else -> label
        }
        points.forEach { it.isEnabled = enabled }
        center.isEnabled = enabled
        slider.isEnabled = enabled
        val percent = if (enabled) d?.bank?.selected?.mix?.balance ?: 0 else 0
        slider.progress = percent + 100
        display(percent, enabled)
    }

    private val checkRoute = object : Runnable {
        override fun run() {
            if (isShown && host.store.sqDevice() != route) refresh()
            postDelayed(this, 1200L)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        post(checkRoute)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(checkRoute)
        tracking = false
        preview.clear()
        super.onDetachedFromWindow()
    }
}
