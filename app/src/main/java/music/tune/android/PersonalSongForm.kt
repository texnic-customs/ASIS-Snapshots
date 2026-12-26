package music.tune.android

import android.app.Dialog
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.BitmapFactory
import android.net.Uri
import android.text.InputFilter
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private fun Track.localCredit(lead: Card?) =
    (lead?.let { withLeadArtist(it) } ?: this).artists.joinToString("; ") { it.title }

internal class SongDraft(val uid: String, var artist: Card?) {
    var name = ""
    var credit = artist?.title.orEmpty()
    var text = ""
    var cover: ByteArray? = null
    var source: Uri? = null
    var sample: Track? = null
    var cloud = false

    fun prepared(): Track {
        val audio = sample ?: throw MusicError("Выберите аудиофайл")
        val title = name.trim().take(160)
        if (title.isBlank()) throw MusicError("Введите название")
        val performers = localArtists(credit.ifBlank { "Неизвестный исполнитель" }).toMutableList()
        artist?.takeIf { it.title == performers.first().title }?.let { performers[0] = it }
        return audio.copy(title = title, artists = performers,
            album = audio.album?.copy(subtitle = performers.first().title))
    }
}

// Survives a Fold resize and document picker without saving private lyrics into the activity bundle.
internal class SongDraftState : ViewModel() {
    var draft: SongDraft? = null
    var pickerDraft: SongDraft? = null
    var saving = false
    data class Saved(val draft: SongDraft, val track: Track?, val error: String?)
    val result = MutableStateFlow<Saved?>(null)
    fun save(store: MusicStore, source: SongDraft) {
        if (saving || draft !== source) return
        val track = source.prepared()
        val uri = source.source ?: throw MusicError("Выберите аудиофайл")
        saving = true
        viewModelScope.launch {
            result.value = try {
                val picked = source.artist?.takeIf { it == track.artists.firstOrNull() }
                val saved = store.personal.add(track, uri, source.uid, picked, source.cover, source.text)
                Saved(source, saved, null)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { Saved(source, null, (e as? MusicError)?.message ?: "Не удалось сохранить песню") }
            finally { saving = false }
        }
    }
}

internal class PersonalSongForm(private val host: MainActivity) {
    private val state by lazy { ViewModelProvider(host)[SongDraftState::class.java] }
    private val ui get() = host.ui
    private val store get() = host.store
    private var dialog: Dialog? = null
    private var refresh: (() -> Unit)? = null
    private var error: ((String) -> Unit)? = null
    private var busy = false
    private fun valid(draft: SongDraft) = state.draft === draft && store.profile.value?.uid == draft.uid

    private fun pick(block: suspend (SongDraft, Uri) -> Unit) =
        host.pickDocument { uri ->
            val draft = state.pickerDraft
            state.pickerDraft = null
            if (uri != null && draft != null && uri.scheme == "content" && valid(draft)) {
                work(draft) { block(draft, uri) }
            }
        }
    private val audio = pick { draft, uri ->
        val sample = withContext(Dispatchers.IO) { store.personal.preview(uri) }
        if (valid(draft)) {
            if (draft.name.isBlank() || draft.name == draft.sample?.title) draft.name = sample.title
            if (draft.credit.isBlank() || draft.credit == draft.artist?.title || draft.credit == draft.sample?.localCredit(draft.artist)) {
                draft.credit = sample.localCredit(draft.artist)
            }
            draft.sample = sample
            draft.source = uri
            draft.cloud = false
        }
    }
    private val picture = pick { draft, uri -> draft.cover = host.imageJpeg(uri) }
    private val document = pick { draft, uri -> draft.text = store.readLyricDocument(uri) }

    fun open(artist: Card? = null, sample: Track? = null, uri: Uri? = null) {
        if (state.saving || dialog?.isShowing == true) return
        val uid = store.profile.value?.uid ?: return
        val draft = SongDraft(uid, artist)
        if (sample != null) {
            draft.source = uri
            draft.sample = sample
            draft.name = sample.title
            draft.credit = sample.localCredit(artist)
        }
        state.draft = draft
        render(draft)
    }

    fun detach() {
        dialog?.setOnDismissListener(null)
        dialog?.dismiss()
        dialog = null
        refresh = null
        error = null
    }

    suspend fun observe() {
        state.draft?.let { if (valid(it) && dialog == null) render(it) }
        state.result.collect { saved ->
            if (saved == null) return@collect
            state.result.value = null
            if (!valid(saved.draft)) { detach(); state.draft = null; return@collect }
            if (saved.track != null) {
                detach()
                state.draft = null
                host.personalAdded(saved.track, saved.draft.cloud, saved.draft.uid)
            } else {
                refresh?.invoke()
                error?.invoke(saved.error.orEmpty())
            }
        }
    }

    private fun work(draft: SongDraft, block: suspend () -> Unit) {
        if (busy || state.saving || !valid(draft)) return
        busy = true
        error?.invoke("")
        refresh?.invoke()
        host.action(onError = { if (valid(draft)) error?.invoke(it) }) {
            try { block() } finally {
                busy = false
                if (valid(draft)) refresh?.invoke()
            }
        }
    }

    private fun render(draft: SongDraft) {
        val body = ui.column().apply { setPadding(ui.dp(20),ui.dp(16),ui.dp(20),ui.dp(24)) }
        val sheet = host.bottomSheet(body)
        dialog = sheet
        sheet.setOnDismissListener {
            if (dialog === sheet) {
                dialog = null
                if (!state.saving && state.draft === draft) state.draft = null
                refresh = null
                error = null
            }
        }
        fun field(hint: String, multi: Boolean = false) = EditText(host).apply {
            this.hint = hint
            typeface = ui.regular
            textSize = 16f
            setTextColor(ui.palette.text)
            setHintTextColor(ui.palette.muted)
            setSingleLine(!multi)
            if (multi) { minLines = 2; maxLines = 5; gravity = Gravity.TOP }
            filters = arrayOf(InputFilter.LengthFilter(if (multi) 80000 else 160))
            setPadding(ui.dp(14),ui.dp(12),ui.dp(14),ui.dp(12))
            background = ui.shape(ui.palette.lifted,12)
        }
        fun add(v: View, gap: Int = 10) { body.addView(v,ui.full().apply { topMargin = ui.dp(gap) }) }
        add(ui.row().apply {
            addView(ui.text("Добавить песню",21,bold=true),ui.weight())
            addView(ui.icon(Symbol.CLOSE, "Закрыть") { sheet.dismiss() })
        },0)
        val cover = ImageView(host).apply {
            background = ui.shape(ui.palette.lifted, 12)
            clipToOutline = true
            scaleType = ImageView.ScaleType.CENTER_CROP
            contentDescription = "Выбрать обложку"
            setOnClickListener { state.pickerDraft = draft; picture.launch(arrayOf("image/*")) }
        }
        val chooseImage = ui.button("Обложка") { state.pickerDraft = draft; picture.launch(arrayOf("image/*")) }
        val placeholder = IconView(host, Symbol.PHOTO, ui.palette.accentText).apply {
            iconSize = 34
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val chooseAudio = ui.button("Выбрать аудио") { state.pickerDraft = draft; audio.launch(arrayOf("audio/*")) }.apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        add(ui.row().apply {
            addView(android.widget.FrameLayout(host).apply {
                addView(cover, android.widget.FrameLayout.LayoutParams(-1,-1))
                addView(placeholder, android.widget.FrameLayout.LayoutParams(-1,-1))
            }, LinearLayout.LayoutParams(ui.dp(104),ui.dp(104)).apply { marginEnd = ui.dp(14) })
            addView(ui.column().apply {
                addView(chooseAudio, ui.full())
                addView(chooseImage, ui.full().apply { topMargin = ui.dp(8) })
            },ui.weight())
        })
        val fromAndroid = ui.button("Из медиатеки Android") {
            state.pickerDraft = draft
            audio.localAudio()
        }
        add(fromAndroid,8)
        val name = field("Название песни")
        val singer = field("Исполнители через точку с запятой")
        val words = field("Вставьте слова или выберите файл",true)
        val linked = ui.text("",13,ui.palette.accentText)
        val results = ui.column()
        val status = ui.text("",14,ui.palette.accentText)
        fun status(s: String) { status.text = s; status.visibility = if (s.isBlank()) View.GONE else View.VISIBLE }
        error = ::status
        fun updateArtist() {
            linked.text = if (draft.artist != null) "Привязано к исполнителю · " + draft.artist?.title
                else "Укажите гостей через точку с запятой. Поиск по первому имени"
            linked.setTextColor(if (draft.artist == null) ui.palette.muted else ui.palette.accentText)
        }
        name.doAfterTextChanged { draft.name = it.toString() }
        words.doAfterTextChanged { draft.text = it.toString() }
        singer.doAfterTextChanged {
            draft.credit = it.toString()
            if (draft.artist?.title != localArtists(draft.credit).first().title) draft.artist = null
            results.removeAllViews()
            updateArtist()
        }
        add(name,16)
        val find = ui.icon(Symbol.SEARCH,"Найти исполнителя") {
            val before = draft.credit
            val performers = localArtists(before)
            val query = performers.first().title
            if (query.isBlank()) { singer.requestFocus(); status("Сначала введите имя исполнителя"); return@icon }
            work(draft) {
                val cards = if (store.offline) store.personal.localCards(query)
                    else store.online { search(query,"artist",0) }.cards
                if (!valid(draft) || draft.credit != before) return@work
                results.removeAllViews()
                cards.filter { it.kind == Kind.ARTIST && it.id.isNotBlank() }.distinctBy { it.id }.take(6).forEach { artist ->
                    results.addView(ui.row().apply {
                        background = ui.touch()
                        addView(ui.art(artist.cover,100,circle=true), LinearLayout.LayoutParams(ui.dp(38),ui.dp(38)))
                        addView(ui.line(artist.title,15,bold=true).apply { setPadding(ui.dp(10),0,0,0) },ui.weight())
                        setOnClickListener {
                            draft.artist = artist
                            singer.setText((listOf(artist) + performers.drop(1)).joinToString("; ") { it.title })
                            results.removeAllViews()
                            updateArtist()
                        }
                    },ui.full(48))
                }
                if (results.childCount == 0) status("Совпадений нет. Песню можно сохранить с введённым именем")
            }
        }
        add(ui.row().apply { addView(singer,ui.weight()); addView(find) })
        add(linked,5)
        add(results,0)
        add(ui.text("Текст песни",16,bold=true),16)
        add(words,6)
        fun replaceWords(block: () -> Unit) {
            if (draft.text.isBlank()) block() else host.tuneConfirm("Заменить введённый текст?", "Заменить", action=block)
        }
        val chooseText = ui.button("TXT / LRC") {
            replaceWords { state.pickerDraft = draft; document.launch(arrayOf("text/*","application/x-subrip","application/octet-stream","application/x-lrc","audio/x-lrc")) }
        }
        val lookup = ui.button("Найти текст") {
            val query = personalTextQuery(draft.credit,draft.name)
            if (query == null) { status("Проверьте название и исполнителя"); return@button }
            if (store.offline) { status("Включён офлайн-режим"); return@button }
            host.choose("Отправить исполнителя и название",listOf("Найти и вставить из LRCLIB","Открыть поиск на Genius")) { pos ->
                if (!valid(draft)) return@choose
                if (pos == 1) host.browser(query.geniusPage())
                else replaceWords {
                    work(draft) {
                        val text = withContext(Dispatchers.IO) {
                            store.externalLyrics.personalDraft(query,draft.sample?.duration ?: 0L,draft.uid)
                        }
                        if (text.isNullOrBlank()) status("Точного совпадения нет. Можно открыть Genius или вставить текст")
                        else { privateLyrics(text); draft.text = text }
                    }
                }
            }
        }
        add(ui.row().apply {
            addView(chooseText,ui.weight().apply { marginEnd = ui.dp(8) })
            addView(lookup,ui.weight())
        })
        val cloud = CheckBox(host).apply {
            text = "Загрузить MP3 в Яндекс Музыку"
            typeface = ui.strong
            textSize = 15f
            setTextColor(ui.palette.text)
            buttonTintList = ColorStateList.valueOf(ui.palette.accentText)
            minHeight = ui.dp(48)
            setOnCheckedChangeListener { _, checked -> draft.cloud = checked }
        }
        add(cloud)
        add(ui.text("Без галочки песня хранится только на телефоне. Выбранные здесь обложка и текст остаются в ASIS.",13,ui.palette.muted),0)
        add(status)
        status("")
        val save = ui.button("Добавить",primary=true) {
            if (!valid(draft)) { sheet.dismiss(); host.toast("Аккаунт сменился"); return@button }
            try {
                state.save(store,draft)
                refresh?.invoke()
            } catch (e: MusicError) { status(e.message.orEmpty()) }
        }
        add(save,14)
        var lastPicture: ByteArray? = null
        refresh = {
            val ready = !busy && !state.saving
            sheet.setCancelable(!state.saving)
            listOf<View>(save,name,singer,words,chooseText,chooseAudio,chooseImage,lookup,cloud,cover,find,fromAndroid).forEach { it.isEnabled = ready }
            save.text = when { state.saving -> "Сохраняю…"; busy -> "Подготовка…"; else -> "Добавить" }
            chooseAudio.text = draft.sample?.let { "Аудио · " + timeLabel(it.duration) } ?: "Выбрать аудио"
            if (draft.cover !== lastPicture) {
                lastPicture = draft.cover
                draft.cover?.let { image ->
                    cover.setImageBitmap(BitmapFactory.decodeByteArray(image,0,image.size, BitmapFactory.Options().apply { inSampleSize=2 }))
                }
            }
            if (draft.cover == null) cover.setImageDrawable(null)
            placeholder.visibility = if (draft.cover == null) View.VISIBLE else View.GONE
            chooseImage.text = if (draft.cover == null) "Выбрать обложку" else "Сменить обложку"
            cloud.isChecked = draft.cloud
            fun sync(field: EditText, value: String) { if (field.text.toString() != value) field.setText(value) }
            sync(name,draft.name)
            sync(singer,draft.credit)
            sync(words,draft.text)
            updateArtist()
        }
        refresh?.invoke()
        sheet.show()
        sheet.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        sheet.window?.setLayout(-1,-2)
    }
}
