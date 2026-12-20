package music.tune.android

import android.content.SharedPreferences
import android.graphics.Color
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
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
    host: MainActivity,
    close: () -> Unit
) : FrameLayout(host) {
    init {
        val ui = TuneUi(host)
        val main = android.widget.ScrollView(host)
        val balance = SqBalanceView(host)
        main.addView(ui.column().apply {
            addView(ui.row().apply {
                addView(ui.button("Подстроить задержку") {
                    main.visibility = GONE
                    this@SqQuickView.addView(SqDelayQuickView(host) {
                        this@SqQuickView.removeViewAt(1)
                        balance.refresh()
                        main.visibility = VISIBLE
                    })
                }, ui.weight())
                addView(ui.glassCircleIcon(Symbol.CLOSE, "Закрыть настройку сцены", 48, 23) { close() })
            })
            addView(balance, ui.full())
        })
        addView(main)
    }

}

private class SqDelayQuickView(
    private val host: MainActivity,
    private val close: () -> Unit
) : FrameLayout(host) {
    private val ui = TuneUi(host)
    private val prefs = host.store.preferences
    private val owner = host.store.profile.value?.uid
    private val pure get() = prefs.getBoolean("pureAudio", false)
    private val preview = SqPreview()
    private val current get() = if (SqScene.mix === preview.mix) preview.mix else SqScene.saved
    private fun move(position: Int) {
        if (allowed() && !pure) {
            preview.apply(current.stageAt(position))
            refresh()
        } else checkAccess()
    }
    private val car = SqCarView(ui, embedded = true, select = ::move).apply {
        host.store.sqDevice()?.bank?.selected?.let { anchors = it.anchors }
    }
    private val leftStep = action("‹  Левее") { move(current.speaker - 1) }.apply {
        contentDescription = "Левее на 0,01 мс"
    }
    private val rightStep = action("Правее  ›") { move(current.speaker + 1) }.apply {
        contentDescription = "Правее на 0,01 мс"
    }
    private val caption = ui.text("", 15, Palette.accent, bold = true).apply {
        gravity = Gravity.CENTER
        maxLines = 2
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        setAutoSizeTextTypeUniformWithConfiguration(11, 16, 1, TypedValue.COMPLEX_UNIT_DIP)
    }
    private val warning = ui.text("Для настройки сцены выключите Pure Audio в студии SQ", 15, bold = true).apply {
        background = ui.shape(0x88000000.toInt(), 16)
        gravity = Gravity.CENTER
        setPadding(ui.dp(8), 0, ui.dp(8), 0)
        setAutoSizeTextTypeUniformWithConfiguration(11, 16, 1, TypedValue.COMPLEX_UNIT_DIP)
    }
    private val stereo = action("Стерео") { if (allowed() && !pure) preview.apply(current.stageAt(1000)); refresh() }
    private val studio = action("Студия SQ") {
        val point = current
        dismiss()
        if (allowed()) host.showHqAudio(startAt = point)
    }.apply {
        contentDescription = "Полная настройка сцены"
    }
    private val exit = ui.glassCircleIcon(Symbol.CLOSE, "Закрыть настройку сцены", 50, 23) { dismiss() }
    private var profileJob: Job? = null
    private val settings = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key == "pureAudio" || key.startsWith("studio.grant.")) checkAccess()
    }
    private val life = LifecycleEventObserver { _, event ->
        if (event == Lifecycle.Event.ON_STOP) reset()
    }

    init {
        addView(car)
        addView(leftStep)
        addView(rightStep)
        addView(caption)
        addView(warning)
        addView(stereo)
        addView(studio)
        addView(exit)
        refresh()
    }

    private fun action(text: String, onClick: () -> Unit) = ui.button(text, click = onClick).apply {
        setPadding(ui.dp(3), 0, ui.dp(3), 0)
        maxLines = 1
        setAutoSizeTextTypeUniformWithConfiguration(11, 16, 1, TypedValue.COMPLEX_UNIT_DIP)
        background = ui.glassTouch(16)
    }

    private fun allowed() = host.store.profile.value?.uid == owner && host.store.localRole() != null
    private fun checkAccess() {
        if (!allowed()) dismiss()
        else if (pure) reset()
        else refresh()
    }

    private fun refresh() {
        val bypass = pure
        warning.visibility = if (bypass) VISIBLE else GONE
        car.visibility = if (bypass) GONE else VISIBLE
        leftStep.visibility = car.visibility
        rightStep.visibility = car.visibility
        leftStep.isEnabled = current.speaker != 0
        rightStep.isEnabled = current.speaker != 2000
        leftStep.alpha = if (leftStep.isEnabled) 1f else .4f
        rightStep.alpha = if (rightStep.isEnabled) 1f else .4f
        caption.text = when {
            bypass -> "Pure Audio"
            current.delay == 0 -> "Стерео"
            else -> offsetText(current.delay)
        }
        car.setPosition(current.speaker, caption.text.toString())
        stereo.isSelected = current.delay == 0
        stereo.setTextColor(if (stereo.isSelected) Color.BLACK else Color.WHITE)
        stereo.background = ui.glassTouch(16, stereo.isSelected)
    }

    private fun reset() {
        preview.clear()
        refresh()
    }

    private fun dismiss() {
        reset()
        close()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        prefs.registerOnSharedPreferenceChangeListener(settings)
        host.lifecycle.addObserver(life)
        profileJob = host.lifecycleScope.launch { host.store.profile.collect { checkAccess() } }
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (!isVisible) reset()
    }

    override fun onDetachedFromWindow() {
        profileJob?.cancel()
        profileJob = null
        host.lifecycle.removeObserver(life)
        prefs.unregisterOnSharedPreferenceChangeListener(settings)
        reset()
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        val layout = SqQuickLayout(w, h, resources.displayMetrics.density)
        fun View.place(box: SqBox) = sqBounds(box.x, box.y, box.width, box.height)
        car.place(layout.car)
        leftStep.place(layout.leftStep)
        rightStep.place(layout.rightStep)
        caption.place(layout.caption)
        warning.place(layout.car)
        stereo.place(layout.stereo)
        studio.place(layout.studio)
        exit.place(layout.close)
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}
