package music.tune.android

import android.graphics.Color
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView

internal var MusicStore.waveTitleOutline: Boolean
    get() = preferences.getBoolean("waveTitleOutline", false)
    set(enabled) { preferences.edit().putBoolean("waveTitleOutline", enabled).apply() }

// Keep the full tap target while insetting the accent outline from the system bars.
internal fun TuneUi.waveTitleButton(verticalInset: Int): android.graphics.drawable.Drawable {
    val outline = shape(AppAccents.tint(0x13), 14).apply {
        setStroke((context.resources.displayMetrics.density * .75f).toInt().coerceAtLeast(1), AppAccents.tint(0x50))
    }
    val ripple = android.graphics.drawable.RippleDrawable(
        android.content.res.ColorStateList.valueOf(AppAccents.tint(0x25)), outline, null)
    return android.graphics.drawable.InsetDrawable(ripple, dp(2), dp(verticalInset), dp(2), dp(verticalInset))
}

private fun MainActivity.waveSheet(
    title: String, body: View, footer: View, counter: View? = null
): android.app.Dialog {
    val shell = ui.column()
    val dialog = bottomSheet(shell, scrollContent = false)
    shell.addView(ui.row().apply {
        setPadding(ui.dp(18), 0, ui.dp(6), 0)
        addView(ui.text(title, 22, bold = true), ui.weight())
        counter?.let { addView(it) }
        addView(ui.icon(Symbol.CLOSE, "Закрыть") { dialog.dismiss() })
        minimumHeight = ui.dp(54)
    }, ui.full())
    val scroll = ScrollView(this).apply {
        isVerticalScrollBarEnabled = false
        addView(body)
    }
    shell.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
    shell.addView(footer, ui.full())
    dialog.setOnShowListener {
        val width = minOf(resources.displayMetrics.widthPixels, ui.dp(590))
        val height = minOf(ui.dp(740), (resources.displayMetrics.heightPixels * .88f).toInt())
        shell.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.AT_MOST))
        dialog.window?.setLayout(width, shell.measuredHeight.coerceAtMost(height))
    }
    return dialog
}

internal fun MainActivity.showWaveFilters(done: (Boolean) -> Unit) {
    val uid = store.profile.value?.uid ?: return
    val pref = listOf("Любимое" to "settingDiversity:favorite", "Хиты" to "settingDiversity:popular", "Незнакомое" to "settingDiversity:discover")
    val languages = listOf("Русский" to "settingLanguage:russian", "Иностранный" to "settingLanguage:not-russian", "Без слов" to "settingLanguage:without-words")
    var genres = emptyList<Pair<String,String>>()
    var expanded = false
    var blend = WaveMoodPrefs.get(store.preferences)
    val selected = store.preferences.getStringSet("waveSettings",emptySet()).orEmpty().toMutableSet()
    val body = ui.column().apply { setPadding(ui.dp(16), 0, ui.dp(16), ui.dp(8)) }
    val footer = ui.row().apply { setPadding(ui.dp(14), ui.dp(8), ui.dp(14), ui.dp(12)) }
    val sheet = waveSheet("Моя волна", body, footer)
    fun applyFilters(start: Boolean) {
        sheet.dismiss()
        if (store.profile.value?.uid != uid) return
        WaveMoodPrefs.save(store.preferences,selected,blend)
        done(start)
    }
    footer.addView(ui.button("Сохранить") { applyFilters(false) }.apply {
        background = ui.touch()
        setPadding(ui.dp(9), 0, ui.dp(9), 0)
    })
    footer.addView(ui.button("Применить", true) { applyFilters(true) },
        LinearLayout.LayoutParams(0, ui.dp(48), 1f).apply { marginStart = ui.dp(6) })
    fun fill() {
        body.removeAllViews()
        val initialPoint = blend ?: WaveBlend.legacy(selected)
        val caption = ui.text(if (initialPoint == null) "Поставьте точку ближе к нужному настроению"
            else "Чем ближе точка к углу, тем больше его доля",13,ui.palette.muted).apply { gravity=Gravity.CENTER }
        fun setMood(point: WaveBlend?) {
            selected.removeAll { it.startsWith(WaveBlend.PREFIX) }
            blend = point
            caption.text = "Чем ближе точка к углу, тем больше его доля"
        }
        body.addView(WaveMoodPad(ui,initialPoint,::setMood),LinearLayout.LayoutParams(-1, ui.dp(214)))
        body.addView(caption,ui.full().apply { topMargin=ui.dp(5) })
        body.addView(ui.row().apply {
            addView(ui.button("Поровну") { setMood(WaveBlend.center); fill() }.apply {
                background = ui.touch()
                textSize = 13f
                setPadding(0,0,0,0)
            }, LinearLayout.LayoutParams(0,ui.dp(44),1f))
            addView(ui.button("Без фильтра настроения") { setMood(null); fill() }.apply {
                background = ui.touch()
                textSize = 13f
                setPadding(0,0,0,0)
            }, LinearLayout.LayoutParams(0,ui.dp(44),1.8f))
        },ui.full())
        val shown = waveFilterGenres(genres,selected,expanded)
        listOf("Предпочтения" to pref, "Жанры" to shown, "Язык" to languages).forEach { (title,group) ->
            body.addView(ui.text(title,17,bold=true).apply { setPadding(0,ui.dp(14),0,ui.dp(4)) })
            val columns = if (resources.configuration.screenWidthDp >= 530) 3 else if (group.size==4 ||
                resources.configuration.screenWidthDp < 355 || resources.configuration.fontScale>1.13f) 2 else 3
            group.chunked(columns).forEach { line ->
                body.addView(ui.row().apply {
                    line.forEachIndexed { i,(label,seed) ->
                        val active = seed in selected
                        addView(ui.button(label,active) {
                            if (!selected.remove(seed)) {
                                selected.removeAll { it.substringBefore(':') == seed.substringBefore(':') }
                                selected.add(seed)
                            }
                            fill()
                        }.apply {
                            textSize = 13f
                            isSelected = active
                            setPadding(ui.dp(2),ui.dp(9),ui.dp(2),ui.dp(9))
                            background = ui.touch(if(active) ui.palette.accent else ui.palette.lifted,21)
                        },LinearLayout.LayoutParams(0,-2,1f).apply { if (i>0) marginStart = ui.dp(5) })
                    }
                },ui.full().apply { topMargin = ui.dp(5) })
            }
            if (title=="Жанры") {
                if (genres.isEmpty()) body.addView(ui.text("Жанры появятся после загрузки станций",13,ui.palette.muted))
                if (genres.size>WAVE_GENRE_PREVIEW) body.addView(ui.button(if (expanded) "Свернуть" else "Ещё") { expanded=!expanded; fill() }.apply { background=ui.touch() },ui.full())
            }
        }
        body.addView(ui.button("Сбросить фильтры") {
            blend = null
            selected.removeAll { it.startsWith("genre:") || it.startsWith("settingMoodEnergy:") || it.startsWith("settingLanguage:") || it.startsWith("settingDiversity:") }
            fill()
        }.apply {
            background = ui.touch()
            setTextColor(ui.palette.muted)
        }, ui.full())
    }
    fun stationsForSheet(rows: List<Shelf>) {
        genres=rows.flatMap { it.cards }.mapNotNull { card ->
            card.stationSeeds().firstOrNull { it.startsWith("genre:") }?.let { card.title to it }
        }.distinctBy { it.second }
    }
    stationsForSheet(discovery)
    if (!store.offline && genres.isEmpty()) {
        val loader=lifecycleScope.launch {
            val rows=runCatching { store.online { stations() } }.getOrNull() ?: return@launch
            if (store.profile.value?.uid==uid && !isDestroyed) {
                discovery=rows.filter { it.title=="Жанры" }
                stationsForSheet(rows)
                fill()
            }
        }
        sheet.setOnDismissListener { loader.cancel() }
    }
    fill()
    sheet.show()
}

internal fun MainActivity.showWaveCalibration(recent: List<Track>, onSearch: () -> Unit, saved: () -> Unit) {
    val uid = store.profile.value?.uid ?: return
    val selected = store.wavePrefs().examples.associateByTo(linkedMapOf()) { it.id }
    val suggestions = (listOfNotNull(currentTrack()) + recent)
        .filterNot { it.isPodcastEpisode || !store.canPlay(it) }
    val songs = (selected.values + suggestions).distinctBy { it.id }.take(24)
    val body = ui.column().apply { setPadding(ui.dp(16), 0, ui.dp(16), ui.dp(8)) }
    val counter = ui.text("", 16, ui.palette.accentText, true)
    val footer = ui.column().apply { setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(12)) }
    val sheet = waveSheet("Калибровка", body, footer, counter)
    val previewButtons = mutableMapOf<String, (Boolean, Boolean) -> Unit>()
    val preview = WavePreview(this, uid) { id, busy ->
        previewButtons.forEach { (key, show) -> show(key == id, key == id && busy) }
    }
    sheet.setOnDismissListener { preview.close() }
    fun saveChoice(): Boolean {
        if (store.profile.value?.uid != uid) return false
        store.saveWavePrefs(store.wavePrefs().withExamples(selected.values))
        saved()
        return true
    }
    fun count() {
        counter.text = "${selected.size} / $WAVE_HINTS"
        counter.contentDescription = "Выбрано ${selected.size} из $WAVE_HINTS"
    }
    count()
    body.addView(ui.text(if (songs.isEmpty()) "Найдите до 10 любимых песен через поиск."
        else "Обложка включает отрывок, название выбирает трек.", 14, ui.palette.muted).apply {
        setPadding(0, ui.dp(4), 0, ui.dp(12))
    }, ui.full())
    body.addView(ui.button("Выбрать через поиск") {
        sheet.dismiss()
        if (saveChoice()) {
            onSearch()
            android.widget.Toast.makeText(this, "В меню трека нажмите «В калибровку волны»", android.widget.Toast.LENGTH_LONG).show()
        }
    }, ui.full().apply { bottomMargin = ui.dp(8) })
    songs.forEach { song ->
        body.addView(ui.row().apply {
            setPadding(ui.dp(4), ui.dp(6), 0, ui.dp(6))
            isFocusable = true
            pressFeedback(.98f)
            addView(FrameLayout(context).apply {
                addView(ui.art(song.cover, 180), FrameLayout.LayoutParams(-1, -1))
                val button = ui.icon(Symbol.PLAY, "Послушать фрагмент", Color.WHITE) { preview.toggle(song) }
                button.background = ui.touch(0x80000000.toInt(), 6)
                addView(button, FrameLayout.LayoutParams(-1, -1))
                val spinner = ProgressBar(context).apply {
                    indeterminateTintList = android.content.res.ColorStateList.valueOf(ui.palette.accent)
                }
                addView(spinner, FrameLayout.LayoutParams(ui.dp(24), ui.dp(24), Gravity.CENTER))
                val show: (Boolean, Boolean) -> Unit = { playing, busy ->
                    button.symbol = if (playing) Symbol.PAUSE else Symbol.PLAY
                    button.tint = when { busy -> Color.TRANSPARENT; playing -> ui.palette.accent; else -> Color.WHITE }
                    button.contentDescription = (if (playing) "Остановить фрагмент" else "Послушать 15 секунд") + ", " + song.title
                    button.tooltipText = button.contentDescription
                    button.invalidate()
                    spinner.visibility = if (busy) View.VISIBLE else View.GONE
                }
                previewButtons[song.id] = show
                show(song.id == preview.id, song.id == preview.id && preview.preparing)
            }, LinearLayout.LayoutParams(ui.dp(48),ui.dp(48)))
            addView(ui.column().apply {
                addView(ui.line(song.title, 15, bold = true))
                addView(ui.space(3))
                addView(ui.line(song.artistText, 13, ui.palette.muted))
            }, ui.weight().apply { marginStart = ui.dp(10) })
            val marker = IconView(context, Symbol.ADD, ui.palette.muted)
            addView(marker, LinearLayout.LayoutParams(ui.dp(40), ui.dp(42)))
            fun updateRow() {
                val active = selected.containsKey(song.id)
                isSelected = active
                background = ui.touch(if (active) AppAccents.tint(0x19) else Color.TRANSPARENT, 6)
                marker.symbol = if (active) Symbol.CHECK_CIRCLE else Symbol.ADD
                marker.tint = if (active) ui.palette.accentText else ui.palette.muted
                marker.invalidate()
            }
            updateRow()
            setOnClickListener {
                if (selected.remove(song.id) == null) {
                    if (selected.size >= WAVE_HINTS) {
                        android.widget.Toast.makeText(context, "Сначала уберите один трек", android.widget.Toast.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }
                    selected[song.id] = song
                }
                updateRow()
                count()
            }
        }, ui.full())
    }
    footer.addView(ui.button("Сохранить", true) {
        sheet.dismiss()
        saveChoice()
    }, ui.full(48))
    sheet.show()
}
