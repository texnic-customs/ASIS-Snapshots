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
    private val host: MainActivity,
    private val close: () -> Unit
) : FrameLayout(host) {
    private val ui = TuneUi(host)
    private val prefs = host.store.preferences
    private val owner = host.store.profile.value?.uid
    private val pure get() = prefs.getBoolean("pureAudio", false)
    private val preview = SqPreview()
    private val car = SqCarView(ui, embedded = true) { point ->
        if (allowed() && !pure) {
            preview.apply(SqMix(point))
            refresh()
        } else checkAccess()
    }
    private val warning = ui.text("Для настройки сцены выключите Pure Audio в студии SQ", 15, bold = true).apply {
        background = ui.shape(0x88000000.toInt(), 16)
        gravity = Gravity.CENTER
        setPadding(ui.dp(8), 0, ui.dp(8), 0)
        setAutoSizeTextTypeUniformWithConfiguration(11, 16, 1, TypedValue.COMPLEX_UNIT_DIP)
    }
    private val stereo = action("Стерео") { reset() }
    private val studio = action("Студия SQ") {
        val point = preview.mix.point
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
        car.setPoint(preview.mix.point)
        stereo.isSelected = !preview.mix.active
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
        if (!isVisible && preview.mix.active) reset()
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
        val layout = SqLayout(w, h, resources.displayMetrics.density, quick = true)
        with(layout) {
            car.sqBounds(0, 0, stageWidth, stageHeight)
            warning.sqBounds(0, 0, stageWidth, stageHeight)
            val size = minOf(ui.dp(54), if (twoRows) (h - gap) / 2 else controlsHeight, controlsWidth / 3)
            val left = w - controlsWidth
            val top = when {
                twoRows -> (h - size * 2 - gap) / 2
                side -> (h - size) / 2
                else -> h - size
            }
            val free = (controlsWidth - size - gap).coerceAtLeast(0)
            val stereoWidth = if (twoRows) free else (free - gap) * 4 / 9
            stereo.sqBounds(left, top, stereoWidth, size)
            exit.sqBounds(w - size, top, size, size)
            if (twoRows) studio.sqBounds(left, top + size + gap, controlsWidth, size)
            else studio.sqBounds(left + stereoWidth + gap, top, free - stereoWidth - gap, size)
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}
