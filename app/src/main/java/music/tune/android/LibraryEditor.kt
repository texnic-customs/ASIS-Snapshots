package music.tune.android

import android.app.AlertDialog
import coil.load
import androidx.core.widget.doAfterTextChanged
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.widget.*
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.*
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

internal fun MainActivity.showLibraryEditor(initial:Track?,query:String?=null,edition:String?=null,moment:Long=0,
                                           pickAudio: Boolean = false, newFile:android.net.Uri?=null, position:Int?=null){
    if (pickAudio && (initial == null || !RecordingFinder.sharedTarget(initial, store.localRole()))) return
    val uid=store.profile.value?.uid ?: return
    val grant=LocalGrants(store.preferences).envelope(uid) ?: return
    if(!ModerationAccess.current(store,uid,grant))return
    val closed=AtomicBoolean()
    var file:File?=null
    var playing:MediaPlayer?=null
    var busy=false
    var publishing=false
    var revision=-1L
    var duration=0L
    fun stop(){ playing?.release();playing=null }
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
    val target=(initial ?: currentTrack()?.takeIf{query==null})?.let {
        if (it.id==PersonalSongs.NOW) it.copy(id=PersonalSongs.SHARED_NOW) else it
    }
    if(target==null || initial==null && query==null){
        panel.row("Добавить запись","Новый трек с альбомом или без него",Symbol.NOTE) {
            if(allowed()){panel.sheet.dismiss();createSharedRecord()}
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
        target?.let{playingTrack->panel.row("Сейчас играет",playingTrack.artistText+" · "+playingTrack.title){
            if(allowed()){panel.sheet.dismiss();showLibraryEditor(playingTrack)}
        }}
        panel.show()
        if(query!=null)search()
        return
    }
    val creating=newFile!=null
    val album=target.album?.id?.takeIf { it.isNotBlank() } ?: "0"
    if((album!="0" && !album.matches(Regex("[1-9][0-9]{0,8}"))) ||
        !target.id.matches(Regex("[1-9][0-9]{0,9}")) || target.duration<=0){
        say("Выберите трек из каталога с ID и длительностью.");panel.show();return
    }
    val title=(target.artistText+" · "+target.title).take(240)
    panel.section(title)
    panel.note("ID ${target.id} · ${target.duration} мс")
    val releaseLabel=panel.note(if(album=="0") "Без альбома" else "${target.album?.title} · #$album")
    var release=target.album?.title.orEmpty()
    var art=SharedAudio.albumCover(album,target.album?.cover) ?: SharedAudio.albumCover(album,target.cover)
    var picture:ByteArray?=null
    val thumb=ImageView(this).apply {
        scaleType=ImageView.ScaleType.CENTER_CROP
        contentDescription="Обложка для публикации"
        panel.list.addView(this,LinearLayout.LayoutParams(ui.dp(104),ui.dp(104)).apply {
            gravity=android.view.Gravity.CENTER_HORIZONTAL
        })
    }
    val artNote=panel.note("")
    fun previewArt() {
        val existing=SharedAudio.find(target.id)?.cover
        val data=picture ?: coverUrl(art ?: existing,300)
        thumb.visibility=if(data==null) android.view.View.GONE else android.view.View.VISIBLE
        thumb.load(data)
        artNote.text=when {
            picture!=null -> "Своя обложка · будет опубликована вместе с аудио"
            art!=null -> "Обложка альбома"
            existing!=null -> "Обложка из библиотеки ASIS"
            else -> "Обложка не найдена. Выберите изображение."
        }
    }
    previewArt()
    if(album!="0" && art==null) lifecycleScope.launch {
        val card=runCatching { store.online { libraryAlbum(album) } }.getOrNull()
        if(allowed() && card!=null && !publishing) {
            art=SharedAudio.albumCover(album,card.cover)
            release=card.title
            releaseLabel.text="${card.title} · #$album"
            previewArt()
        }
    }
    panel.section("Слушать с")
    val stamp = field("Секунды, например 72", (moment.coerceIn(0L, target.duration) / 1000.0).toString()).apply {
        inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
        contentDescription = "Слушать с, секунды"
    }
    panel.note("Укажите секунды. Только для предпрослушивания. Трек загружается целиком.")
    fun pos()=((stamp.text.toString().replace(',','.').toDoubleOrNull()?:0.0)*1000).toLong().coerceIn(0L,target.duration)
    val metadata=panel.note("Выберите MP3 или FLAC до 48 МБ. Файл вместе с его тегами станет общедоступным.")
    val agree=CheckBox(this).apply{ text="Имею право опубликовать выбранные материалы";setTextColor(ui.palette.text) }
    panel.row("Выбрать обложку","С устройства · без данных камеры",icon=Symbol.FILE) {
        if(!allowed()||busy)return@row
        onLibraryFile={ uri ->
            if(allowed()&&!busy) {
                busy=true
                agree.isChecked=false
                lifecycleScope.launch {
                    val bytes=runCatching { imageJpeg(uri) }.getOrNull()
                    busy=false
                    if(!allowed())return@launch
                    if(bytes==null || bytes.size !in 128..2097152) say("Не удалось подготовить обложку. Выберите другое фото.")
                    else { picture=bytes; previewArt() }
                }
            }
        }
        libraryFile.launch(arrayOf("image/*"))
    }
    panel.row(if(album=="0") "Сбросить выбранное фото" else "Вернуть обложку альбома") {
        if(allowed()&&!busy) { picture=null;agree.isChecked=false;previewArt() }
    }
    fun chooseAudio(ready: () -> Unit, pending:android.net.Uri?=null) {
        if(!allowed()||busy)return
        onLibraryFile={uri->
            if(allowed()&&!busy){
                busy=true;stop();agree.isChecked=false;file?.delete();file=null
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
                            val r=MediaMetadataRetriever()
                            try{
                                r.setDataSource(f.path)
                                val ms=requireNotNull(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)).toLong()
                                val mime=r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE)
                                require(mime in setOf("audio/mpeg","audio/flac","audio/x-flac")&&ms>0)
                                Triple(f,ms,mime)
                            }finally{r.release()}
                        }catch(e:Exception){f.delete();throw e}
                    }}.getOrNull()
                    busy=false
                    if(!allowed()){info?.first?.delete();return@launch}
                    if(info==null){say("Не удалось прочитать файл. Проверьте размер и формат.");return@launch}
                    file=info.first;duration=info.second
                    metadata.text="${info.third} · $duration мс · ${info.first.length()} байт"
                    if(kotlin.math.abs(duration-target.duration)>2500)say("Длительность отличается более чем на 2,5 с. Выберите то же издание.")
                    else {
                        say("Проверьте запись и подтвердите публикацию в общей библиотеке.")
                        if (revision < 1) ready()
                    }
                }
            }
        }
        if(pending==null) libraryFile.launch(arrayOf("audio/*","application/octet-stream"))
        else { val pick=onLibraryFile; onLibraryFile=null; pick?.invoke(pending) }
    }
    lateinit var checkRevision: () -> Unit
    panel.row("Выбрать файл",icon=Symbol.FILE) { chooseAudio(checkRevision) }
    if (!creating && store.canPlay(target)) panel.row("Слушать текущую запись","С выбранной отметки в плеере ASIS"){
        stop()
        if(currentTrack()?.id==target.id)hqController()?.apply { seekTo(pos());play() }
        else {playTracks(listOf(target),0,PlayContext());say("После загрузки нажмите ещё раз для перехода к отметке.")}
    }
    panel.row("Слушать файл / остановить"){
        if(playing!=null){stop();return@row}
        val f=file ?: return@row say("Сначала выберите файл")
        hqController()?.pause()
        runCatching{
            playing=MediaPlayer().also { mp->
                mp.setOnPreparedListener{it.seekTo(pos().toInt());it.start()}
                mp.setOnCompletionListener{stop()}
                mp.setOnErrorListener{_,_,_->stop();true}
                mp.setDataSource(f.path);mp.prepareAsync()
            }
        }.onFailure { stop();say("Не удалось открыть файл") }
    }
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
    panel.list.addView(agree,ui.full())
    val history=ui.text("",13,ui.palette.muted)
    fun request(action:String, lyrics: String? = null, replacePrivate: Boolean = false){
        if(!allowed()||busy)return
        val params=mapOf("track" to target.id,"album" to album,"title" to title,"duration" to target.duration.toString(),
            "ms" to duration.toString(),"stamp" to pos().toString(),"version" to revision.toString(),"rights" to "1")
        val audio=if(action=="upload")file else null
        val extra=if(audio==null) emptyMap() else buildMap {
            if(creating)put("create","1")
            position?.let { put("position",it.toString()) }
            target.artists.firstOrNull()?.id?.takeIf{it.matches(Regex("[1-9][0-9]{0,9}"))}?.let { put("artistId",it) }
            put("artist",target.artistText.take(160))
            put("song",target.title.take(160))
            put("release",release.take(180))
            if(picture==null)art?.let { put("cover",it) }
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
                        session.library(action,params+extra,audio,picture.takeIf { audio!=null }){n->
                            status.post { if (publishing && !audioPublished && allowed())
                                status.text=if(n==100)"Сверяем файл с GitHub…" else "Загрузка $n%" }
                        }
                    } finally { runCatching { session.end() } }
                }
                if (!allowed()) return@launch
                if (action == "upload" && result != null) {
                    revision = result.getLong("version")
                    audioPublished = true
                }
                if (lyrics != null) {
                    say("Сохраняем текст для всех…")
                    withContext(Dispatchers.IO) {
                        val session = ModerationApi.open(store, uid, grant, true) { !closed.get() }
                        try { session.publishLyrics(target, lyrics, rights = true) }
                        finally { runCatching { session.end() } }
                    }
                    if (!ModerationAccess.current(store, uid, grant)) return@launch
                    val adopted = store.adoptPublishedLyrics(target, uid, lyrics, original)
                    if (!allowed()) return@launch
                    agree.isChecked = false
                    words.setText("")
                    val message = if (audioPublished) "Запись и текст сохранены для всех." else "Текст сохранён для всех."
                    say(if (adopted) message else "$message Личная копия осталась на устройстве.")
                    refreshSharedTrack(target)
                    return@launch
                }
                checkNotNull(result)
                if(action=="history"){
                    val list=result.getJSONArray("history")
                    revision=list.getJSONObject(0).getLong("version")
                    val stats=result.optJSONObject("stats")
                    val summary=if(stats==null) "" else buildString {
                        appendLine("Записей "+stats.optInt("tracks")+" · текстов "+stats.optInt("texts")+" · с метками "+stats.optInt("timed"))
                        val parts=stats.optJSONArray("parts")
                        for(i in 0 until (parts?.length()?:0)) {
                            val part=parts!!.getJSONObject(i)
                            appendLine("audio-"+part.optInt("part")+" · "+part.optInt("count")+" из 1000 · свободно "+part.optInt("free")+" · "+part.optLong("bytes")/1048576+" МБ")
                        }
                    }
                    history.text=summary+(0 until list.length()).map{list.getJSONObject(it)}.filter{it.getString("track")==target.id}.joinToString("\n"){
                        "#"+it.getLong("version")+" · "+it.getString("actor")+" · "+java.text.DateFormat.getDateTimeInstance().format(java.util.Date(it.getLong("at")*1000))+
                            if(it.getString("action")=="publish")" · публикация" else " · отзыв"
                    }.ifEmpty{"Нет замен среди последних 50 изменений"}
                    status.text=if (file == null) "Каталог · версия $revision"
                        else "Файл проверен. Подтвердите права на запись и нажмите «Опубликовать для всех»."
                }else{
                    revision=result.getLong("version")
                    agree.isChecked=false
                    say(when {
                        result.optBoolean("duplicate") -> "Этот файл уже опубликован"
                        action == "upload" -> "Опубликовано в ASIS-Library на GitHub. Каталог обновится у слушателей автоматически."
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
        val onlyWords = add && (textOnly || file == null && words.text.isNotBlank())
        if (!onlyWords && revision < 1) return say("Обновите историю замен")
        if (add && !agree.isChecked) return say("Подтвердите право на публикацию")
        if (add && !onlyWords && (file == null || kotlin.math.abs(duration - target.duration) > 2500))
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
        val replacement = if (replacePrivate) " Общий текст заменит вашу личную копию." else ""
        AlertDialog.Builder(this).setTitle(if (add) "Опубликовать для всех?" else "Вернуть предыдущую запись?")
            .setMessage("$title · #${target.id}\n${releaseLabel.text}$notice$replacement")
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Подтвердить") { _, _ ->
                if (!busy && allowed() && (!add || agree.isChecked))
                    request(if (!add) "revoke" else if (onlyWords) "lyrics" else "upload", lyrics, replacePrivate)
            }.show()
    }
    panel.row("Опубликовать для всех") { confirm(true) }
    if(!creating)panel.row("Сохранить только текст у всех", "Аудио и обложка останутся прежними") { confirm(true, textOnly = true) }
    if(!creating)panel.row("Отозвать замену"){confirm(false)}
    panel.row("Обновить историю замен"){request("history")}
    panel.list.addView(history,ui.full())
    checkRevision = { request("history") }
    panel.show()
    if (pickAudio || creating) chooseAudio(checkRevision,newFile) else checkRevision()
}

internal fun MainActivity.createSharedRecord(page:MusicPage?=null) {
    val uid=store.profile.value?.uid ?: return
    val grant=LocalGrants(store.preferences).envelope(uid) ?: return
    if(!ModerationAccess.current(store,uid,grant))return
    val panel=ToolPanel(this,"Добавить запись"){}
    var album=page?.card
    var artist=page?.tracks?.firstOrNull()?.artists?.firstOrNull()
    val note=panel.note("Новая запись в общей библиотеке. Публикацию вы подтвердите после прослушивания.")
    fun allowed()=panel.sheet.isShowing && ModerationAccess.current(store,uid,grant)
    fun field(hintText:String,v:String="")=EditText(this).apply{
        hint=hintText;setText(v);setTextColor(ui.palette.text);setHintTextColor(ui.palette.muted);setSingleLine()
        panel.list.addView(this,ui.full())
    }
    val title=field("Название песни")
    val name=field("Исполнитель",artist?.title.orEmpty())
    val albumText=field("Альбом, ссылка или ID",album?.title.orEmpty())
    val position=field("Номер в альбоме (по желанию)")
    val linked=panel.note("")
    fun update(){ linked.text=album?.let { it.title+" · #"+it.id+" · обложка альбома" } ?: "Без альбома · выберите свою обложку на следующем шаге" }
    update()
    fun find(kind:Kind) {
        val q=(if(kind==Kind.ARTIST)name.text else albumText.text).toString().trim()
        if(q.isEmpty()){note.text="Введите запрос";return}
        val id=Regex("""(?:^|/album/)([1-9][0-9]{0,8})(?:[/?#]|$)""").find(q)?.groupValues?.get(1)
        note.text="Ищем…"
        lifecycleScope.launch {
            val result=runCatching { store.online {
                if(kind==Kind.ALBUM&&id!=null)listOfNotNull(libraryAlbum(id))
                else search(q,if(kind==Kind.ARTIST)"artist" else "album",0).cards.filter{it.kind==kind && !it.isPodcast}
            } }.getOrNull().orEmpty()
            if(!allowed())return@launch
            if(result.isEmpty()){note.text="Ничего не найдено. Проверьте запрос и подключение.";return@launch}
            note.text="Выберите издание или исполнителя"
            AlertDialog.Builder(this@createSharedRecord).setItems(result.map{it.title+" · "+it.subtitle+" · #"+it.id}.toTypedArray()){_,n->
                if(allowed()){
                    val card=result[n]
                    if(kind==Kind.ARTIST){artist=card;name.setText(card.title)}
                    else {album=card;albumText.setText(card.title);update()}
                }
            }.show()
        }
    }
    panel.row("Найти исполнителя"){find(Kind.ARTIST)}
    panel.row("Выбрать альбом"){find(Kind.ALBUM)}
    panel.row("Без альбома"){album=null;albumText.setText("");position.setText("");update()}
    panel.row("Выбрать MP3 или FLAC","Проверить запись и открыть редактор",Symbol.FILE){
        val song=title.text.toString().trim()
        val by=name.text.toString().trim()
        val order=position.text.toString().trim()
        when{
            !allowed()->return@row
            song.isBlank()||by.isBlank()||song.length>160||by.length>160->{note.text="Укажите название и исполнителя, до 160 символов";return@row}
            albumText.text.toString().trim()!=album?.title.orEmpty().trim()->{note.text="Выберите найденный альбом или нажмите «Без альбома»";return@row}
            order.isNotBlank()&&(album==null || order.toIntOrNull() !in 1..999)->{note.text="Проверьте номер песни в альбоме";return@row}
        }
        val selected=album
        val performer=artist?.takeIf { it.title==by } ?: Card(Kind.ARTIST,"",by)
        onLibraryFile={uri->
            lifecycleScope.launch {
                val duration=withContext(Dispatchers.IO) { runCatching {
                    val r=MediaMetadataRetriever()
                    try { r.setDataSource(this@createSharedRecord,uri);r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() }
                    finally {r.release()}
                }.getOrNull() }
                if(!allowed())return@launch
                if(duration==null||duration !in 1000..43199999L){note.text="Не удалось прочитать длительность. Выберите другой файл.";return@launch}
                val id=(9700000000L+java.security.SecureRandom().nextInt(100000000)).toString()
                val track=Track(id,song,listOf(performer),selected?.cover,duration,selected,originalAvailable=false,alternate=true)
                panel.sheet.dismiss()
                showLibraryEditor(track,newFile=uri,position=order.toIntOrNull())
            }
        }
        libraryFile.launch(arrayOf("audio/*","application/octet-stream"))
    }
    panel.show()
}
