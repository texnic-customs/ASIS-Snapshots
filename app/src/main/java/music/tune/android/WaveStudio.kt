package music.tune.android

import android.graphics.Color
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

internal fun MainActivity.showWaveStudio(calibration: Boolean, recent: List<Track>, onSearch: () -> Unit, done: (Boolean) -> Unit) {
    val uid = store.profile.value?.uid ?: return
    val choices = listOf(
        "Характер" to listOf("Любимое" to "settingDiversity:favorite", "Открытия" to "settingDiversity:discover", "Хиты" to "settingDiversity:popular"),
        "Настроение" to listOf("Бодрое" to "settingMoodEnergy:active", "Весёлое" to "settingMoodEnergy:fun",
            "Спокойное" to "settingMoodEnergy:calm", "Грустное" to "settingMoodEnergy:sad"),
        "Язык" to listOf("Русский" to "settingLanguage:russian", "Иностранный" to "settingLanguage:not-russian",
            "Без слов" to "settingLanguage:without-words")
    )
    val selected = store.preferences.getStringSet("waveSettings",emptySet()).orEmpty().toMutableSet()
    var options = store.wavePrefs()
    var audioMode = store.waveFormatMode
    var tab = if (calibration) 1 else 0
    var cleared = false
    val songs = (options.examples + listOfNotNull(currentTrack()) + recent)
        .filterNot { it.isPodcastEpisode || !store.canPlay(it) }.distinctBy { it.id }.take(24)
    val shell = ui.column()
    val sheet = bottomSheet(shell,scrollContent = false)
    val previewButtons = mutableMapOf<String, (Boolean, Boolean) -> Unit>()
    val preview = WavePreview(this, uid) { id, busy ->
        previewButtons.forEach { (key, show) -> show(key == id, key == id && busy) }
    }
    sheet.setOnDismissListener { preview.close() }
    val info = ui.text("ⓘ", 20, ui.palette.muted).apply {
        gravity = Gravity.CENTER
        contentDescription = "Как работает калибровка"
        background = ui.touch()
        isFocusable = true
        setOnClickListener {
            val detail = ui.column().apply {
                setPadding(ui.dp(22), ui.dp(20), ui.dp(22), ui.dp(24))
                addView(ui.text("Калибровка",21,bold=true))
                fun explain(title: String, detail: String) {
                    addView(ui.space(14))
                    addView(ui.text(title,16,bold=true))
                    addView(ui.space(5))
                    addView(ui.text(detail,15,ui.palette.muted))
                }
                explain("Как я слушаю", "Дослушанные песни повышают шансы похожих треков. После раннего пропуска трек не попадёт в новые подборки волны 48 часов.")
                explain("Умная волна", "Сравнивает темп, энергию, тембр, язык и год песен с ориентирами и очередью. При включённом обучении учитывает дослушивания и пропуски. Анализ остаётся на телефоне.")
                explain("ИИ-треки", "Фильтр работает только с известными метками. Для аккаунта Яндекса есть отдельная настройка «Меньше ИИ».")
                explain("Ориентиры", "Нажмите на обложку для отрывка на 15 секунд, на название для выбора трека. Лайки в Яндексе не изменятся.")
            }
            bottomSheet(detail).show()
        }
    }
    val head = ui.row().apply {
        setPadding(ui.dp(18),0,ui.dp(6),0)
        addView(ui.line("Моя волна",23,bold=true),ui.weight())
        addView(info,LinearLayout.LayoutParams(ui.dp(44),ui.dp(48)))
        addView(ui.icon(Symbol.CLOSE,"Закрыть") { sheet.dismiss() })
    }
    val tabs = ui.row().apply { setPadding(ui.dp(16),0,ui.dp(16),0) }
    val scroll = ScrollView(this).apply { isVerticalScrollBarEnabled = false }
    val body = ui.column().apply { setPadding(ui.dp(16),0,ui.dp(16),ui.dp(12)) }
    scroll.addView(body)
    shell.addView(head,ui.full(52))
    shell.addView(tabs,ui.full(44))
    shell.addView(scroll,LinearLayout.LayoutParams(-1,0,1f))
    fun save() {
        if (store.profile.value?.uid != uid) return
        store.saveWavePrefs(options)
        store.waveFormatMode = audioMode
        store.preferences.edit().putStringSet("waveSettings",selected.toSet()).apply()
    }
    shell.addView(ui.row().apply {
        setPadding(ui.dp(14),ui.dp(8),ui.dp(14),ui.dp(12))
        addView(ui.button("Сохранить") {
            save()
            sheet.dismiss()
            done(false)
        }.apply { background = ui.touch(); setPadding(ui.dp(9),0,ui.dp(9),0) })
        addView(ui.button("Включить",true) {
            save()
            preview.stop(resume = false)
            sheet.dismiss()
            done(true)
        },LinearLayout.LayoutParams(0,ui.dp(48),1f).apply { marginStart = ui.dp(6) })
    },ui.full())
    fun caption(text: String) = ui.text(text,14,ui.palette.muted).apply {
        setLineSpacing(ui.dp(3).toFloat(),1f)
        setPadding(0,ui.dp(8),0,ui.dp(6))
    }
    fun fill() {
        val previous = scroll.scrollY
        info.visibility = if (tab == 1) View.VISIBLE else View.GONE
        previewButtons.clear()
        if (tab != 1 || !options.enabled) preview.stop()
        tabs.removeAllViews()
        body.removeAllViews()
        listOf("Настроение","Калибровка").forEachIndexed { i, label ->
            tabs.addView(ui.chip(label,i == tab) {
                tab = i
                fill()
                scroll.post { scroll.scrollTo(0,0) }
            }.apply { setPadding(ui.dp(5),0,ui.dp(5),0) },
                LinearLayout.LayoutParams(0,ui.dp(39),1f).apply { if (i==1) marginStart=ui.dp(8) })
        }
        if (tab == 0) {
            choices.forEach { (title,group) ->
                body.addView(ui.text(title,17,bold=true).apply { setPadding(0,ui.dp(14),0,ui.dp(4)) })
                val columns = if (resources.configuration.screenWidthDp >= 530) group.size else if (group.size==4 ||
                    resources.configuration.screenWidthDp < 355 || resources.configuration.fontScale>1.13f) 2 else 3
                group.chunked(columns).forEach { line ->
                    body.addView(ui.row().apply {
                        line.forEachIndexed { i,(label,seed) ->
                            val active = seed in selected
                            addView(ui.button(label,active) {
                                if (!selected.remove(seed)) {
                                    selected.removeAll(group.map { it.second }.toSet())
                                    selected.add(seed)
                                }
                                fill()
                            }.apply {
                                textSize = 13f
                                isSelected = active
                                setPadding(ui.dp(2),ui.dp(9),ui.dp(2),ui.dp(9))
                                background = ui.touch(if(active) ui.palette.accent else ui.palette.lifted,7)
                            },LinearLayout.LayoutParams(0,-2,1f).apply { if (i>0) marginStart = ui.dp(5) })
                        }
                    },ui.full().apply { topMargin = ui.dp(5) })
                }
            }
            body.addView(ui.text("Формат записей", 17, bold = true).apply {
                setPadding(0, ui.dp(16), 0, ui.dp(6))
            })
            waveFormatModes.forEach { (mode, label) ->
                val active = mode == audioMode
                body.addView(ui.row().apply {
                    setPadding(ui.dp(10), 0, ui.dp(10), 0)
                    isSelected = active
                    isFocusable = true
                    background = ui.touch(if (active) AppAccents.tint(0x1a) else Color.TRANSPARENT, 9)
                    addView(ui.text(label, 15, if (active) ui.palette.accentText else ui.palette.text, true), ui.weight())
                    addView(IconView(context, if (active) Symbol.CHECK_CIRCLE else Symbol.CIRCLE,
                        if (active) ui.palette.accentText else ui.palette.muted), LinearLayout.LayoutParams(ui.dp(22), ui.dp(22)))
                    setOnClickListener { audioMode = mode; fill() }
                }, ui.full(44))
            }
            body.addView(caption(when {
                store.preferences.getBoolean("pureAudio", false) -> "Пока включён Pure Audio, для музыки действует режим «Только FLAC»."
                audioMode == "strict" -> "Если FLAC не подтверждён, волна пропустит песню. Доступных треков может стать меньше."
                audioMode == "prefer" -> "Если FLAC недоступен, волна сможет включить другую версию."
                else -> "Качество зависит от выбранной записи и настроек звука."
            }))
            body.addView(ui.button("Сбросить фильтры") { selected.clear(); audioMode = "any"; fill() }.apply {
                background = ui.touch()
                setTextColor(ui.palette.muted)
            },ui.full())
        } else {
            fun option(title: String, active: Boolean, change: ()->Unit) {
                body.addView(ui.row().apply {
                    background = ui.touch()
                    isFocusable = true
                    minimumHeight = ui.dp(47)
                    setOnClickListener { change(); fill() }
                    isSelected = active
                    contentDescription = title + if (active) ", включено" else ", выключено"
                    addView(ui.text(title,15,bold=true),ui.weight())
                    addView(IconView(this@showWaveStudio,if(active) Symbol.CHECK_CIRCLE else Symbol.CIRCLE,
                        if(active) ui.palette.accentText else ui.palette.muted),LinearLayout.LayoutParams(ui.dp(40),ui.dp(40)))
                },ui.full())
            }
            option("Подбор на телефоне",options.enabled) { options=options.copy(enabled=!options.enabled) }
            if (options.enabled) {
                option("Учитывать, как я слушаю",options.learn) { options=options.copy(learn=!options.learn) }
                option("Умная волна · эксперимент",options.smart) { options=options.withSmart(!options.smart) }
                option("Больше свежих релизов",options.freshReleases) { options=options.copy(freshReleases=!options.freshReleases) }
                option("Меньше повторов",options.spacing) { options=options.copy(spacing=!options.spacing) }
            }
            if (!cleared) body.addView(ui.button("Сбросить обучение") {
                tuneConfirm("Сбросить обучение?", "Сбросить", "Удалятся сигналы за последние 14 дней на этом устройстве. Ваши лайки и выбранные ориентиры сохранятся.", destructive=true) {
                    if (store.profile.value?.uid == uid) {
                        store.clearWaveLearning()
                        cleared = true
                        fill()
                    }
                }
            }.apply { background=ui.touch() },ui.full())
            else body.addView(caption("История обучения очищена"))
            option("Пропускать ИИ-треки",options.skipAi) { options=options.copy(skipAi=!options.skipAi) }
            if (options.enabled) {
                body.addView(ui.text("Ваши ориентиры · " + options.examples.size + "/$WAVE_HINTS",19,bold=true)
                    .apply { setPadding(0,ui.dp(12),0,0) })
                body.addView(caption("Обложка включает отрывок, название выбирает трек."))
                songs.forEach { song ->
                    val active = options.examples.any { it.id == song.id }
                    body.addView(ui.row().apply {
                        setPadding(ui.dp(4),ui.dp(6),0,ui.dp(6))
                        background = ui.touch(if(active) AppAccents.tint(0x19) else Color.TRANSPARENT,6)
                        isSelected = active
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
                            addView(ui.line(song.title,15,bold=true))
                            addView(ui.space(3))
                            addView(ui.line(song.artistText,13,ui.palette.muted))
                        },ui.weight().apply { marginStart=ui.dp(10) })
                        addView(IconView(this@showWaveStudio,if (active) Symbol.CHECK_CIRCLE else Symbol.ADD,
                            if(active) ui.palette.accentText else ui.palette.muted),LinearLayout.LayoutParams(ui.dp(40),ui.dp(42)))
                        setOnClickListener {
                            if (!active && options.examples.size >= WAVE_HINTS) {
                                android.widget.Toast.makeText(context,"Сначала уберите один ориентир",android.widget.Toast.LENGTH_SHORT).show()
                            } else {
                                options = options.copy(examples = if (active) options.examples.filterNot { it.id==song.id }
                                    else options.examples + song)
                                fill()
                            }
                        }
                    },ui.full())
                }
                body.addView(ui.button("Выбрать через поиск") {
                    save()
                    sheet.dismiss()
                    onSearch()
                    android.widget.Toast.makeText(this,"В меню трека нажмите «В калибровку волны»",android.widget.Toast.LENGTH_LONG).show()
                },ui.full().apply { topMargin=ui.dp(12) })
                if(options.examples.isNotEmpty()) body.addView(ui.button("Очистить выбор") {
                    options = options.copy(examples=emptyList())
                    fill()
                }.apply { background=ui.touch() },ui.full())
            }
        }
        scroll.post { scroll.scrollTo(0,previous) }
    }
    fill()
    sheet.show()
    sheet.window?.setLayout(minOf(resources.displayMetrics.widthPixels,ui.dp(590)),
        minOf(ui.dp(740),(resources.displayMetrics.heightPixels*.88f).toInt()))
}
