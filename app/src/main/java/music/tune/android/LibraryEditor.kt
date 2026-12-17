package music.tune.android

import android.app.AlertDialog
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.widget.*
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.*
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

internal fun MainActivity.showLibraryEditor(initial:Track?,query:String?=null,edition:String?=null,moment:Long=0){
    val uid=store.profile.value?.uid ?: return
    val grant=LocalGrants(store.preferences).envelope(uid) ?: return
    if(!ModerationAccess.current(store,uid,grant))return
    val closed=AtomicBoolean()
    var file:File?=null
    var playing:MediaPlayer?=null
    var busy=false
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
    val target=initial ?: currentTrack()?.takeIf{query==null}
    if(target==null || initial==null && query==null){
        val term=field("Название, артист или ID",query.orEmpty())
        fun search(){
            val q=term.text.toString().trim()
            if(!allowed()||busy||q.isBlank())return
            busy=true;status.text="Ищем…"
            lifecycleScope.launch{
                val items=runCatching { store.online {
                    if(q.toLongOrNull()!=null)tracks(listOf(q)).filter{it.id==q} else search(q,"track",0).tracks
                }}.getOrNull().orEmpty().filter{it.album?.id?.toLongOrNull()!=null && it.duration>0}
                busy=false
                if(!allowed())return@launch
                val list=items.filter{edition==null||edition=="0"||q!=query||it.album?.id==edition}
                if(list.isEmpty()){say("Издание не найдено. Проверьте запрос и сеть.");return@launch}
                if(list.size==1){panel.sheet.dismiss();showLibraryEditor(list.first(),moment=moment);return@launch}
                status.text="Выберите издание"
                AlertDialog.Builder(this@showLibraryEditor).setItems(list.map { "${it.artistText} · ${it.title}\n${it.album?.title} · #${it.id}" }.toTypedArray()){_,n->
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
    val album=target.album?.id
    if(album?.toLongOrNull()==null || target.id.toLongOrNull()==null || target.duration<=0){
        say("Нужен трек с ID альбома и длительностью.");panel.show();return
    }
    val title=(target.artistText+" · "+target.title).take(240)
    panel.section(title)
    panel.note("ID ${target.id} · альбом $album · ${target.duration} мс")
    val stamp=field("Момент, секунды",(moment.coerceIn(0L,target.duration)/1000.0).toString())
    fun pos()=((stamp.text.toString().replace(',','.').toDoubleOrNull()?:0.0)*1000).toLong().coerceIn(0L,target.duration)
    val metadata=panel.note("Выберите MP3 или FLAC до 48 МБ. Файл вместе с его тегами станет общедоступным.")
    val agree=CheckBox(this).apply{ text="Проверил запись и имею право на распространение";setTextColor(ui.palette.text) }
    panel.row("Выбрать файл",icon=Symbol.FILE){
        if(!allowed()||busy)return@row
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
                    else say("Сравните звучание и текст перед публикацией.")
                }
            }
        }
        libraryFile.launch(arrayOf("audio/*","application/octet-stream"))
    }
    panel.row("Слушать текущую запись","С выбранной отметки в плеере ASIS"){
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
        busy=true;stop();say("Подключаемся…")
        lifecycleScope.launch{
            try{
                val result=withContext(Dispatchers.IO){
                    val session=ModerationApi.open(store,uid,grant,true){!closed.get()}
                    try{session.library(action,params,audio){n->status.post{status.text=if(n==100)"Сверяем файл с GitHub…" else "Загрузка $n%"}}}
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
                    status.text="Каталог · версия $revision"
                }else{
                    revision=result.getLong("version")
                    agree.isChecked=false
                    say(if(result.optBoolean("duplicate"))"Этот файл уже опубликован" else "Готово · каталог $revision. Обновите историю.")
                }
            }catch(e:Exception){
                if(allowed())say((e as? ModerationFailure)?.message ?: "Сервер не ответил. Проверьте историю перед повтором.")
            }finally{busy=false;if(closed.get())file?.delete()}
        }
    }
    fun confirm(add:Boolean){
        if(busy||!allowed())return
        if(revision<1)return say("Обновите историю замен")
        if(add&&(file==null||!agree.isChecked||kotlin.math.abs(duration-target.duration)>2500))return say("Проверьте файл, длительность и разрешение")
        AlertDialog.Builder(this).setTitle(if(add)"Опубликовать для всех?" else "Вернуть предыдущую запись?")
            .setMessage("$title · #${target.id}").setNegativeButton("Отмена",null)
            .setPositiveButton("Подтвердить"){_,_->request(if(add)"upload" else "revoke")}.show()
    }
    panel.row("Опубликовать для всех"){confirm(true)}
    panel.row("Отозвать замену"){confirm(false)}
    panel.row("Обновить историю замен"){request("history")}
    panel.list.addView(history,ui.full())
    panel.show();request("history")
}
