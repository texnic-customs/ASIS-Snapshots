package music.tune.android

import android.app.AlertDialog
import coil.load
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.widget.*
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.*
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

internal fun MainActivity.showLibraryEditor(initial:Track?,query:String?=null,edition:String?=null,moment:Long=0,
                                           pickAudio: Boolean = false){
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
    val stamp=field("Момент, секунды",(moment.coerceIn(0L,target.duration)/1000.0).toString())
    fun pos()=((stamp.text.toString().replace(',','.').toDoubleOrNull()?:0.0)*1000).toLong().coerceIn(0L,target.duration)
    val metadata=panel.note("Выберите MP3 или FLAC до 48 МБ. Файл вместе с его тегами станет общедоступным.")
    val agree=CheckBox(this).apply{ text="Проверил запись и имею право на распространение";setTextColor(ui.palette.text) }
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
    fun chooseAudio(ready: () -> Unit) {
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
        libraryFile.launch(arrayOf("audio/*","application/octet-stream"))
    }
    lateinit var checkRevision: () -> Unit
    panel.row("Выбрать файл",icon=Symbol.FILE) { chooseAudio(checkRevision) }
    if (store.canPlay(target)) panel.row("Слушать текущую запись","С выбранной отметки в плеере ASIS"){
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
    panel.list.addView(agree,ui.full())
    val history=ui.text("",13,ui.palette.muted)
    fun request(action:String){
        if(!allowed()||busy)return
        val params=mapOf("track" to target.id,"album" to album,"title" to title,"duration" to target.duration.toString(),
            "ms" to duration.toString(),"stamp" to pos().toString(),"version" to revision.toString(),"rights" to "1")
        val audio=if(action=="upload")file else null
        val extra=if(audio==null) emptyMap() else buildMap {
            put("artist",target.artistText.take(160))
            put("song",target.title.take(160))
            put("release",release.take(180))
            if(picture==null)art?.let { put("cover",it) }
        }
        busy=true;publishing=action!="history";stop();say("Подключаемся…")
        lifecycleScope.launch{
            try{
                val result=withContext(Dispatchers.IO){
                    val session=ModerationApi.open(store,uid,grant,true){!closed.get()}
                    try{session.library(action,params+extra,audio,picture.takeIf { audio!=null }){n->status.post{status.text=if(n==100)"Сверяем файл с GitHub…" else "Загрузка $n%"}}}
                    finally{runCatching {session.end()}}
                }
                if(!allowed())return@launch
                if(action=="history"){
                    val list=result.getJSONArray("history")
                    revision=list.getJSONObject(0).getLong("version")
                    history.text=(0 until list.length()).map{list.getJSONObject(it)}.filter{it.getString("track")==target.id}.joinToString("\n"){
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
            }catch(e:Exception){
                if(allowed())say((e as? ModerationFailure)?.message ?: "Сервер не ответил. Проверьте историю перед повтором.")
            }finally{busy=false;publishing=false;if(closed.get())file?.delete()}
        }
    }
    fun confirm(add:Boolean){
        if(busy||!allowed())return
        if(revision<1)return say("Обновите историю замен")
        if(add&&(file==null||!agree.isChecked||kotlin.math.abs(duration-target.duration)>2500))return say("Проверьте файл, длительность и разрешение")
        if(add && album=="0" && picture==null && SharedAudio.find(target.id)?.cover==null)
            return say("Для трека без альбома выберите обложку")
        AlertDialog.Builder(this).setTitle(if(add)"Опубликовать для всех?" else "Вернуть предыдущую запись?")
            .setMessage("$title · #${target.id}\n${releaseLabel.text}" + if(add) "\n${artNote.text}" else "").setNegativeButton("Отмена",null)
            .setPositiveButton("Подтвердить"){_,_->request(if(add)"upload" else "revoke")}.show()
    }
    panel.row("Опубликовать для всех"){confirm(true)}
    panel.row("Отозвать замену"){confirm(false)}
    panel.row("Обновить историю замен"){request("history")}
    panel.list.addView(history,ui.full())
    checkRevision = { request("history") }
    panel.show()
    if (pickAudio) chooseAudio(checkRevision) else checkRevision()
}
