package music.tune.android

import android.graphics.Color
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

internal val waveFormatModes = listOf("any" to "Любое качество", "prefer" to "Предпочитать FLAC", "strict" to "Только FLAC")
internal var MusicStore.waveFormatMode: String
    get() = preferences.getString("waveFlac","any")?.takeIf { id -> waveFormatModes.any { it.first == id } } ?: "any"
    set(value) { if (waveFormatMode != value) preferences.edit().putString("waveFlac",value).apply() }

// Fixed header and scrolling content on both cover and unfolded screens.
internal class ToolPanel(val host: MainActivity, name: String, val onClose: () -> Unit = {}) {
    val ui=host.ui
    val shell=ui.column()
    val sheet=host.bottomSheet(shell,scrollContent=false)
    val list=ui.column().apply { setPadding(ui.dp(18),0,ui.dp(18),ui.dp(24)) }
    val scroll=ScrollView(host).apply { addView(list) }
    init {
        shell.addView(ui.row().apply {
            setPadding(ui.dp(18),0,ui.dp(8),0)
            addView(ui.line(name,21,bold=true).apply { typeface=ui.display },ui.weight())
            addView(ui.icon(Symbol.CLOSE,"Закрыть"){ sheet.dismiss() })
        },ui.full(58))
        shell.addView(scroll,LinearLayout.LayoutParams(-1,0,1f))
        sheet.setOnDismissListener { onClose() }
    }
    fun show() {
        sheet.show()
        sheet.window?.setLayout(minOf(host.resources.displayMetrics.widthPixels,ui.dp(650)),
            minOf(ui.dp(790),(host.resources.displayMetrics.heightPixels*.86f).toInt()))
    }
    fun note(value:String) = ui.text(value,14,ui.palette.muted).apply {
        setLineSpacing(ui.dp(2).toFloat(),1f)
        setPadding(0,ui.dp(6),0,ui.dp(10))
        list.addView(this,ui.full())
    }
    fun section(value:String) {
        list.addView(ui.text(value,17,ui.palette.accentText,true).apply {
            setPadding(0,ui.dp(16),0,ui.dp(6))
        },ui.full())
    }
    fun row(name:String,subtitle:String="",icon:Symbol=Symbol.CHEVRON_RIGHT,click:()->Unit) =
        ui.row().apply {
            minimumHeight=ui.dp(56)
            setPadding(ui.dp(14),ui.dp(10),ui.dp(12),ui.dp(10))
            isFocusable=true
            background=ui.touch(ui.palette.lifted,12)
            addView(ui.column().apply {
                addView(ui.text(name,15,bold=true),ui.full())
                if (subtitle.isNotBlank()) addView(ui.text(subtitle,12,ui.palette.muted).apply {
                    setPadding(0,ui.dp(4),ui.dp(6),0)
                },ui.full())
            },ui.weight())
            addView(IconView(host,icon,ui.palette.accentText),LinearLayout.LayoutParams(ui.dp(22),ui.dp(22)))
            setOnClickListener { click() }
            list.addView(this,ui.full().apply { topMargin=ui.dp(6) })
        }
}

private val ratePattern = Regex("""(\d+) кбит/с""")

internal fun MainActivity.trafficLabel(trackId: String): String? {
    val limit = store.trafficLimit ?: return null
    val decoded = controller?.decoderInfo(trackId)
    val rate = sequenceOf(decoded, store.files.playingFormat(trackId)).filterNotNull()
        .firstNotNullOfOrNull { ratePattern.find(it)?.groupValues?.get(1) }
    return if (rate == null) "до $limit кбит/с" else "$rate · до $limit кбит/с"
}

internal suspend fun MainActivity.observeAudioConflicts() {
    store.files.audioConflict.collectLatest { conflict ->
        if (conflict == null || isFinishing || isDestroyed) return@collectLatest
        val body = ui.column().apply { setPadding(ui.dp(20), ui.dp(18), ui.dp(20), ui.dp(22)) }
        val dialog = bottomSheet(body)
        body.addView(ui.text(conflict.message, 19, bold = true), ui.full())
        body.addView(ui.text("${conflict.track.artistText} · ${conflict.track.title}", 15, ui.palette.muted),
            ui.full().apply { topMargin = ui.dp(8); bottomMargin = ui.dp(12) })
        fun option(label: String, choice: AudioChoice, primary: Boolean = false) {
            body.addView(ui.button(label, primary) {
                if (store.files.audioConflict.compareAndSet(conflict, null)) conflict.respond(choice)
                dialog.dismiss()
            }, ui.full().apply { topMargin = ui.dp(5) })
        }
        if (conflict.status != NO_CAPPED_AUDIO && !conflict.track.unavailable && conflict.track.originalAvailable != false &&
            !PersonalSongs.personalId(conflict.track.id) && !AlternateVersions.isSyntheticTrackId(conflict.track.id)) {
            option(if (conflict.status == NON_FLAC_REPLACEMENT) "Искать FLAC Яндекса" else "Яндекс в пределах лимита",
                AudioChoice.ORIGINAL_ONCE, true)
        }
        option(if (conflict.status == NON_FLAC_REPLACEMENT) "Разово слушать без FLAC" else "Разово разрешить превышение",
            AudioChoice.ALLOW_ONCE)
        option("Пропустить трек", AudioChoice.SKIP)
        dialog.setOnCancelListener { store.files.audioConflict.compareAndSet(conflict, null) }
        dialog.show()
        dialog.window?.setLayout(minOf(resources.displayMetrics.widthPixels, ui.dp(490)), -2)
        try { awaitCancellation() } finally { dialog.dismiss() }
    }
}

internal fun MainActivity.showRecordingDetails(track:Track) {
    val sheet=ui.column().apply { setPadding(ui.dp(20),ui.dp(20),ui.dp(20),ui.dp(25)) }
    val dlg=bottomSheet(sheet)
    sheet.addView(ui.text("Спектр и формат",22,bold=true))
    val source=ui.text(store.files.formatReport(track.id, controller)?.label ?: "Формат не определён",17,ui.palette.accentText,true)
    sheet.addView(source.apply { setPadding(0,ui.dp(14),0,ui.dp(8)) })
    sheet.addView(ui.text(track.artistText+" · "+track.title,15))
    if (!BuildConfig.IS_WATCH) {
        val spectrum = TrackSpectrum(this, track.id)
        sheet.addView(spectrum, ui.full(120).apply { topMargin = ui.dp(14) })
        val signal = ui.text("", 14, ui.palette.text)
        sheet.addView(signal, ui.full().apply { topMargin = ui.dp(8) })
        val details = ui.text("", 14, ui.palette.text, true)
        sheet.addView(details, ui.full().apply { topMargin = ui.dp(8) })
        val uid = store.profile.value?.uid
        val job = lifecycleScope.launch {
            val profile = withContext(Dispatchers.IO) { store.audioProfiles.get(track.id) }
            // Metadata can arrive after this sheet opens, especially for streams
            // and after changing the quality while the same track is selected.
            while (store.profile.value?.uid == uid && controller?.currentMediaItem?.mediaId == track.id) {
                val report = store.files.formatReport(track.id, controller)
                val info = report?.label
                val decoded = controller?.decoderInfo(track.id)
                val title = info ?: decoded?.let { "$it · данные декодера" } ?: "Формат не определён"
                if (source.text != title) source.text = title
                val signalLabel = listOfNotNull(
                    store.files.playingSource(track.id)?.let { "Запись · $it" },
                    currentMusicRoute(),
                    report?.evidence?.takeIf { it.isNotBlank() },
                    store.trafficLimit?.let { "Лимит для сети · $it кбит/с" },
                    decoded?.takeIf { info != null }?.let { "Декодер · $it" },
                    spectrumPcmLabel(spectrum.measuredFormat),
                    if (spectrum.buffered) "Спектр по буферу PCM · возможен сдвиг во времени" else null
                ).joinToString("\n")
                if (signal.text != signalLabel) signal.text = signalLabel
                signal.visibility = if (signalLabel.isEmpty()) View.GONE else View.VISIBLE
                val original = uid != null && store.files.playingLyricsRecording(uid, track.id)?.edition == AudioEdition.ORIGINAL
                val stats = analysisLabel(track,profile,original)
                if (details.text != stats) details.text = stats
                details.visibility = if (stats.isEmpty()) View.GONE else View.VISIBLE
                delay(750L)
            }
            dlg.dismiss()
        }
        dlg.setOnDismissListener { job.cancel() }
    }
    sheet.addView(ui.text("Спектр измеряется по сигналу в плеере. Параметры исходной записи и выхода устройства могут отличаться.",13,ui.palette.muted).apply {
        setPadding(0,ui.dp(10),0,ui.dp(16))
    })
    sheet.addView(ui.button("Готово",true){dlg.dismiss()},ui.full())
    dlg.show()
    dlg.window?.setLayout(minOf(resources.displayMetrics.widthPixels,ui.dp(530)),-2)
}

internal fun MainActivity.showDownloadAudit() {
    val uid=store.profile.value?.uid ?: return
    var task: Job?=null
    var typing: Job?=null
    val panel=ToolPanel(this,"Мои FLAC") { task?.cancel(); typing?.cancel() }
    val progress=panel.note("Проверяю форматы скачанных записей на устройстве…")
    panel.show()
    task=action(onError={ progress.text=it }) {
        val all=store.files.inspectDownloads()
        if (!panel.sheet.isShowing || store.profile.value?.uid != uid) return@action
        if (all.isEmpty()) {
            progress.text="В ASIS пока нет скачанных песен. Скачайте музыку для офлайн-прослушивания и вернитесь сюда."
            return@action
        }
        val flac=all.filter { it.second?.flac == true }
        progress.text="Подтверждено FLAC · "+flac.size+" из "+all.size+"\n"+
            all.groupingBy { it.second?.codec ?: "Не определено" }.eachCount().entries.joinToString("     ") { it.key+" "+it.value }
        val filter=ui.row()
        panel.list.addView(filter,ui.full(44))
        val query=EditText(this).apply {
            hint="Название или исполнитель"
            setHintTextColor(ui.palette.muted)
            setTextColor(ui.palette.text)
            setSingleLine()
            textSize=15f
            setPadding(ui.dp(14),0,ui.dp(14),0)
            background=ui.shape(ui.palette.lifted,12)
        }
        panel.list.addView(query,ui.full(46).apply { topMargin=ui.dp(10) })
        val rows=ui.column()
        panel.list.addView(rows,ui.full())
        var only=true
        fun render() {
            val text=query.text.toString().trim()
            val items=(if (only) flac else all).filter { (it.first.artistText+" "+it.first.title).contains(text,true) }
            val tracks=items.map { it.first }
            filter.removeAllViews()
            listOf(true to "FLAC",false to "Все загрузки").forEach { (mode,label) ->
                filter.addView(ui.chip(label,only==mode){ only=mode;render() }.apply { setPadding(0,0,0,0) },
                    ui.weight().apply { height=ui.dp(40);marginEnd=ui.dp(4) })
            }
            rows.removeAllViews()
            if (items.isEmpty()) rows.addView(ui.text(if (text.isBlank()) "Загрузок в формате FLAC пока нет" else "Ничего не найдено",14,ui.palette.muted)
                .apply { setPadding(0,ui.dp(24),0,ui.dp(18)); gravity=Gravity.CENTER })
            fun page(offset:Int) {
                val end=minOf(offset+40,items.size)
                for (i in offset until end) {
                    val (track,details)=items[i]
                    rows.addView(ui.column().apply {
                        background=ui.touch()
                        setPadding(ui.dp(4),ui.dp(12),ui.dp(4),ui.dp(12))
                        addView(ui.line(track.title,16,bold=true))
                        addView(ui.line(track.artistText,13,ui.palette.muted))
                        addView(ui.text(details?.label ?: "Не определено",12,
                            if(details?.flac==true) ui.palette.accentText else ui.palette.muted))
                        setOnClickListener {
                            if(store.profile.value?.uid != uid) return@setOnClickListener
                            panel.sheet.dismiss()
                            if(only) playTracks(tracks,i,PlayContext("local-flac",name="Мои FLAC"),false)
                            else trackMenu(track)
                        }
                        setOnLongClickListener { trackMenu(track);true }
                    },ui.full())
                    rows.addView(ui.divider(),ui.full(1))
                }
                if (end<items.size) rows.addView(ui.button("Показать ещё") {
                    rows.removeViewAt(rows.childCount-1)
                    page(end)
                },ui.full())
            }
            page(0)
        }
        query.addTextChangedListener(object: TextWatcher {
            override fun onTextChanged(s:CharSequence?,start:Int,before:Int,count:Int) {}
            override fun beforeTextChanged(s:CharSequence?,start:Int,count:Int,after:Int) {}
            override fun afterTextChanged(s: Editable?) {
                typing?.cancel()
                typing=lifecycleScope.launch { delay(150);render() }
            }
        })
        render()
    }
}
