package music.tune.android

import android.app.AlertDialog
import coil.load
import androidx.core.widget.doAfterTextChanged
import android.media.MediaMetadataRetriever
import android.widget.*
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.*
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

internal fun MainActivity.showLibraryEditor(initial:Track?,query:String?=null,edition:String?=null,moment:Long=0,
                                           pickAudio: Boolean = false, newFile:android.net.Uri?=null){
    if (pickAudio && (initial == null || !RecordingFinder.sharedTarget(initial, store.localRole()))) return
    val uid=store.profile.value?.uid ?: return
    val grant=LocalGrants(store.preferences).envelope(uid) ?: return
    if(!ModerationAccess.current(store,uid,grant))return
    val closed=AtomicBoolean()
    var file:File?=null
    var fileUri:android.net.Uri?=null
    var uploadedFile:File?=null
    var sample:WavePreview?=null
    var busy=false
    var publishing=false
    var revision=-1L
    var duration=0L
    fun stop(){ sample?.close();sample=null }
    val panel=ToolPanel(this,"Библиотека ASIS"){
        closed.set(true);stop();onLibraryFile=null
        if(!busy)file?.delete()
    }
    fun allowed()=!closed.get() && ModerationAccess.current(store,uid,grant)
    val status=panel.note("")
    fun say(s:String){ status.text=s;panel.scroll.smoothScrollTo(0,0) }
    fun field(h:String,v:String="")=EditText(this).apply{
        hint=h;setText(v);setTextColor(ui.palette.text);setHintTextColor(ui.palette.muted);setSingleLine()
        panel.list.addView(this,ui.full())
    }
    val target=(initial ?: currentTrack()?.takeIf{query==null})?.publicEdition()
    if(target==null || initial==null && query==null){
        panel.row("Добавить запись","Выберите MP3 или FLAC до 48 МБ. Проверьте данные перед публикацией.",Symbol.NOTE) {
            if(allowed())createSharedRecord()
        }
        panel.section("Изменить существующую запись")
        val term=field("Название, артист или ID",query.orEmpty())
        fun search(){
            val q=term.text.toString().trim()
            if(!allowed()||busy||q.isBlank())return
            busy=true;status.text="Ищем…"
            lifecycleScope.launch{
                val items=runCatching { store.online {
                    if(q.toLongOrNull()!=null)tracks(listOf(q)).filter{it.id==q} else search(q,"track",0).tracks
                }}.getOrNull().orEmpty().filter{it.id.matches(Regex("[1-9][0-9]{0,9}")) && it.duration>0}
                busy=false
                if(!allowed())return@launch
                val list=items.filter{edition==null||edition=="0"||q!=query||it.album?.id==edition}
                if(list.isEmpty()){say("Издание не найдено. Проверьте запрос и сеть.");return@launch}
                if(list.size==1){panel.sheet.dismiss();showLibraryEditor(list.first(),moment=moment);return@launch}
                status.text="Выберите издание"
                AlertDialog.Builder(this@showLibraryEditor).setItems(list.map { "${it.artistText} · ${it.title}\n${it.album?.title ?: "Без альбома"} · #${it.id}" }.toTypedArray()){_,n->
                    if(allowed()){panel.sheet.dismiss();showLibraryEditor(list[n],moment=moment)}
                }.show()
            }
        }
        panel.row("Найти трек"){ search() }
        target?.takeIf { RecordingFinder.sharedTarget(it,store.localRole()) }?.let{playingTrack->panel.row("Сейчас играет",playingTrack.artistText+" · "+playingTrack.title){
            if(allowed()){panel.sheet.dismiss();showLibraryEditor(playingTrack)}
        }}
        panel.show()
        if(query!=null)search()
        return
    }
    val creating=newFile!=null
    if(!RecordingFinder.sharedTarget(target,store.localRole())){
        say("Выберите трек из каталога с ID и длительностью.");panel.show();return
    }
    val title=(target.artistText+" · "+target.title).take(240)
    val catalog=SharedAudio.snapshot()
    val existingEntry=catalog.tracks[target.id]
    var album=target.album?.id?.ifBlank { null } ?: existingEntry?.album ?: "0"
    if (existingEntry != null && (creating || existingEntry.album != album)) {
        say("ID уже связан с другим изданием. Откройте нужную запись в каталоге.");panel.show();return
    }
    val original=LibraryCredits(existingEntry?.title?.takeIf{it.isNotBlank()} ?: target.title,
        existingEntry?.artists?.takeIf { it.isNotEmpty() } ?: target.artists,
        existingEntry?.disc ?: 0,existingEntry?.position ?: 0)
    var credits=original
    val editVersion=catalog.version
    panel.section(if(creating) "Новая запись" else "Заменить трек")
    if (!creating) panel.note("$title · #${target.id} · ${target.duration} мс")
    var release=existingEntry?.release?.takeIf { it.isNotBlank() } ?: target.album?.title.orEmpty()
    val releaseLabel=panel.note(if(album=="0") "Без альбома" else "$release · #$album")
    var art=SharedAudio.albumCover(album,existingEntry?.cover) ?: SharedAudio.albumCover(album,target.album?.cover) ?: SharedAudio.albumCover(album,target.cover)
    var picture:ByteArray?=null
    var keepCover=existingEntry?.cover?.let(SharedAudio::customCover)==true
    val thumb=ImageView(this).apply {
        scaleType=ImageView.ScaleType.CENTER_CROP
        contentDescription="Обложка для публикации"
        panel.list.addView(this,LinearLayout.LayoutParams(ui.dp(104),ui.dp(104)).apply {
            gravity=android.view.Gravity.CENTER_HORIZONTAL
        })
    }
    val artNote=panel.note("")
    fun previewArt() {
        val existing=existingEntry?.cover
        val data=picture ?: coverUrl(if (keepCover) existing else art ?: existing,300)
        thumb.visibility=if(data==null) android.view.View.GONE else android.view.View.VISIBLE
        thumb.load(data)
        artNote.text=when {
            picture!=null -> "Своя обложка · будет опубликована вместе с аудио"
            keepCover -> "Текущая обложка сохранится"
            art!=null -> "Обложка альбома"
            existing!=null -> "Обложка из библиотеки ASIS"
            else -> "Обложка не найдена. Выберите изображение."
        }
    }
    previewArt()
    val openedAlbum = album
    if(album!="0" && art==null && !keepCover) lifecycleScope.launch {
        val card=runCatching { store.online { libraryAlbum(openedAlbum) } }.getOrNull()
        if(allowed() && card!=null && !publishing && album==openedAlbum) {
            art=SharedAudio.albumCover(album,card.cover)
            release=card.title
            releaseLabel.text="${card.title} · #$album"
            previewArt()
        }
    }
    lateinit var stamp:EditText
    fun pos()=((stamp.text.toString().replace(',','.').toDoubleOrNull()?:0.0)*1000).toLong()
        .coerceIn(0L,if(creating) duration else target.duration)
    val metadata=panel.note("Выберите MP3 или FLAC до 48 МБ.")
    val agree=CheckBox(this).apply{ text="Имею право опубликовать выбранные материалы";setTextColor(ui.palette.text) }
    fun summary()=buildString {
        append(credits.song)
        credits.artists.forEach { append("\n"+it.title); if(it.id.isNotBlank())append(" · #"+it.id) }
        if(album!="0") {
            append("\nДиск "+credits.disc.takeIf { it>0 }.let { it ?: "авто" })
            append(" · № "+credits.position.takeIf { it>0 }.let { it ?: "авто" })
        }
    }
    val creditInfo=panel.note(summary())
    panel.row("Изменить название и исполнителей", if(album!="0") "Также можно указать диск и номер трека" else "",Symbol.EDIT) {
        if(!allowed() || busy)return@row
        editLibraryCredits(credits,album,{allowed() && !busy}) {
            credits=it
            agree.isChecked=false
            creditInfo.text=summary()
        }
    }
    if (creating) {
        panel.row("Изменить альбом", "Найти по названию, ссылке или ID. Можно оставить без альбома.", Symbol.LIBRARY) {
            if (allowed() && !busy) pickLibraryAlbum({ allowed() && !busy }) { card ->
                if (album != card?.id) credits=credits.copy(disc=0,position=0)
                album=card?.id ?: "0"
                release=card?.title.orEmpty()
                releaseLabel.text=card?.let { "$release · #$album" } ?: "Без альбома"
                art=SharedAudio.albumCover(album,card?.cover)
                agree.isChecked=false
                creditInfo.text=summary()
                previewArt()
            }
        }
    }
    lateinit var resetArt: LinearLayout
    panel.row("Выбрать обложку","С устройства · без данных камеры",icon=Symbol.FILE) {
        if(!allowed()||busy)return@row
        onLibraryFile={ uri ->
            if(allowed()&&!busy) {
                busy=true
                agree.isChecked=false
                lifecycleScope.launch {
                    val bytes=runCatching { imageJpeg(uri) }.getOrNull()
                    busy=false
                    if(!allowed()){if(closed.get())file?.delete();return@launch}
                    if(bytes==null || bytes.size !in 128..2097152) say("Не удалось подготовить обложку. Выберите другое фото.")
                    else { picture=bytes;resetArt.visibility=android.view.View.VISIBLE;previewArt() }
                }
            }
        }
        libraryFile.launch(arrayOf("image/*"))
    }
    resetArt=panel.row("Сбросить выбранное фото") {
        if(allowed()&&!busy) {
            picture=null
            keepCover=existingEntry?.cover?.let(SharedAudio::customCover)==true
            resetArt.visibility=android.view.View.GONE
            agree.isChecked=false
            previewArt()
        }
    }.apply { visibility=android.view.View.GONE }
    if (keepCover && art != null) panel.row("Вернуть обложку альбома") {
        if(allowed()&&!busy) { picture=null;keepCover=false;resetArt.visibility=android.view.View.VISIBLE;agree.isChecked=false;previewArt() }
    }
    fun chooseAudio(ready: () -> Unit, pending:android.net.Uri?=null) {
        if(!allowed()||busy)return
        onLibraryFile={uri->
            if(allowed()&&!busy){
                busy=true;stop();agree.isChecked=false;say("Проверяем аудиофайл…")
                lifecycleScope.launch{
                    val info=runCatching{withContext(Dispatchers.IO){
                        val f=File.createTempFile("asis-library-",".audio",cacheDir)
                        try{
                            requireNotNull(contentResolver.openInputStream(uri)).use { input->
                                f.outputStream().use{ output->
                                    val b=ByteArray(65536);var size=0
                                    while(true){
                                        val n=input.read(b);if(n<0)break
                                        size+=n;require(size<=48*1024*1024);output.write(b,0,n)
                                    }
                                }
                            }
                            val name=runCatching {
                                contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
                                    null,null,null)?.use { if(it.moveToFirst())it.getString(0) else null }
                            }.getOrNull()?.substringAfterLast('/')?.substringAfterLast('\\')?.take(160)
                            val r=MediaMetadataRetriever()
                            try{
                                r.setDataSource(f.path)
                                val ms=requireNotNull(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)).toLong()
                                val mime=r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE)
                                require(mime in setOf("audio/mpeg","audio/flac","audio/x-flac") && ms in 1000..43199999L)
                                Triple(f,ms,(name ?: "Новый файл")+" · "+if(mime=="audio/mpeg") "MP3" else "FLAC")
                            }finally{r.release()}
                        }catch(e:Exception){f.delete();throw e}
                    }}.getOrNull()
                    busy=false
                    if(!allowed()){info?.first?.delete();if(closed.get())file?.delete();return@launch}
                    if(info==null){say("Проверьте размер и формат файла (MP3 или FLAC до 48 МБ)."+
                        if(file!=null) " Прежний файл остался выбранным." else "");return@launch}
                    file?.delete()
                    file=info.first;duration=info.second;fileUri=uri
                    metadata.text="${info.third} · $duration мс · ${info.first.length()/1024} КБ"
                    if(!creating && kotlin.math.abs(duration-target.duration)>2500)say("Длительность отличается более чем на 2,5 с. Выберите то же издание.")
                    else {
                        say("Проверьте запись и выберите способ сохранения.")
                        if (!creating && revision < 1) ready()
                    }
                }
            }
        }
        if(pending==null) libraryFile.launch(arrayOf("audio/*","application/octet-stream"))
        else { val pick=onLibraryFile; onLibraryFile=null; pick?.invoke(pending) }
    }
    lateinit var checkRevision: () -> Unit
    panel.row(if(creating)"Выбрать другой файл" else "Выбрать новый файл",icon=Symbol.FILE) { chooseAudio(checkRevision) }
    val previewLabel=panel.note("До 15 секунд с выбранной отметки. Очередь останется на месте.")
    fun preview() = sample ?: WavePreview(this,uid) { id,loading ->
        previewLabel.text=when {
            id==null -> "До 15 секунд с выбранной отметки. Очередь останется на месте."
            loading -> "Загружаем фрагмент…"
            id=="preview-file" -> "Слушаем выбранный файл. Ещё одно нажатие остановит фрагмент."
            else -> "Слушаем текущую запись. Ещё одно нажатие остановит фрагмент."
        }
    }.also { sample=it }
    if (!creating && store.canPlay(target)) panel.row("Слушать текущую запись / остановить"){
        if (allowed()) preview().toggle(target,pos())
    }
    panel.row("Слушать файл / остановить"){
        if(!allowed())return@row
        val f=file ?: return@row say("Сначала выберите файл")
        preview().toggle(target.copy(duration=duration),pos(),f)
    }
    val more = ui.button("Дополнительно") {}
    panel.list.addView(more,ui.full())
    val firstExtra=panel.list.childCount
    panel.section("Слушать с")
    stamp = field("Секунды, например 72", (moment.coerceIn(0L, target.duration) / 1000.0).toString()).apply {
        inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
        contentDescription = "Слушать с, секунды"
    }
    panel.note("Укажите в секундах, с какого места проверить звук. Файл загрузится целиком.")
    panel.section("Текст песни")
    panel.note("Добавьте слова вместе с записью или сохраните их отдельно. Пустое поле оставит прежний текст.")
    val words = EditText(this).apply {
        isSaveEnabled = false
        importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        imeOptions = android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or
            android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
        inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or
            android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        gravity = android.view.Gravity.START or android.view.Gravity.TOP
        hint = "Введите слова или вставьте LRC"
        contentDescription = "Текст песни для всех слушателей"
        typeface = ui.regular
        textSize = 16f
        setTextColor(ui.palette.text)
        setHintTextColor(ui.palette.muted)
        setPadding(ui.dp(12), ui.dp(12), ui.dp(12), ui.dp(12))
        background = ui.shape(ui.palette.lifted, 12)
        isVerticalScrollBarEnabled = true
        setOnTouchListener { v, _ ->
            if (v.canScrollVertically(-1) || v.canScrollVertically(1)) v.parent.requestDisallowInterceptTouchEvent(true)
            false
        }
        doAfterTextChanged { agree.isChecked = false }
    }
    panel.list.addView(words, ui.full(132))
    var lyricBase: Long? = if (creating) 0L else null
    val lyricInfo = panel.note(if (creating) "Текст для новой записи" else "Сверяем общую редакцию текста…")
    fun inspectLyrics() {
        if (creating || !allowed()) return
        lifecycleScope.launch {
            val saved = withContext(Dispatchers.IO) { Community.revision(target) }
            if (!allowed() || publishing) return@launch
            // Don't silently advance the base while an admin is already editing.
            if (lyricBase == null || words.text.isBlank()) lyricBase = saved?.version
            lyricInfo.text = when {
                saved == null -> "Не удалось сверить редакцию. Откройте редактор текста для проверки."
                saved.version == 0L -> "Общего текста ещё нет"
                else -> "Общий текст · №" + saved.version + ". Откройте редактор для сравнения и восстановления."
            }
        }
    }
    if (!creating) {
        inspectLyrics()
        panel.row("Редактор текста и история") {
            if (!allowed() || busy) return@row
            stop()
            val incoming = words.text.toString().takeIf { it.isNotBlank() }
            openLyricEditor(target, fromPlayer = false, incoming = incoming,
                incomingBase = lyricBase.takeIf { incoming != null }) {
                refreshSharedTrack(target)
                if (allowed()) inspectLyrics()
            }
        }
    }
    panel.row("Вставить текст") {
        if (allowed() && !busy) clipboardLyrics()?.let { words.setText(it) }
    }
    panel.row("Файл LRC / TXT", icon = Symbol.FILE) {
        if (!allowed() || busy) return@row
        onLibraryFile = { uri ->
            if (allowed() && !busy) {
                busy = true
                words.isEnabled = false
                lifecycleScope.launch {
                    try {
                        val input = store.readLyricDocument(uri)
                        if (allowed()) words.setText(input)
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) {
                        if (allowed()) say("Проверьте текстовый файл. Нужен LRC или TXT в UTF-8.")
                    } finally {
                        busy = false
                        words.isEnabled = true
                        if (closed.get()) file?.delete()
                    }
                }
            }
        }
        libraryFile.launch(arrayOf("text/*", "application/octet-stream", "application/x-subrip"))
    }
    val lastExtra=panel.list.childCount
    fun advanced(expanded:Boolean) {
        more.text=if(expanded)"Свернуть дополнительные настройки" else "Дополнительно"
        more.isSelected=expanded
        for(i in firstExtra until lastExtra)panel.list.getChildAt(i).visibility=
            if(expanded) android.view.View.VISIBLE else android.view.View.GONE
    }
    advanced(moment>0)
    more.setOnClickListener { advanced(!more.isSelected) }
    panel.note("После подтверждения публикации запись и теги файла будут доступны всем.")
    panel.list.addView(agree,ui.full())
    val history=ui.text("",13,ui.palette.muted)
    lateinit var saveLyrics:LinearLayout
    fun request(action:String, lyrics: String? = null, replacePrivate: Boolean = false){
        if(!allowed()||busy)return
        val editing=action=="edit"
        val metadata=editing || action=="upload"
        if(metadata)credits.check(album)?.let { return say(it) }
        if(editing && existingEntry==null)return say("Запись не найдена в открытом каталоге")
        if(metadata && existingEntry!=null && (revision!=editVersion || SharedAudio.revision!=editVersion))
            return say("Каталог изменился. После обновления каталога откройте запись заново и проверьте сведения.")
        val params=mapOf("track" to target.id,"album" to album,"title" to (if(metadata)credits.title else title),
            "duration" to (if(editing)existingEntry!!.duration else if(creating) duration else target.duration).toString(),
            "version" to (if(editing)editVersion else revision).toString(),"rights" to "1")
        val audio=if(action=="upload")file else null
        val extra=buildMap {
            if(!editing) {
                put("ms",duration.toString())
                put("stamp",pos().toString())
            }
            if(metadata)putAll(credits.params(album,release,editing))
            if(audio!=null) {
                if(creating)put("create","1")
                if(picture==null && !keepCover)art?.let { put("cover",it) }
            }
        }
        busy=true;publishing=action!="history";stop();say("Подключаемся…")
        if (publishing) {
            words.isEnabled = false
            agree.isEnabled = false
        }
        var audioPublished = false
        lifecycleScope.launch{
            try{
                val original = if (replacePrivate) store.lyricDraft(target, uid) else null
                if (!allowed()) return@launch
                val result = if (action == "lyrics") null else withContext(Dispatchers.IO) {
                    val session=ModerationApi.open(store,uid,grant,true){!closed.get()}
                    try {
                        if(!allowed())return@withContext null
                        // Keep a new song local until the user actually confirms publication.
                        // Reading the revision for an upload must not block private saves.
                        val payload = if (creating && action=="upload" && revision < 1) {
                            val entries = session.library("history").getJSONArray("history")
                            val latest = entries.getJSONObject(0).getLong("version")
                            check(latest > 0)
                            if ((0 until entries.length()).any { entries.getJSONObject(it).getString("track")==target.id })
                                throw MusicError("Эта запись уже есть в истории. Проверьте её перед повторной публикацией.")
                            params + extra + ("version" to latest.toString())
                        } else params+extra
                        session.library(action,payload,audio,picture.takeIf { audio!=null }){n->
                            status.post { if (publishing && !audioPublished && allowed())
                                status.text=if(n==100)"Сверяем файл с GitHub…" else "Загрузка $n%" }
                        }
                    } finally { runCatching { session.end() } }
                }
                if (!allowed()) return@launch
                if (action == "upload" && result != null) {
                    revision = result.getLong("version")
                    audioPublished = true
                    uploadedFile = audio
                    if (creating && lyrics != null) saveLyrics.visibility=android.view.View.VISIBLE
                }
                if (lyrics != null) {
                    say("Сохраняем текст для всех…")
                    val lyricVersion = withContext(Dispatchers.IO) {
                        val session = ModerationApi.open(store, uid, grant, true) { !closed.get() }
                        try { session.publishLyrics(target, lyrics, rights = true, base = lyricBase) }
                        finally { runCatching { session.end() } }
                    }
                    if (!ModerationAccess.current(store, uid, grant)) return@launch
                    val adopted = store.adoptPublishedLyrics(target, uid, lyrics, original, lyricVersion)
                    if (!allowed()) return@launch
                    lyricBase = lyricVersion
                    lyricInfo.text = "Общий текст · №" + lyricVersion
                    agree.isChecked = false
                    words.setText("")
                    val message = if (audioPublished) "Запись и текст сохранены для всех · №$lyricVersion" else "Текст сохранён для всех · №$lyricVersion"
                    say(if (adopted) message else "$message Личная копия осталась на устройстве.")
                    refreshSharedTrack(target)
                    return@launch
                }
                checkNotNull(result)
                if(action=="history"){
                    val list=result.getJSONArray("history")
                    revision=list.getJSONObject(0).getLong("version")
                    val stats=result.optJSONObject("stats")
                    val summary=stats?.let(::libraryUsage).orEmpty()
                    history.text=summary+(0 until list.length()).map{list.getJSONObject(it)}.filter{it.getString("track")==target.id}.joinToString("\n"){
                        "#"+it.getLong("version")+" · "+it.getString("actor")+" · "+java.text.DateFormat.getDateTimeInstance().format(java.util.Date(it.getLong("at")*1000))+
                            when(it.getString("action")) {
                                "publish" -> " · публикация"
                                "edit" -> " · исправлены сведения"
                                else -> " · отзыв"
                            }
                    }.ifEmpty{"Нет замен среди последних 50 изменений"}
                    status.text=if (file == null) "Каталог · версия $revision"
                        else "Файл проверен. Послушайте его и проверьте данные."
                }else{
                    revision=result.getLong("version")
                    agree.isChecked=false
                    say(when {
                        editing -> "Сведения сохранены в каталоге $revision. Аудио, текст и обложка не изменились."
                        result.optBoolean("duplicate") -> "Этот файл уже опубликован"
                        action == "upload" -> "Запись опубликована. Каталог обновится у слушателей автоматически."
                        else -> "Замена отозвана. Каталог $revision."
                    })
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch(e:Exception) {
                if (allowed()) say(when {
                    audioPublished -> "Запись уже опубликована. Текст не подтверждён. Повторите «Сохранить только текст у всех»."
                    e is ModerationFailure || e is MusicError -> e.message ?: "Проверьте данные публикации."
                    else -> "Сервер не ответил. Проверьте историю перед повтором."
                })
            } finally {
                busy=false
                publishing=false
                words.isEnabled=true
                agree.isEnabled=true
                if(closed.get())file?.delete()
            }
        }
    }
    fun confirm(add:Boolean, textOnly:Boolean=false) {
        if (busy || !allowed()) return
        val onlyWords = add && textOnly
        if (add && !onlyWords && uploadedFile != null && (creating || uploadedFile == file))
            return say("Эта запись уже опубликована. Для изменений откройте её заново.")
        if (!creating && !onlyWords && revision < 1) return say("Обновите историю замен")
        if (add && !agree.isChecked) return say("Подтвердите право на публикацию")
        if(add && !onlyWords)credits.check(album)?.let { return say(it) }
        if (add && !onlyWords && (file == null || !creating && kotlin.math.abs(duration - target.duration) > 2500))
            return say("Проверьте файл и длительность")
        if (add && !onlyWords && album == "0" && picture == null && SharedAudio.find(target.id)?.cover == null)
            return say("Для трека без альбома выберите обложку")
        if (onlyWords && words.text.isBlank()) return say("Добавьте текст песни")
        val lyrics = try {
            if (add && words.text.isNotBlank()) SharedLyricDraft.payload(target, words.text.toString(), agree.isChecked)
                .getString("text") else null
        } catch (e: MusicError) {
            say(e.message ?: "Проверьте текст")
            return
        }
        val notice = when {
            !add -> ""
            onlyWords -> "\n\nБудет опубликован только текст. Аудио и обложка останутся прежними."
            lyrics != null -> "\n${artNote.text}\n\nТекст песни также увидят все слушатели ASIS."
            else -> "\n${artNote.text}"
        }
        val replacePrivate = lyrics != null && store.hasOwnLyrics(target)
        if (lyrics != null && lyricBase == null) {
            inspectLyrics()
            return say("Сверяем редакцию текста. Повторите после проверки.")
        }
        val replacement = if (replacePrivate) " Общий текст заменит вашу личную копию." else ""
        val audioNotice = if (add && !onlyWords) {
            val duplicate=credits.possibleDuplicate(target.id,SharedAudio.entries())
            "\n${metadata.text}\nЗапись и теги файла станут доступны всем слушателям ASIS."+
                if (duplicate!=null) "\n\nВозможный дубль · #$duplicate. Проверьте издание перед подтверждением." else ""
        } else ""
        AlertDialog.Builder(this).setTitle(when {
            !add -> "Вернуть предыдущую запись?"
            !creating && !onlyWords -> "Заменить трек для всех?"
            else -> "Опубликовать для всех?"
        })
            .setMessage((if(add && !onlyWords)summary() else title)+" · #${target.id}\n${releaseLabel.text}$notice$replacement$audioNotice")
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Подтвердить") { _, _ ->
                if (!allowed()) say("Нет доступа к публикации. Войдите в админку заново.")
                else if (!busy && (!add || agree.isChecked))
                    request(if (!add) "revoke" else if (onlyWords) "lyrics" else "upload", lyrics, replacePrivate)
            }.show()
    }
    panel.list.addView(ui.button(if (creating) "Загрузить в библиотеку ASIS" else "Заменить трек",primary=true) {
        confirm(true)
    },ui.full())
    if (creating) panel.row("Сохранить только у себя","Только на этом устройстве, без публикации", Symbol.NOTE) {
        if (busy || !allowed())return@row
        val uri=fileUri ?: return@row say("Сначала выберите аудиофайл")
        credits.check(album)?.let { return@row say(it) }
        val localLyrics=words.text.toString()
        val selected = credits.artists.singleOrNull()?.takeIf { it.id.isNotBlank() }
        val localAlbum = if (album=="0") null else Card(Kind.ALBUM,album,release,credits.by,cover=art)
        busy=true;stop();words.isEnabled=false;say("Сохраняем на устройстве…")
        lifecycleScope.launch {
            try {
                val local=withContext(Dispatchers.IO){ store.personal.preview(uri) }
                if(!allowed())return@launch
                val track=local.copy(title=credits.song,artists=credits.artists,album=localAlbum,cover=art)
                val saved=store.personal.add(track,uri,uid,selected,picture,localLyrics)
                if (allowed()) {
                    panel.sheet.dismiss()
                    personalAdded(saved,false,uid)
                }
            } catch (e:CancellationException) { throw e }
            catch (e:Exception) {
                if (allowed())say((e as? MusicError)?.message ?: "Не удалось сохранить файл. Проверьте доступ и повторите.")
            } finally {
                busy=false;words.isEnabled=true
                if (closed.get())file?.delete()
            }
        }
    }
    if(!creating && existingEntry!=null)panel.row("Изменить только сведения у всех","Без загрузки нового аудиофайла",Symbol.EDIT) {
        if(!allowed() || busy)return@row
        if(!agree.isChecked)return@row say("Подтвердите право на публикацию")
        if(credits==original)return@row say("Сначала измените название, исполнителей или порядок")
        credits.check(album)?.let { return@row say(it) }
        AlertDialog.Builder(this).setTitle("Изменить сведения у всех?")
            .setMessage(summary()+"\n"+releaseLabel.text+"\nАудио, обложка и текст останутся прежними.")
            .setNegativeButton("Отмена",null)
            .setPositiveButton("Подтвердить"){_,_->if(allowed() && agree.isChecked && !busy)request("edit")}.show()
    }
    saveLyrics=panel.row("Сохранить только текст у всех", "Аудио и обложка останутся прежними") {
        confirm(true, textOnly = true)
    }.apply { if(creating)visibility=android.view.View.GONE }
    if(!creating)panel.row("Отозвать замену"){confirm(false)}
    if(!creating)panel.row("Обновить историю замен"){request("history")}
    panel.list.addView(history,ui.full())
    checkRevision = { request("history") }
    panel.show()
    if (pickAudio || creating) chooseAudio(checkRevision,newFile) else checkRevision()
}

internal fun MainActivity.createSharedRecord(page:MusicPage?=null) {
    val uid=store.profile.value?.uid ?: return
    val grant=LocalGrants(store.preferences).envelope(uid) ?: return
    fun allowed()=ModerationAccess.current(store,uid,grant) && !isDestroyed && !isFinishing
    if(!allowed())return
    val album=page?.card
    val artist=page?.tracks?.firstOrNull()?.artists?.firstOrNull()
    onLibraryFile={ uri ->
        if(allowed()) lifecycleScope.launch {
            val sample=withContext(Dispatchers.IO) { runCatching { store.personal.preview(uri) }.getOrNull() }
            if(!allowed())return@launch
            if (sample==null || sample.duration !in 1000..43199999L) {
                toast("Не удалось прочитать аудио. Выберите MP3 или FLAC до 48 МБ.")
                return@launch
            }
            val id=(9700000000L+java.security.SecureRandom().nextInt(100000000)).toString()
            val track=sample.copy(id=id,album=album,cover=album?.cover,
                artists=artist?.let { listOf(it) } ?: sample.artists)
            showLibraryEditor(track,newFile=uri)
        }
    }
    libraryFile.launch(arrayOf("audio/*","application/octet-stream"))
}

private fun MainActivity.pickLibraryAlbum(active:()->Boolean, select:(Card?)->Unit) {
    val panel=ToolPanel(this,"Альбом")
    fun allowed()=panel.sheet.isShowing && active()
    val query=EditText(this).apply {
        hint="Альбом, ссылка или ID"
        setSingleLine()
        setTextColor(ui.palette.text)
        setHintTextColor(ui.palette.muted)
    }
    panel.list.addView(query,ui.full())
    val note=panel.note("")
    var busy=false
    panel.row("Найти альбом",icon=Symbol.SEARCH) {
        if(!allowed() || busy)return@row
        val q=query.text.toString().trim()
        if(q.isEmpty()){note.text="Введите запрос";return@row}
        val id=Regex("""(?:^|/album/)([1-9][0-9]{0,8})(?:[/?#]|$)""").find(q)?.groupValues?.get(1)
        busy=true
        note.text="Ищем…"
        lifecycleScope.launch {
            val result=runCatching { store.online {
                if(id!=null)listOfNotNull(libraryAlbum(id))
                else search(q,"album",0).cards
            } }.getOrNull().orEmpty().filter {
                it.kind==Kind.ALBUM && !it.isPodcast && it.id.matches(Regex("[1-9][0-9]{0,8}"))
            }
            busy=false
            if(!allowed())return@launch
            if(result.isEmpty()){note.text="Ничего не найдено. Проверьте запрос и подключение.";return@launch}
            note.text="Выберите издание"
            AlertDialog.Builder(this@pickLibraryAlbum).setItems(result.map{it.title+" · "+it.subtitle+" · #"+it.id}.toTypedArray()){_,n->
                if(allowed()){panel.sheet.dismiss();select(result[n])}
            }.show()
        }
    }
    panel.row("Без альбома"){if(allowed()){panel.sheet.dismiss();select(null)}}
    panel.show()
}
