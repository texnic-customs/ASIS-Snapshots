package music.tune.android

import android.app.Dialog
import android.graphics.Rect
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.FrameLayout
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.text.InputType
import androidx.core.widget.doAfterTextChanged

internal fun MainActivity.tuneInput(
    title: String,
    value: String,
    hint: String,
    multiline: Boolean = false,
    positive: String = "Готово",
    dark: Boolean = false,
    confirm: (String) -> Unit
) {
    val style = if (dark) TuneUi(this) else ui
    val dialog = tuneDialog(style)
    val field = style.dialogField(value, hint, multiline)
    fun submit() {
        val text = field.text.toString().trim().takeIf(String::isNotEmpty) ?: return
        dialog.dismiss()
        confirm(text)
    }
    val body = style.dialogBody(title)
    body.addView(field, style.full().apply { setMargins(style.dp(18), style.dp(2), style.dp(18), style.dp(16)) })
    val done = style.dialogButton(positive, accent = true, click = ::submit)
    field.bindSubmit(done, ::submit)
    body.addView(style.dialogButtons(style.dialogButton("Отмена") { dialog.dismiss() }, done), style.full())
    dialog.showEditor(style, body, field)
}

internal fun MainActivity.tuneTrackEditor(track: Track, confirm: (String, String) -> Unit) {
    val style = ui
    val dialog = tuneDialog(style)
    val body = style.dialogBody("Редактировать трек")
    val title = style.dialogField(track.title, "Название").apply {
        id = View.generateViewId()
        imeOptions = EditorInfo.IME_ACTION_NEXT
    }
    val artist = style.dialogField(track.artistText, "Исполнитель").apply { id = View.generateViewId() }
    title.nextFocusForwardId = artist.id
    title.setOnEditorActionListener { _, id, _ ->
        if (id != EditorInfo.IME_ACTION_NEXT) false else { artist.requestFocus(); true }
    }
    listOf(title, artist).forEach {
        body.addView(it, style.full().apply { setMargins(style.dp(18), style.dp(2), style.dp(18), style.dp(12)) })
    }
    fun submit() {
        val name = title.text.toString().trim().takeIf(String::isNotEmpty) ?: return
        dialog.dismiss()
        confirm(name, artist.text.toString().trim())
    }
    val save = style.dialogButton("Сохранить", accent = true, click = ::submit)
    title.bindSubmit(save, ::submit, useImeDone = false)
    artist.setOnEditorActionListener { _, id, _ ->
        if (id != EditorInfo.IME_ACTION_DONE) false else { submit(); true }
    }
    body.addView(style.dialogButtons(style.dialogButton("Отмена") { dialog.dismiss() }, save), style.full())
    dialog.showEditor(style, body, title)
}

private fun TuneUi.dialogField(value: String, hint: String, multiline: Boolean = false) = EditText(context).apply {
        inputType = if (multiline) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                    else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        if (multiline) {
            minLines = 3
            maxLines = 6
            gravity = Gravity.TOP
        } else {
            setSingleLine()
            imeOptions = EditorInfo.IME_ACTION_DONE
        }
        background = shape(palette.background, 9)
        setTextColor(palette.text)
        setHintTextColor(palette.muted)
        highlightColor = AppAccents.tint(0x66)
        if (Build.VERSION.SDK_INT >= 29) {
            textCursorDrawable = shape(palette.accentText, 1).apply { setSize(dp(2), dp(18)) }
        }
        setPadding(dp(12), dp(10), dp(12), dp(10))
        textSize = 16f
        minimumHeight = dp(44)
        this.hint = hint
        setText(value)
        setSelection(value.length)
}

private fun EditText.bindSubmit(done: TextView, submit: () -> Unit, useImeDone: Boolean = true) {
    fun validate() {
        done.isEnabled = text.isNotBlank()
        done.alpha = if (done.isEnabled) 1f else .45f
    }
    doAfterTextChanged { validate() }
    validate()
    if (useImeDone) setOnEditorActionListener { _, action, _ ->
        if (action != EditorInfo.IME_ACTION_DONE) false else { submit(); true }
    }
}

private fun Dialog.showEditor(style: TuneUi, body: View, field: EditText) {
    @Suppress("DEPRECATION")
    window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
    setContentView(body)
    field.requestFocus()
    showSized(style)
}

internal fun MainActivity.tuneChoices(
    title: String,
    labels: List<String>,
    selected: Int,
    dark: Boolean,
    action: (Int) -> Unit
) {
    if (labels.isEmpty()) return
    val style = if (dark) TuneUi(this) else ui
    val dialog = tuneDialog(style)
    val body = style.dialogBody(title)
    val choices = style.column()
    val usable = Rect().also(window.decorView::getWindowVisibleDisplayFrame)
    val limit = minOf(style.dp(424), usable.height() * 54 / 100)
    labels.forEachIndexed { index, label ->
        if (index > 0) choices.addView(style.divider(), style.full(1).apply { marginStart = style.dp(16) })
        choices.addView(style.row().apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = style.dp(46)
            setPadding(style.dp(18), style.dp(8), style.dp(18), style.dp(8))
            val current = selected == index
            background = style.touch()
            isSelected = current
            isFocusable = true
            addView(style.text(label, 16, if (current) style.palette.accentText else style.palette.text), style.weight())
            if (current) addView(IconView(context, Symbol.CHECK, style.palette.accentText).apply { iconSize = 17 },
                LinearLayout.LayoutParams(style.dp(22), style.dp(22)))
            setOnClickListener { dialog.dismiss(); action(index) }
        }, style.full())
    }
    val height = if (labels.size > limit / style.dp(47)) limit else -2
    val scroller = ScrollView(this).apply {
        isVerticalScrollBarEnabled = false
        overScrollMode = View.OVER_SCROLL_NEVER
        addView(choices)
    }
    body.addView(scroller, LinearLayout.LayoutParams(-1, height))
    body.addView(style.dialogButtons(style.dialogButton(if (selected >= 0) "Отмена" else "Закрыть") { dialog.dismiss() }), style.full())
    dialog.setContentView(body)
    dialog.showSized(style)
    if (selected > 0) scroller.post {
        choices.getChildAt(selected * 2)?.let { current -> scroller.scrollTo(0, current.top - (scroller.height - current.height) / 2) }
    }
}

internal fun MainActivity.tuneConfirm(
    title: String, positive: String, message: String = "", negative: String = "Отмена",
    destructive: Boolean = false, action: () -> Unit
) {
    val dialog = tuneDialog(ui)
    val body = ui.dialogBody(title)
    if (message.isNotBlank()) body.addView(ui.text(message, 14, ui.palette.muted).apply {
        gravity = Gravity.CENTER
        setPadding(ui.dp(20), 0, ui.dp(20), ui.dp(18))
    }, ui.full())
    body.addView(ui.dialogButtons(ui.dialogButton(negative) { dialog.dismiss() },
        ui.dialogButton(positive, accent = true, destructive = destructive) { dialog.dismiss(); action() }), ui.full())
    dialog.setContentView(body)
    dialog.showSized(ui)
}

private fun MainActivity.tuneDialog(ui: TuneUi) = Dialog(this,
    if (ui.palette.light) android.R.style.Theme_Material_Light_Dialog else android.R.style.Theme_Material_Dialog
).apply {
    setOwnerActivity(this@tuneDialog)
    requestWindowFeature(Window.FEATURE_NO_TITLE)
    window?.apply {
        setBackgroundDrawableResource(android.R.color.transparent)
        addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        setDimAmount(.44f)
        setGravity(Gravity.CENTER)
    }
}

private fun Dialog.showSized(ui: TuneUi) {
    show()
    val width = minOf(ui.dp(345), ui.context.resources.displayMetrics.widthPixels - ui.dp(36))
    window?.setLayout(width, -2)
}

private fun TuneUi.dialogBody(title: String) = column().apply {
    background = shape(palette.panel, 22)
    clipToOutline = true
    addView(text(title, 17, bold = true).apply {
        gravity = Gravity.CENTER
        setPadding(dp(18), dp(20), dp(18), dp(16))
    }, full())
}

private fun TuneUi.dialogButton(label: String, accent: Boolean = false, destructive: Boolean = false, click: () -> Unit) =
    button(label, click = click).apply {
        textSize = 16f
        setTextColor(when {
            destructive -> if (palette.light) 0xffba2828.toInt() else 0xffff6a65.toInt()
            accent -> palette.accentText
            else -> palette.text
        })
        background = touch(radius = 0)
    }

private fun TuneUi.dialogButtons(vararg buttons: View) = column().apply {
    addView(divider(), full(1))
    addView(row().apply {
        buttons.forEachIndexed { index, button ->
            if (index > 0) addView(View(context).apply { setBackgroundColor(palette.line) },
                LinearLayout.LayoutParams(dp(1), -1))
            addView(button, LinearLayout.LayoutParams(0, -2, 1f))
        }
    }, full())
}


internal fun MainActivity.artistPicker(artists: List<Card>, dark: Boolean, select: (Card) -> Unit) {
    val style = if (dark) TuneUi(this) else ui
    val dialog = tuneDialog(style)
    val sheet = style.dialogBody("Исполнители")
    val rows = style.column()
    val missing = mutableMapOf<String, CoverView>()
    for (artist in artists) {
        val photo = style.art(artist.cover, 160, circle = true, backdrop = false)
        if (artist.cover.isNullOrBlank()) missing[artist.id] = photo
        val row = style.row().apply {
            isFocusable = true
            gravity = Gravity.CENTER_VERTICAL
            background = style.touch()
            setPadding(style.dp(18), style.dp(8), style.dp(16), style.dp(8))
            addView(FrameLayout(context).apply {
                background = style.shape(AppAccents.tint(0x24), 24)
                clipToOutline = true
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                addView(style.line(artistMonogram(artist.title), 15, style.palette.accentText, true).apply {
                    gravity = Gravity.CENTER
                }, FrameLayout.LayoutParams(-1, -1))
                addView(photo, FrameLayout.LayoutParams(-1, -1))
            }, LinearLayout.LayoutParams(style.dp(46), style.dp(46)))
            addView(style.text(artist.title, 16, bold = true).apply {
                typeface = style.display
                setPadding(style.dp(14), 0, style.dp(8), 0)
            }, style.weight())
            addView(IconView(context, Symbol.CHEVRON_RIGHT, style.palette.muted).apply { iconSize = 15 },
                LinearLayout.LayoutParams(style.dp(20), style.dp(20)))
            setOnClickListener { dialog.dismiss(); select(artist) }
        }
        rows.addView(row, style.full())
    }
    sheet.addView(ScrollView(this).apply {
        isVerticalScrollBarEnabled = false
        addView(rows)
    }, LinearLayout.LayoutParams(-1, -2, 1f))
    sheet.addView(style.dialogButtons(style.dialogButton("Закрыть") { dialog.dismiss() }), style.full())
    dialog.setContentView(sheet)
    dialog.showSized(style)
    if (missing.isEmpty()) return
    val job = action(onError = {}) {
        val cached = store.cachedArtistCovers(missing.keys.toList())
        for ((id, uri) in cached) missing.remove(id)?.bind(uri, 160)
        if (!store.offline) for (ids in missing.keys.chunked(4)) {
            val photos = store.loadMissingArtistCovers(ids)
            for ((id, uri) in photos) missing[id]?.bind(uri, 160)
        }
    }
    dialog.setOnDismissListener { job.cancel() }
}

internal fun MainActivity.reportTrack(track: Track, dark: Boolean, initial: String? = null) {
    val style = if (dark) TuneUi(this) else ui
    val dialog = tuneDialog(style)
    val uid = store.profile.value?.uid
    val drafts = androidx.lifecycle.ViewModelProvider(this)[ReportDrafts::class.java]
    drafts.useAccount(uid)
    val previous = drafts.get(uid,track)
    val current = if (currentTrack()?.id == track.id) controller?.currentPosition ?: 0L else 0L
    val sheet = style.dialogBody("Сообщить об ошибке")
    val form = style.column().apply { setPadding(style.dp(18), 0, style.dp(18), style.dp(12)) }
    val time = style.dialogField(previous?.moment ?: reportTimestamp(current), "м:с").apply {
        isSaveEnabled=false
        contentDescription = "Момент, минуты и секунды"
        inputType = android.text.InputType.TYPE_CLASS_DATETIME or android.text.InputType.TYPE_DATETIME_VARIATION_TIME
        filters = arrayOf(android.text.InputFilter.LengthFilter(7))
    }
    val note = style.dialogField(previous?.note.orEmpty(), "Подробности, если нужны", multiline = true).apply {
        isSaveEnabled = false
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        contentDescription = "Комментарий, необязательно"
        filters = arrayOf(android.text.InputFilter.LengthFilter(180))
        minLines = 2
        maxLines = 4
    }
    val reasons = TrackReport.problems
    val defaultReason = initial?.takeIf { it in reasons } ?: reasons.first()
    var reason = initial?.takeIf { it in reasons } ?: previous?.reason?.takeIf { it in reasons } ?: reasons.first()
    form.addView(style.text(track.shareCaption(), 16, bold = true), style.full())
    form.addView(style.space(12))
    form.addView(style.text("Момент в треке, мин:сек", 13, style.palette.muted))
    form.addView(style.space(5))
    form.addView(time, style.full())
    form.addView(style.space(10))
    form.addView(style.text("Тип ошибки", 13, style.palette.muted))
    val reasonButton = style.button("$reason  ▾") {}.apply {
        setOnClickListener {
            val label = this
            tuneChoices("Что случилось?", reasons, reasons.indexOf(reason), dark) {
                reason = reasons[it]
                label.text = "$reason  ▾"
            }
        }
    }
    form.addView(reasonButton, style.full())
    form.addView(style.space(10))
    form.addView(note, style.full())
    fun save() {
        if (store.profile.value?.uid!=uid) return
        val entry = ReportDrafts.Entry(time.text.toString(), reason, note.text.toString())
        val empty = entry.note.isBlank() && entry.moment==reportTimestamp(current) && reason==defaultReason
        drafts.set(uid,track,entry.takeUnless { empty })
    }
    if (previous != null) form.addView(style.button("Очистить черновик") {
        note.setText("")
        time.setText(reportTimestamp(current))
        reason = defaultReason
        reasonButton.text = "$reason  ▾"
        drafts.set(uid,track,null)
    },style.full())
    // Rotation or a browser handoff can precede onDismiss. Keep in-memory edits current.
    note.doAfterTextChanged { save() }
    time.doAfterTextChanged { save() }
    dialog.setOnDismissListener { save() }
    form.addView(style.space(10))
    form.addView(style.text("Заявка будет публичной. Не указывайте личные данные. На следующем экране можно проверить текст.", 13, style.palette.muted))
    sheet.addView(ScrollView(this).apply { addView(form) }, LinearLayout.LayoutParams(-1, -2, 1f))
    var reviewing = false
    val next = style.dialogButton("Далее", accent = true) {
        if (reviewing || store.profile.value?.uid!=uid) return@dialogButton
        val position = timestampMs(time.text.toString())
        if (position == null || (track.duration > 0 && position > track.duration)) {
            time.error = if (track.duration > 0) "Укажите время от 00:00 до " + reportTimestamp(track.duration)
                else "Укажите время в формате 00:43"
            time.requestFocus()
        } else {
            time.error = null
            val draft = TrackReport(track, position, reason, note.text.toString())
            save()
            reviewing=true
            previewReport(draft, style, { reviewing=false }) { dialog.dismiss() }
        }
    }
    sheet.addView(style.dialogButtons(style.dialogButton("Отмена") { dialog.dismiss() }, next), style.full())
    dialog.setContentView(sheet)
    @Suppress("DEPRECATION")
    dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
    dialog.showSized(style)
}

private fun MainActivity.previewReport(draft: TrackReport, style: TuneUi, dismissed: () -> Unit, finish: () -> Unit) {
    val uid=store.profile.value?.uid
    val dialog = tuneDialog(style)
    val sheet = style.dialogBody("Проверить заявку")
    val form = style.column().apply { setPadding(style.dp(18), 0, style.dp(18), style.dp(10)) }
    form.addView(style.text(draft.title, 15, bold = true))
    form.addView(style.space(10))
    form.addView(style.text(draft.body.replace("    ", ""), 14, style.palette.muted))
    form.addView(style.space(14))
    val notice = if (draft.key != null) "ASIS проверит по ID трека и альбома, есть ли открытая заявка. " else ""
    form.addView(style.text(notice + "В браузере GitHub получит этот текст. Нужен вход в GitHub. Только вы решаете, публиковать ли заявку под своим именем.", 13, style.palette.muted))
    val status = style.text("", 14, style.palette.accentText).apply { visibility = View.GONE }
    form.addView(status)
    sheet.addView(ScrollView(this).apply { addView(form) }, LinearLayout.LayoutParams(-1, -2, 1f))
    var request: kotlinx.coroutines.Job? = null
    var opened=false
    fun open(url: String) {
        if (opened || !dialog.isShowing || store.profile.value?.uid!=uid) return
        opened=true
        dialog.dismiss()
        finish()
        browser(url)
    }
    val go = style.dialogButton("На GitHub", accent = true) {}
    go.setOnClickListener {
        if (draft.key == null) return@setOnClickListener open(draft.newIssueUrl())
        go.text = "Проверка…"
        go.isEnabled = false
        request = action(onError = {
            status.visibility = View.VISIBLE
            status.text = "\nНе удалось проверить повторы. Можно открыть черновик вручную."
            go.isEnabled = true
            go.text = "Черновик"
            go.setOnClickListener { open(draft.newIssueUrl()) }
        }) {
            val existing = findOpenReport(draft)
            if (existing == null) open(draft.newIssueUrl())
            else {
                status.visibility = View.VISIBLE
                status.text = "\nТакая заявка уже есть. Добавьте момент " + reportTimestamp(draft.timeMs) + " в комментарии."
                go.text = "К заявке"
                go.isEnabled = true
                go.setOnClickListener { open(existing) }
            }
        }
    }
    sheet.addView(style.dialogButtons(style.dialogButton("Назад") { dialog.dismiss() }, go), style.full())
    dialog.setOnDismissListener { request?.cancel();dismissed() }
    dialog.setContentView(sheet)
    dialog.showSized(style)
}
