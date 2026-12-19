package music.tune.android

import android.content.ClipboardManager
import android.content.Intent
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import androidx.core.widget.doAfterTextChanged
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// Only consume the explicit text payload. Never resolve a supplied URI or return a
// result that could replace selected text in the sending app.
internal fun Intent.lyricPayload(): String? = runCatching {
    val key = when (action) {
        Intent.ACTION_SEND -> Intent.EXTRA_TEXT
        Intent.ACTION_PROCESS_TEXT -> Intent.EXTRA_PROCESS_TEXT
        else -> return@runCatching null
    }
    if (type != "text/plain" || data != null || hasExtra(Intent.EXTRA_STREAM) ||
        (flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return@runCatching null
    val value = getCharSequenceExtra(key) ?: return@runCatching null
    if (value.length !in 1..80_000) return@runCatching null
    value.toString()
}.getOrNull()

private val lyricLink = Regex("""(?i)^(?:[a-z][a-z0-9+.-]*://|www\.|(?:[a-z0-9-]+\.)+[a-z]{2,}(?:[/?#]|$)|(?:data|intent|mailto|tel):)""")

internal fun plainLyricInput(text: String): String? {
    if (text.length !in 1..80_000 || text.any { it == '\ufffd' || it.isISOControl() && it !in "\r\n\t" }) return null
    val normalized = text.removePrefix("\ufeff").replace("\r\n", "\n").replace('\r', '\n').trim()
    var lines = 0
    var hasWords = false
    for (line in normalized.lineSequence()) {
        lines++
        if (line.length > 600 || lines > 800) return null
        if (!hasWords) hasWords = line.split(' ', '\t').any { word ->
            word.any(Char::isLetterOrDigit) && !lyricLink.containsMatchIn(word.trimStart('(', '[', '<', '«'))
        }
    }
    return normalized.takeIf { hasWords }
}

// Never coerce URIs or intents to text. Only read the clipboard after an explicit paste action.
internal fun MainActivity.clipboardLyrics(): String? {
    val clip = runCatching { getSystemService(ClipboardManager::class.java)?.primaryClip }.getOrNull()
    val value = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text
    if (value.isNullOrBlank()) {
        toast("В буфере нет текста. Можно ввести его вручную")
        return null
    }
    if (value.length > 80_000 || '\u0000' in value) {
        toast("Нужен обычный текст до 80 000 символов")
        return null
    }
    return plainLyricInput(value.toString()).also {
        if (it == null) toast("Выделите слова песни. До 800 строк, максимум 600 символов в строке")
    }
}

internal fun MainActivity.openLyricEditor(track: Track, fromPlayer: Boolean, incoming: String? = null,
                                         incomingBase: Long? = null, applied: () -> Unit) {
    val uid = store.profile.value?.uid ?: return
    fun stillHere() = !isFinishing && !isDestroyed && store.profile.value?.uid == uid &&
        (!fromPlayer || currentTrack()?.let {
            it.id == track.id && it.album?.id == track.album?.id && it.duration == track.duration
        } == true)
    if (!stillHere()) return
    action {
        var original = store.lyricDraft(track, uid)
        val admin = canPublishLyrics(track)
        val target = if (admin) SharedLyricDraft.publicTrack(track) else null
        val pending = if (admin) withContext(Dispatchers.IO) { LyricJournal.draft(store,uid,track) } else null
        val pendingText = pending?.optString("text")
        var base: Long? = incomingBase ?: pending?.optLong("baseVersion")?.takeIf { pending.has("baseVersion") }
        val recording = withContext(Dispatchers.IO) { store.files.lyricsRecording(uid, track.id, fromPlayer) }
        if (!stillHere()) return@action
        val content = ui.column().apply { setPadding(ui.dp(18),ui.dp(16),ui.dp(18),ui.dp(16)) }
        val dialog = bottomSheet(content)
        content.addView(ui.text(if (original == null) "Добавить текст" else "Изменить текст",22,bold=true))
        content.addView(ui.line(track.title+" · "+track.artistText,14,ui.palette.muted),
            ui.full().apply { topMargin=ui.dp(4); bottomMargin=ui.dp(12) })
        val input = EditText(this@openLyricEditor).apply {
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            gravity = Gravity.TOP or Gravity.START
            typeface = ui.regular
            textSize = 16f
            setTextColor(ui.palette.text)
            setHintTextColor(ui.palette.muted)
            setPadding(ui.dp(12),ui.dp(12),ui.dp(12),ui.dp(12))
            background = ui.shape(ui.palette.lifted,14)
            isVerticalScrollBarEnabled = true
            setOnTouchListener { v, _ ->
                if (v.canScrollVertically(-1) || v.canScrollVertically(1)) v.parent.requestDisallowInterceptTouchEvent(true)
                false
            }
            hint = "Введите слова или вставьте текст с метками LRC"
            contentDescription = "Текст песни"
            setText(incoming ?: pendingText ?: original.orEmpty())
            setSelection(0)
        }
        val height = (resources.displayMetrics.heightPixels / resources.displayMetrics.density * .34f).toInt().coerceIn(112,300)
        content.addView(input,ui.full(height))
        val review = admin && fromPlayer
        val hint = if (admin) "Для себя · Останется на этом устройстве. Сохраняя у всех, вы подтверждаете право на публикацию."
            else "Для себя · Только на этом устройстве."
        val info = ui.text(hint,13,ui.palette.muted)
        content.addView(info,ui.full().apply { topMargin=ui.dp(8); bottomMargin=ui.dp(8) })
        val save = ui.button(if (review) "Сохранить и проверить" else "Сохранить у себя", true) {}
        val cancel = ui.button("Отмена") { dialog.dismiss() }
        val pasteAgain = ui.button("Вставить из буфера") {
            val value = clipboardLyrics() ?: return@button
            input.setText(value)
            input.setSelection(0)
        }
        content.addView(pasteAgain,ui.full())
        val importFile = ui.button("Файл LRC / TXT") {
            onLibraryFile = { uri ->
                if (dialog.isShowing && stillHere()) action {
                    val text = store.readLyricDocument(uri)
                    if (dialog.isShowing && stillHere()) {
                        input.setText(text)
                        input.setSelection(0)
                    }
                }
            }
            libraryFile.launch(arrayOf("text/*", "application/octet-stream", "application/x-subrip"))
        }
        content.addView(importFile, ui.full().apply { topMargin = ui.dp(8) })
        val metadata = ui.text(if (pending != null) "Проверяем сохранение…" else "Сверяем общую версию…", 13, ui.palette.muted)
        if (fromPlayer) {
            var undo: Pair<String,Int>? = null
            val actions = ui.row()
            fun lineAction(label: String, delta: Long?, play: Boolean = false) {
                actions.addView(ui.button(label) {
                    if (!stillHere()) return@button
                    val value = input.text.toString()
                    val at = input.selectionStart.coerceIn(0, value.length)
                    val from = value.lastIndexOf('\n',at-1)+1
                    val until = value.indexOf('\n',at).let { if (it < 0) value.length else it }
                    val row = value.substring(from,until)
                    val lines = parseLyrics(row)
                    val time = lines.singleOrNull()?.position
                    if (play) {
                        if (time == null) toast("Поставьте метку в начале строки")
                        else controller?.apply { seekTo(time); play() }
                    } else {
                        val targetTime = if (delta == null) controller?.currentPosition else time?.plus(delta)
                        if (targetTime == null || targetTime !in 0L until track.duration || lines.size != 1 ||
                            lines.single().text.isBlank() || lines.single().words.isNotEmpty()) {
                            toast("Выберите одну строку без словесных меток")
                            return@button
                        }
                        undo = value to at
                        val stamp = java.lang.String.format(java.util.Locale.ROOT, "[%02d:%02d.%03d]",
                            targetTime / 60000, targetTime / 1000 % 60, targetTime % 1000)
                        input.text.replace(from,until,stamp + lines.single().text)
                        input.setSelection(from)
                    }
                },ui.weight())
            }
            lineAction("▶",null,true)
            lineAction("Метка",null)
            lineAction("-50", -50L)
            lineAction("+50", 50L)
            actions.addView(ui.button("↶") {
                undo?.let { input.setText(it.first); input.setSelection(it.second) }
                undo = null
            },ui.weight())
            content.addView(ui.text("Выберите строку · Сдвиг в мс",13,ui.palette.muted))
            content.addView(actions,ui.full())
        }
        var sending = false
        val publish = if (admin) ui.button("Сохранить у всех") {}.also {
            content.addView(it, ui.full().apply { topMargin = ui.dp(8) })
        } else null
        if (target != null) {
            content.addView(metadata,ui.full())
            val history = ui.button("Сравнить · История") {
                if (!stillHere() || !canPublishLyrics(track)) return@button
                val grant = LocalGrants(store.preferences).envelope(uid) ?: return@button
                action {
                    val items = withContext(Dispatchers.IO) {
                        val session = ModerationApi.open(store,uid,grant) { !store.offline }
                        try { session.lyricHistory(target) } finally { runCatching { session.end() } }
                    }
                    if (!stillHere() || !dialog.isShowing || items.isEmpty()) {
                        if (items.isEmpty()) toast("История пока пуста")
                        return@action
                    }
                    val latest = items.maxBy { it.version }
                    android.app.AlertDialog.Builder(this@openLyricEditor).setTitle("История текста")
                        .setItems(items.map { "Редакция №" + it.version }.toTypedArray()) { _, i ->
                            val old = items[i]
                            android.app.AlertDialog.Builder(this@openLyricEditor).setTitle("Редакция №" + old.version)
                                .setMessage("Выбранная версия\n" + old.raw + "\n\nВаш вариант\n" + input.text)
                                .setPositiveButton("В редактор") { _, _ ->
                                    if (stillHere() && !sending && dialog.isShowing) {
                                        base = latest.version
                                        input.setText(old.raw)
                                    }
                                }.setNegativeButton("Назад",null).show()
                        }.show()
                }
            }
            content.addView(history,ui.full())
        }
        content.addView(ui.row().apply {
            addView(cancel,ui.weight().apply { marginEnd=ui.dp(8) })
            addView(save,ui.weight())
        },ui.full().apply { topMargin=ui.dp(8) })
        fun enable(enabled: Boolean) {
            input.isEnabled = enabled || sending
            pasteAgain.isEnabled = enabled
            importFile.isEnabled = enabled
            publish?.apply {
                isEnabled = enabled && input.text.isNotBlank()
                alpha = if (isEnabled) 1f else .45f
            }
            cancel.isEnabled = enabled || sending
            dialog.setCancelable(enabled || sending)
            save.isEnabled = enabled && input.text.isNotBlank() && input.length() <= 80_000 && (input.text.toString() != original || review)
            save.alpha = if (save.isEnabled) 1f else .45f
        }
        input.doAfterTextChanged {
            if (sending) return@doAfterTextChanged
            info.text = if (input.length() > 80_000) "Сократите текст до 80 000 символов" else hint
            enable(true)
        }
        enable(true)
        if (store.offline) metadata.text = "Нет сети · личный текст доступен"
        if (target != null && !store.offline) action refresh@ {
            val fetched = withContext(Dispatchers.IO) {
                Community.revision(target)?.also { if (pending != null) LyricJournal.reconcile(store, uid, target, it) }
            }
            if (!stillHere() || sending || !dialog.isShowing) return@refresh
            val ready = fetched != null && fetched.version > 0
            val reconciled = ready && incoming == null && pendingText != null &&
                LyricJournal.confirmed(fetched, pendingText, base ?: 0L) != null
            if (base == null || reconciled) base = fetched?.version
            val status = when {
                fetched == null -> "Не удалось проверить"
                reconciled -> "Сохранено для всех · №" + fetched.version
                base != fetched.version -> "Версия изменилась · сравните в истории"
                pending != null -> "Не опубликовано · черновик"
                ready -> "ASIS · №" + fetched.version
                else -> "Общий текст не найден"
            }
            val time = android.text.format.DateFormat.getTimeFormat(this@openLyricEditor).format(java.util.Date())
            val scope = if (original != null) "Для себя · есть личный текст" else if (ready) "Для всех" else "Для себя"
            metadata.text = "$scope · $status · $time\n#${target.id} · альбом ${target.album?.id ?: "0"} · ${target.duration} мс"
            if (ready && original == null && incoming == null && (pending == null || reconciled)) {
                if (input.text.isEmpty()) input.setText(fetched!!.raw)
                publish?.text = "Готово · Для всех"
                info.text = "Для всех · «Готово» опубликует правку. Сохраните у себя для личной копии."
            }
        }
        publish?.setOnClickListener {
            if (base == null) {
                metadata.text = "Откройте редактор повторно для сверки версии. Можно сохранить у себя."
                return@setOnClickListener
            }
            if (!stillHere() || !canPublishLyrics(track)) {
                toast("Проверьте выбранный трек и доступ администратора")
                return@setOnClickListener
            }
            val submitted = input.text.toString()
            confirmSharedLyrics(track, submitted, original,
                active = { stillHere() && dialog.isShowing },
                busy = { sending = it; enable(!it) }, base = base, status = { info.text = it }) { version ->
                base = version
                if (!store.hasOwnLyrics(track)) original = null
                if (submitted == input.text.toString()) dialog.dismiss()
                else info.text = "Сохранено для всех · №$version. Остались новые правки."
                applied()
            }
        }
        save.setOnClickListener {
            if (!stillHere()) {
                dialog.dismiss()
                toast("Трек или аккаунт сменился. Текст не сохранён")
                return@setOnClickListener
            }
            val draft = input.text.toString()
            enable(false)
            action(onError = { message ->
                enable(true)
                info.text = message
                toast(message)
            }) saving@ {
                if (store.lyricDraft(track,uid) != original) throw MusicError("Текст изменился. Откройте его заново")
                if (!stillHere() || !dialog.isShowing) {
                    dialog.dismiss()
                    return@saving
                }
                store.savePrivateLyrics(track,uid,recording,draft)
                dialog.dismiss()
                if (stillHere()) {
                    if (review && canPublishLyrics(track)) previewLyricDraft(track, base)
                    applied()
                    toast(if (review) "Проверьте подсветку. Пока текст только у вас." else "Текст сохранён на устройстве")
                }
            }
        }
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        dialog.show()
        dialog.window?.setLayout(minOf(ui.dp(540),resources.displayMetrics.widthPixels),-2)
    }
}
