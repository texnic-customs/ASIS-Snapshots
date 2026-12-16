package music.tune.android

import android.net.Uri
import android.provider.DocumentsContract
import android.media.MediaExtractor
import android.media.MediaFormat
import android.content.ContentResolver
import kotlinx.coroutines.*
import java.io.File
import org.json.JSONObject

/** Only traverse descendants granted by the Android picker. No filesystem permission needed. */
internal suspend fun ContentResolver.songsUnder(tree:Uri):List<Uri> = withContext(Dispatchers.IO){
    val queue=ArrayDeque<String>()
    queue.add(DocumentsContract.getTreeDocumentId(tree))
    val found=ArrayList<Uri>()
    val seen=hashSetOf<String>()
    val keys=arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID,DocumentsContract.Document.COLUMN_MIME_TYPE,
        DocumentsContract.Document.COLUMN_DISPLAY_NAME)
    var checked=0
    while(queue.isNotEmpty() && found.size<=ImportLimits.batch){
        val id=queue.removeFirst()
        if(!seen.add(id))continue
        currentCoroutineContext().ensureActive()
        val parent=DocumentsContract.buildChildDocumentsUriUsingTree(tree,id)
        query(parent,keys,null,null,null)?.use { cursor ->
            while(found.size<=ImportLimits.batch && cursor.moveToNext()){
                if(++checked>50000)throw MusicError("Выберите папку поменьше")
                val child=cursor.getString(0)?:continue
                val type=cursor.getString(1).orEmpty()
                if(type==DocumentsContract.Document.MIME_TYPE_DIR) queue.addLast(child)
                else if(type.startsWith("audio/") || cursor.getString(2).orEmpty().substringAfterLast('.').lowercase()
                        in setOf("mp3","flac","m4a","aac","wav","opus","ogg")) {
                    found.add(DocumentsContract.buildDocumentUriUsingTree(tree,child))
                }
            }
        }
    }
    found
}

internal data class CopyQuality(val flac:Boolean,val bits:Int,val hz:Int,val kbps:Long) {
    companion object {
        val best=compareByDescending<CopyQuality>{it.flac}.thenByDescending{if(it.flac) it.bits else 0}
            .thenByDescending{if(it.flac)it.hz else 0}.thenByDescending{it.kbps}
    }
}
private fun File.quality(t:Track):CopyQuality? {
    val ex=MediaExtractor()
    return try{
        ex.setDataSource(absolutePath)
        val f=(0 until ex.trackCount).map{ex.getTrackFormat(it)}.firstOrNull{ it.getString(MediaFormat.KEY_MIME)?.startsWith("audio/")==true } ?: return null
        fun num(name:String)=runCatching{f.getInteger(name)}.getOrDefault(0)
        CopyQuality(f.getString(MediaFormat.KEY_MIME)=="audio/flac",num("bits-per-sample"),
            num(MediaFormat.KEY_SAMPLE_RATE),length()*8/t.duration.coerceAtLeast(1))
    }catch(_:Exception){null}finally{ex.release()}
}

internal fun bestPersonalCopies(rows:List<Pair<Track,CopyQuality>>):Map<String,String>{
    val hidden=linkedMapOf<String,String>()
    for((key,group) in rows.groupBy{it.first.personalKey()}){
        if(key.first.isBlank()||key.second.isBlank())continue
        val sorted=group.filter{it.first.duration>0}.sortedBy{it.first.duration}
        var index=0
        while(index<sorted.size){
            val start=index++
            while(index<sorted.size && sorted[index].first.duration-sorted[start].first.duration<=1500)index++
            if(index==start+1)continue
            val versions=sorted.subList(start,index)
            val chosen=versions.minWith(compareBy(CopyQuality.best){ it.second }).first.id
            for((track,_) in versions) if(track.id!=chosen) hidden[track.id]=chosen
        }
    }
    return hidden
}
internal fun MusicStore.savedCopies(uid:String)="personal-duplicates-"+digest(uid)
internal fun MusicStore.visiblePersonal(rows:List<Track>):List<Track>{
    val uid=profile.value?.uid?:return emptyList()
    val data=preferences.getString(savedCopies(uid),null)?:return rows
    val pairs=runCatching{ JSONObject(data) }.getOrNull()?:return rows
    val ids=rows.mapTo(hashSetOf()){it.id}
    return rows.filterNot{pairs.optString(it.id) in ids}
}

internal fun MainActivity.manageCopies() {
    val uid=store.profile.value?.uid ?: return
    val body=ui.column().apply{setPadding(ui.dp(24),ui.dp(16),ui.dp(24),ui.dp(28))}
    val dialog=bottomSheet(body)
    fun add(v:android.view.View) = body.addView(v,ui.full().apply{topMargin=ui.dp(12)})
    add(ui.row().apply{
        addView(ui.text("Дубли песен",21,bold=true),ui.weight())
        addView(ui.icon(Symbol.CLOSE,"Закрыть"){dialog.dismiss()})
    })
    add(ui.text("Сравним исполнителя, название и длительность личных записей. Сначала выберем FLAC, затем запись с более высоким битрейтом. Исходные файлы останутся на месте.",14,ui.palette.muted))
    val status=ui.text("Сверяем медиатеку…",15)
    add(status)
    if(store.preferences.contains(store.savedCopies(uid))) add(ui.button("Показать все версии"){
        if(store.profile.value?.uid==uid)store.preferences.edit().remove(store.savedCopies(uid)).apply()
        dialog.dismiss()
    })
    dialog.show()
    dialog.window?.setLayout(-1,-2)
    val job=action {
        val songs=store.personal.mine()
        val pairs=withContext(Dispatchers.IO){
            val candidates=songs.groupBy{it.personalKey()}.values.filter{it.size>1}.flatten()
            bestPersonalCopies(candidates.mapNotNull{t ->
                currentCoroutineContext().ensureActive()
                store.files.personalSource(uid,t.id)?.quality(t)?.let{t to it}
            })
        }
        if(store.profile.value?.uid!=uid||!dialog.isShowing)return@action
        val byId=songs.associateBy{it.id}
        val groups=pairs.values.distinct()
        status.text=if(pairs.isEmpty())"Совпадений нет" else "Групп совпадений · "+groups.size+
            "\n"+groups.take(8).mapNotNull{byId[it]}.joinToString("\n"){it.artistText+" · "+it.title}+
            if(groups.size>8)"\nЕщё "+(groups.size-8) else ""
        if(pairs.isNotEmpty())add(ui.button("Скрыть повторы · "+pairs.size,true){
            if(store.profile.value?.uid==uid)store.preferences.edit().putString(store.savedCopies(uid),JSONObject(pairs).toString()).apply()
            dialog.dismiss()
        })
    }
    dialog.setOnDismissListener{job.cancel()}
}
