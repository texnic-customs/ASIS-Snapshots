package music.tune.android

import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import android.content.res.ColorStateList
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.SeekBar
import kotlin.math.roundToInt

internal object CarDisplay {
    const val ENABLED = "car.layout"
    const val SCALE = "car.scale"
    const val TOP = "car.player"
    const val DEFAULT = 115
    const val COVER = 0
    const val BACKGROUND = 1
    const val LYRICS = 2
    private val modes = listOf("Маленькая обложка", "Только фон", "Текст песни")
    fun mode(prefs: SharedPreferences) = prefs.getInt(TOP, COVER).coerceIn(modes.indices)

    // Bound the density override to this Activity. Keep a usable short edge even
    // on displays reporting a large density or when split screen is active.
    fun density(dpi: Int, width: Int, height: Int, requested: Int): Int {
        val safe = minOf(width / 340f, height / 390f).coerceAtLeast(1f)
        return (dpi * minOf(requested.coerceIn(90, 150) / 100f, safe)).roundToInt().coerceAtLeast(1)
    }

    fun wrap(base: Context): Context {
        val prefs = base.getSharedPreferences("tune", Context.MODE_PRIVATE)
        if (!prefs.getBoolean(ENABLED, false)) return base
        val cfg = base.resources.configuration
        val dpi = density(cfg.densityDpi, cfg.screenWidthDp, cfg.screenHeightDp, prefs.getInt(SCALE, DEFAULT))
        if (dpi == cfg.densityDpi) return base
        fun dp(n: Int) = (n.toFloat() * cfg.densityDpi / dpi).roundToInt()
        return base.createConfigurationContext(Configuration().apply {
            densityDpi = dpi
            screenWidthDp = dp(cfg.screenWidthDp)
            screenHeightDp = dp(cfg.screenHeightDp)
            smallestScreenWidthDp = dp(cfg.smallestScreenWidthDp)
        })
    }

    fun settings(host: MainActivity, group: SettingsGroup, refresh: () -> Unit) {
        val prefs = host.store.preferences
        val ui = host.ui
        group.toggle("Режим автомагнитолы", host.carMode, keywords = "автозвук экран масштаб") {
            prefs.edit().putBoolean(ENABLED, it).apply()
            host.applyCarLayout()
        }
        if (!host.carMode) return
        val value = prefs.getInt(SCALE, DEFAULT).coerceIn(90, 150)
        fun change(percent: Int) {
            if (value == percent) return
            prefs.edit().putInt(SCALE, percent).apply()
            host.applyCarLayout()
        }
        val label = ui.text("Масштаб интерфейса · $value%", 16, bold = true)
        val slider = SeekBar(host).apply {
            contentDescription = "Масштаб интерфейса"
            max = 12
            progress = (value - 90) / 5
            progressTintList = ColorStateList.valueOf(ui.palette.accent)
            thumbTintList = progressTintList
            var tracking = false
            val commit = Runnable { change(90 + progress * 5) }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onStartTrackingTouch(bar: SeekBar) { tracking = true; removeCallbacks(commit) }
                override fun onStopTrackingTouch(bar: SeekBar) { tracking = false; commit.run() }
                override fun onProgressChanged(bar: SeekBar, position: Int, user: Boolean) {
                    if (!user) return
                    val percent = 90 + position * 5
                    label.text = "Масштаб интерфейса · $percent%"
                    label.textSize = 16f * percent / value
                    if (!tracking) { removeCallbacks(commit); postDelayed(commit, 500L) }
                }
            })
            addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = Unit
                override fun onViewDetachedFromWindow(v: View) { v.removeCallbacks(commit) }
            })
        }
        group.add(ui.column().apply {
            setPadding(ui.dp(16), ui.dp(6), ui.dp(16), ui.dp(14))
            addView(ui.row().apply {
                addView(label, ui.weight())
                addView(ui.button("Сбросить") { change(DEFAULT) }, LinearLayout.LayoutParams(-2, ui.dp(48)))
            }, ui.full())
            addView(slider, ui.full(50))
            addView(ui.row().apply {
                addView(ui.text("Мельче", 13, ui.palette.muted), ui.weight())
                addView(ui.text("Крупнее", 13, ui.palette.muted).apply { gravity = Gravity.END })
            }, ui.full())
        }, "Масштаб интерфейса", "автомагнитола размер кнопок")
        group.line("Верх плеера", modes[mode(prefs)], chevron = true) {
            host.choose("Верх плеера", modes, mode(prefs)) {
                prefs.edit().putInt(TOP, it).apply()
                refresh()
            }
        }
    }
}
