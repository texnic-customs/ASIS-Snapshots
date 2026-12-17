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
private fun MainActivity.clipboardLyrics(): String? {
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

internal fun MainActivity.openLyricEditor(track: Track, fromPlayer: Boolean, incoming: String? = null, applied: () -> Unit) {
    val uid = store.profile.value?.uid ?: return
    fun stillHere() = !isFinishing && !isDestroyed && store.profile.value?.uid == uid &&
        (!fromPlayer || currentTrack()?.id == track.id)
    if (!stillHere()) return
    val editing = store.hasOwnLyrics(track)
    val paste = if (incoming == null && !editing) clipboardLyrics() else null
    action {
        val original = store.lyricDraft(track, uid)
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
            setText(incoming ?: original ?: paste.orEmpty())
            setSelection(0)
        }
        val height = (resources.displayMetrics.heightPixels / resources.displayMetrics.density * .34f).toInt().coerceIn(112,300)
        content.addView(input,ui.full(height))
        val hint = if (incoming != null && original != null) "Сохранение заменит ваш текст этой песни. Отмена оставит прежний вариант."
            else "Проверьте текст. Он сохранится только на этом устройстве."
        val info = ui.text(hint,13,ui.palette.muted)
        content.addView(info,ui.full().apply { topMargin=ui.dp(8); bottomMargin=ui.dp(8) })
        val save = ui.button("Сохранить",true) {}
        val cancel = ui.button("Отмена") { dialog.dismiss() }
        val pasteAgain = ui.button("Вставить из буфера") {
            val value = clipboardLyrics() ?: return@button
            input.setText(value)
            input.setSelection(0)
        }
        content.addView(pasteAgain,ui.full())
        Community.form(track)?.let { url ->
            content.addView(ui.button("Предложить для всех") {
                val draft = input.text.toString()
                android.app.AlertDialog.Builder(this@openLyricEditor).setTitle("Открыть форму ASIS?")
                    .setMessage("Текст скопируется в буфер обмена. Вставьте его на странице проверки и подтвердите отправку. Личная копия сохраняется отдельно.")
                    .setPositiveButton("Копировать и открыть") { _,_ ->
                        if (stillHere()) {
                            getSystemService(android.content.ClipboardManager::class.java)?.setPrimaryClip(
                                android.content.ClipData.newPlainText("ASIS", draft))
                            browser(url)
                        }
                    }.setNegativeButton("Отмена",null).show()
            },ui.full())
        }
        content.addView(ui.row().apply {
            addView(cancel,ui.weight().apply { marginEnd=ui.dp(8) })
            addView(save,ui.weight())
        },ui.full().apply { topMargin=ui.dp(8) })
        fun enable(enabled: Boolean) {
            input.isEnabled = enabled
            pasteAgain.isEnabled = enabled
            cancel.isEnabled = enabled
            dialog.setCancelable(enabled)
            save.isEnabled = enabled && input.text.isNotBlank() && input.length() <= 80_000 && input.text.toString() != original
            save.alpha = if (save.isEnabled) 1f else .45f
        }
        input.doAfterTextChanged {
            info.text = if (input.length() > 80_000) "Сократите текст до 80 000 символов" else hint
            enable(true)
        }
        enable(true)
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
                    applied()
                    toast("Текст сохранён на телефоне")
                }
            }
        }
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        dialog.show()
        dialog.window?.setLayout(minOf(ui.dp(540),resources.displayMetrics.widthPixels),-2)
    }
}
