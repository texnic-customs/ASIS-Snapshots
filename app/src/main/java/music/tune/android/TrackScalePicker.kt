package music.tune.android

import android.content.SharedPreferences
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView

internal fun SettingsGroup.trackScalePicker(activity: MainActivity, prefs: SharedPreferences, refresh: () -> Unit) {
    val current = TrackScale.from(prefs.getString("progressMotion", null))
    line("Шкала трека", current.title, chevron = true, keywords = "прогресс бар прогрессбар анимация полоса " + trackScaleOptions.joinToString(" ") { it.second }) {
        activity.chooseTrackScale(current) { draft ->
            prefs.edit().putString("progressMotion", draft.id).apply()
            refresh()
        }
    }
}

/** One live sample for the whole picker. Closing it leaves the current track and preferences untouched. */
private fun MainActivity.chooseTrackScale(current: TrackScale, applyStyle: (TrackScale) -> Unit) {
    val body = ui.column().apply { setPadding(ui.dp(16), ui.dp(20), ui.dp(16), ui.dp(22)) }
    val sheet = bottomSheet(body)
    val preview = TrackScalePreview(ui, current).apply {
        background = ui.appearanceSampleBackground(ui.palette.accent)
    }
    val hint = ui.text("Эквалайзер движется под музыку", 13, ui.palette.muted).apply {
        setPadding(0, ui.dp(6), 0, 0)
    }
    body.addView(ui.text("Шкала трека", 22, bold = true))
    body.addView(ui.space(14))
    body.addView(preview, ui.full(58))
    body.addView(hint, ui.full())
    var draft = current
    val buttons = mutableMapOf<TrackScale, TextView>()
    fun select(style: TrackScale) {
        draft = style
        preview.showStyle(style)
        hint.visibility = if (style == TrackScale.EQUALIZER) View.VISIBLE else View.GONE
        for ((choice, button) in buttons) {
            val active = choice == style
            button.isSelected = active
            button.background = ui.touch(if (active) AppAccents.tint(0x24) else ui.palette.lifted, 13)
            button.setTextColor(if (active) ui.palette.accentText else ui.palette.text)
        }
    }
    val config = resources.configuration
    val columns = if (config.screenWidthDp < 300 || config.fontScale > 1.55f) 1 else 2
    trackScaleOptions.chunked(columns).forEach { group ->
        body.addView(ui.space(8))
        val row = ui.row()
        for ((i, option) in group.withIndex()) {
            val style = TrackScale.from(option.first)
            val button = ui.button(option.second) { select(style) }.apply {
                setPadding(ui.dp(8), ui.dp(10), ui.dp(8), ui.dp(10))
            }
            buttons[style] = button
            row.addView(button, LinearLayout.LayoutParams(0, -1, 1f).apply {
                if (i > 0) marginStart = ui.dp(8)
            })
        }
        body.addView(row, ui.full())
    }
    body.addView(ui.space(16))
    body.addView(ui.button("Применить", primary = true) {
        sheet.dismiss()
        if (draft != current) applyStyle(draft)
    }.apply { textSize = 17f }, ui.full())
    select(current)
    sheet.show()
    sheet.window?.setLayout(minOf(resources.displayMetrics.widthPixels, ui.dp(510)), -2)
}
