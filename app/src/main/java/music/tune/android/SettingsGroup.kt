package music.tune.android

import android.content.res.ColorStateList
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.Switch

internal class SettingsGroup(private val ui: TuneUi, title: String, footer: String) {
    internal data class Entry(val view: View, val title: String, val keywords: String)
    internal val entries = mutableListOf<Entry>()
    private val card = ui.column().apply {
        background = ui.shape(if (ui.palette.light) android.graphics.Color.WHITE else ui.palette.panel, 12)
        clipToOutline = true
    }
    val view = ui.column().apply {
        setPadding(ui.dp(16), ui.dp(20), ui.dp(16), 0)
        if (title.isNotBlank()) addView(ui.text(title, 13, ui.palette.muted).apply {
            setPadding(ui.dp(16), 0, ui.dp(16), ui.dp(7))
        }, ui.full())
        addView(card, ui.full())
        if (footer.isNotBlank()) addView(ui.text(footer, 13, ui.palette.muted).apply {
            setPadding(ui.dp(16), ui.dp(7), ui.dp(16), 0)
            setLineSpacing(ui.dp(2).toFloat(), 1f)
        }, ui.full())
    }

    fun add(view: View, label: String = "", keywords: String = "") {
        if (label.isNotBlank()) entries += Entry(view, label, keywords)
        if (card.childCount > 0) card.addView(ui.divider(), ui.full(1).apply { marginStart = ui.dp(16) })
        card.addView(view, ui.full())
    }

    fun line(title: String, value: String = "", icon: Symbol? = null, color: Int = ui.palette.text,
             chevron: Boolean = false, checked: Boolean = false, enabled: Boolean = true, keywords: String = "", click: (() -> Unit)? = null) = add(lineView().apply {
        icon?.let { addView(IconView(ui.context, it, color), LinearLayout.LayoutParams(ui.dp(24), ui.dp(24)).apply {
            marginEnd = ui.dp(10)
        }) }
        val label = ui.text(title, 16, if (enabled) color else ui.palette.muted)
        if (value.isBlank()) {
            addView(label, ui.weight())
        } else {
            val status = ui.text(value, 15, ui.palette.muted).apply { fontFeatureSettings = "tnum" }
            val reserved = 64 + 10 + (if (chevron) 25 else 0) + (if (checked) 26 else 0) + (if (icon != null) 34 else 0)
            val available = ui.dp((resources.configuration.screenWidthDp - reserved).coerceAtLeast(0))
            if (label.paint.measureText(title) + status.paint.measureText(value) > available) {
                addView(ui.column().apply {
                    addView(label)
                    addView(ui.space(2))
                    addView(status.apply { textSize = 14f })
                }, ui.weight())
            } else {
                addView(label, ui.weight())
                status.setPadding(ui.dp(8), 0, 0, 0)
                addView(status)
            }
        }
        if (checked) addView(IconView(ui.context, Symbol.CHECK, ui.palette.accentText).apply {
            iconSize = 16
        }, LinearLayout.LayoutParams(ui.dp(20), ui.dp(20)).apply { marginStart = ui.dp(6) })
        if (chevron) addView(IconView(ui.context, Symbol.BACK, ui.palette.muted).apply {
            rotation = 180f
            iconSize = 13
        }, LinearLayout.LayoutParams(ui.dp(19), ui.dp(20)).apply { marginStart = ui.dp(6) })
        if (click != null && enabled) {
            background = ui.touch()
            setOnClickListener { click() }
            isFocusable = true
        }
    }, title, keywords)

    fun toggle(title: String, checked: Boolean, subtitle: String = "", enabled: Boolean = true,
               keywords: String = "", change: (Boolean) -> Unit) =
        add(toggleRow(title,checked,subtitle,enabled,change = change), title, keywords)

    private fun toggleRow(title: String, checked: Boolean, subtitle: String, enabled: Boolean, mayEnable: (() -> Boolean)? = null, change: (Boolean) -> Unit) =
        lineView().apply {
            val toggle = object : Switch(ui.context), AppAccents.Listener {
                private val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
                override fun paletteChanged() {
                    trackTintList = ColorStateList(states, intArrayOf(ui.palette.accent, ui.palette.lifted))
                }
            }.apply {
                isChecked = checked
                isEnabled = enabled
                contentDescription = title
                thumbTintList = ColorStateList.valueOf(android.graphics.Color.WHITE)
                paletteChanged()
                AppAccents.observe(this)
                setOnCheckedChangeListener { button, value ->
                    if (value && mayEnable?.invoke() == false) button.isChecked = false
                    else change(value)
                }
            }
            addView(ui.column().apply {
                setPadding(0, 0, ui.dp(10), 0)
                addView(ui.text(title, 16, if (enabled) ui.palette.text else ui.palette.muted))
                if (subtitle.isNotBlank()) {
                    addView(ui.space(3))
                    addView(ui.text(subtitle, 13, ui.palette.muted))
                }
            }, ui.weight())
            addView(toggle)
            if (enabled) setOnClickListener { toggle.toggle() }
        }

    // The playback settings and studio sheet can both remain attached.
    fun boost(prefs: android.content.SharedPreferences) {
        val title = "Повышенная громкость · экспериментально"
        audioToggle(prefs, OutputBoost.KEY, title, "усиление звук") { pure ->
            toggleRow(title, !pure && prefs.getBoolean(OutputBoost.KEY, false),
                if (pure) "Недоступно в режиме Pure Audio"
                else "До +6 дБ для текущего выхода. Перед включением убавьте громкость. Возможны искажения.",
                !pure, mayEnable = {
                    val playing = PlayingOutputs.current() != null
                    if (!playing) android.widget.Toast.makeText(ui.context,
                        "Сначала запустите музыку на нужном устройстве", android.widget.Toast.LENGTH_SHORT).show()
                    playing
                }) { value -> prefs.edit().putBoolean(OutputBoost.KEY, value).apply() }
        }
    }

    fun normalization(prefs: android.content.SharedPreferences) {
        audioToggle(prefs, "normalize", "Выравнивать громкость", "нормализация звука тише громче pure audio") { pure ->
            toggleRow("Выравнивать громкость",
                !pure && SoundSettings.normalizationEnabled(prefs),
                if (pure) "Недоступно в режиме Pure Audio" else "Снижает уровень громких записей",
                !pure) { value ->
                if (!prefs.getBoolean("pureAudio",false)) prefs.edit().putBoolean("normalize",value).apply()
            }
        }
    }

    private fun audioToggle(prefs: android.content.SharedPreferences, pref: String, title: String, keywords: String, row: (Boolean) -> View) {
        val container = ui.column()
        fun sync() {
            val pure = prefs.getBoolean("pureAudio",false)
            container.removeAllViews()
            container.addView(row(pure), ui.full())
        }
        container.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (key == null || key == pref || key == "pureAudio") sync()
            }
            override fun onViewAttachedToWindow(v: View) {
                prefs.registerOnSharedPreferenceChangeListener(listener)
                sync()
            }
            override fun onViewDetachedFromWindow(v: View) {
                prefs.unregisterOnSharedPreferenceChangeListener(listener)
            }
        })
        add(container, title, keywords)
    }

    fun lineView() = ui.row().apply {
        minimumHeight = ui.dp(48)
        gravity = Gravity.CENTER_VERTICAL
        setPadding(ui.dp(16), ui.dp(10), ui.dp(16), ui.dp(10))
    }
}
