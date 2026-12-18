package music.tune.android

import android.content.Context
import android.util.AtomicFile
import org.json.JSONObject
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.concurrent.atomic.AtomicBoolean
import java.net.URL
import javax.net.ssl.HttpsURLConnection

internal object SharedAudio {
    const val PREFIX="https://github.com/texnic-customs/ASIS-Library/releases/download/audio-"
    const val BASE=PREFIX+"1/"
    private fun base(row:JSONObject,key:String):String {
        val n=if(row.isNull(key)) 1 else row.getInt(key)
        require(n in 1..999999)
        return "$PREFIX$n/"
    }
    data class Entry(val album:String,val url:String,val pin:AudioPin,val duration:Long,
                     val cover:String?=null,val artist:String="",val title:String="",val release:String="",val artistId:String="",val position:Int=0)
    data class Library(val version:Long,val tracks:Map<String,Entry>)
    @Volatile private var current=Library(0, emptyMap())
    private val started=AtomicBoolean()
    fun find(id:String)=current.tracks[id]
    fun entries() = current.tracks
    val revision get() = current.version
    private val art = Regex("""(?:music-avatars\.music\.yandex\.net|avatars\.yandex\.net)/get-music-content/[0-9]+/[a-zA-Z0-9_-]+\.a\.([1-9][0-9]{0,8})-[0-9]+/%%""")
    fun albumCover(album:String, source:String?):String? {
        val path=source?.removePrefix("https://")?.removePrefix("//") ?: return null
        return path.takeIf { art.matchEntire(it)?.groupValues?.get(1)==album }
    }
    fun customCover(url:String) = url.startsWith(PREFIX) &&
        url.removePrefix(PREFIX).matches(Regex("""[1-9][0-9]{0,5}/cover-[a-f0-9]{64}\.jpg"""))
    fun artwork(row:JSONObject,album:String):String? {
        val hash=row.optString("picture")
        return if(hash.matches(Regex("[a-f0-9]{64}"))) base(row,"picturePart")+"cover-"+hash+".jpg"
            else albumCover(album,row.optString("cover"))
    }
    fun pin(url:String):AudioPin? {
        if(!url.startsWith(PREFIX))return null
        return find(url.substringAfterLast('/').substringBefore('-'))?.takeIf{it.url==url}?.pin
    }
    fun parse(input:String,publicKey:ByteArray):Library {
        require(input.length<2000000)
        val outer=JSONObject(input)
        val raw=outer.getString("body")
        val hex=outer.getString("sig")
        require(hex.matches(Regex("[a-f0-9]{128}")))
        fun part(s:String):ByteArray {
            val b=BigInteger(s,16).toByteArray()
            return byteArrayOf(2,b.size.toByte())+b
        }
        val ints=part(hex.take(64))+part(hex.takeLast(64))
        val signature=Signature.getInstance("SHA256withECDSA")
        signature.initVerify(KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(publicKey)))
        signature.update(raw.toByteArray())
        require(signature.verify(byteArrayOf(48,ints.size.toByte())+ints))
        val obj=JSONObject(raw)
        val rows=obj.getJSONArray("tracks")
        val tracks=mutableMapOf<String,Entry>()
        val singles=obj.optJSONArray("singles") ?: org.json.JSONArray()
        repeat(rows.length()+singles.length()){i->
            val standalone=i>=rows.length()
            val row=if(standalone) singles.getJSONObject(i-rows.length()) else rows.getJSONObject(i)
            val id=row.getString("id")
            val album=row.getString("album")
            val hash=row.getString("hash")
            val ext=row.getString("ext")
            val bytes=row.getLong("bytes")
            val ms=row.getLong("ms")
            require(id.matches(Regex("[1-9][0-9]{0,9}")) && (if(standalone) album=="0" else album.matches(Regex("[1-9][0-9]{0,8}"))))
            require(ext in listOf("flac","mp3") && hash.matches(Regex("[a-f0-9]{64}")))
            require(bytes in 1024..67108864 && ms in 1000..43199999 && id !in tracks)
            val label=row.optString("title").take(240)
            val artist=row.optString("artist").ifBlank { label.substringBefore(" · ","") }.take(160)
            val title=row.optString("song").ifBlank { label.substringAfter(" · ","") }.take(160)
            tracks[id]=Entry(album,base(row,"part")+"$id-$hash.$ext",AudioPin(id,hash,bytes),ms,
                artwork(row,album),artist,title,row.optString("release").take(180),
                row.optString("artistId").takeIf{it.matches(Regex("[1-9][0-9]{0,9}"))}.orEmpty(),row.optInt("position").coerceIn(0,999))
        }
        return Library(obj.getLong("version"),tracks)
    }
    fun start(context:Context,onChange:()->Unit={},offline:()->Boolean) {
        if(!started.compareAndSet(false,true))return
        val app=context.applicationContext
        val key=app.assets.open("library210.pub").use { it.readBytes() }
        val file=AtomicFile(File(app.filesDir,"verified-library.json"))
        fun accept(data:ByteArray, persist:Boolean=false){
            val next=parse(String(data,Charsets.UTF_8),key)
            if(next.version<=current.version)return
            if(persist){
                val stream=file.startWrite()
                try{stream.write(data);file.finishWrite(stream)}catch(e:Exception){file.failWrite(stream);throw e}
            }
            current=next
            if(persist) onChange()
        }
        runCatching { accept(app.assets.open("asis-library.json").use {it.readBytes()}) }
        runCatching { accept(file.readFully()) }
        kotlin.concurrent.thread(name="ASIS catalogue",isDaemon=true) {
            while(!Thread.currentThread().isInterrupted) {
                if(!offline()) for(addr in listOf("https://asis-music.pages.dev/api/library","https://raw.githubusercontent.com/texnic-customs/ASIS-Library/main/index.json")) {
                    val ok=runCatching {
                        val conn=URL(addr).openConnection() as HttpsURLConnection
                        try{
                            conn.instanceFollowRedirects=false
                            conn.connectTimeout=5000;conn.readTimeout=7000
                            require(conn.responseCode==200)
                            val out=java.io.ByteArrayOutputStream()
                            conn.inputStream.use { stream ->
                                val buf=ByteArray(8192)
                                while(true){val n=stream.read(buf);if(n<0)break;require(out.size()+n<2000000);out.write(buf,0,n)}
                            }
                            accept(out.toByteArray(),true)
                        } finally {conn.disconnect()}
                    }.isSuccess
                    if(ok)break
                }
                Thread.sleep(60000)
            }
        }
    }
}

/** Supplement only the matching edition. Preserve official ordering and disc boundaries. */
internal fun MusicPage.withLibrarySongs(library:List<Track>):MusicPage {
    if (card.kind!=Kind.ALBUM || card.isPodcast) return this
    val candidates=library.filter { it.album?.id==card.id }.distinctBy { it.id }
    if(candidates.isEmpty())return this
    val known=tracks.mapTo(hashSetOf()) { it.id }
    val extra=candidates.filter { candidate ->
        candidate.id !in known && !(candidate.id==PersonalSongs.SHARED_NOW && PersonalSongs.NOW in known) &&
            tracks.none { it.artistText.equals(candidate.artistText,true) &&
                it.title.equals(candidate.title,true) }
    }
    val album=card.copy(trackCount=tracks.size+extra.size,cover=card.cover ?: candidates.firstNotNullOfOrNull { it.cover })
    val ordered=tracks.toMutableList()
    extra.sortedBy { SharedAudio.find(it.id)?.position?.takeIf { p->p>0 } ?: Int.MAX_VALUE }.forEach { t->
        val n=SharedAudio.find(t.id)?.position?:0
        if(n>0&&disks.size<=1)ordered.add((n-1).coerceAtMost(ordered.size),t) else ordered.add(t)
    }
    val updated=ordered.map { track ->
        val item=candidates.firstOrNull { it.id==track.id }
        if(item==null) track else track.copy(album=album,cover=track.cover ?: album.cover ?: item.cover)
    }
    val sizes=if(disks.isEmpty() || extra.isEmpty()) disks else disks.dropLast(1)+(disks.last()+extra.size)
    return copy(card=album,tracks=updated,disks=sizes)
}
