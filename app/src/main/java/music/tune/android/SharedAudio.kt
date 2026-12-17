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
    const val BASE="https://github.com/texnic-customs/ASIS-Library/releases/download/audio-1/"
    data class Entry(val album:String,val url:String,val pin:AudioPin,val duration:Long)
    data class Library(val version:Long,val tracks:Map<String,Entry>)
    @Volatile private var current=Library(0, emptyMap())
    private val started=AtomicBoolean()
    fun find(id:String)=current.tracks[id]
    fun pin(url:String):AudioPin? {
        if(!url.startsWith(BASE))return null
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
        repeat(rows.length()){i->
            val row=rows.getJSONObject(i)
            val id=row.getString("id")
            val album=row.getString("album")
            val hash=row.getString("hash")
            val ext=row.getString("ext")
            val bytes=row.getLong("bytes")
            val ms=row.getLong("ms")
            require(id.matches(Regex("[1-9][0-9]{0,9}")) && album.matches(Regex("[1-9][0-9]{0,8}")))
            require(ext in listOf("flac","mp3") && hash.matches(Regex("[a-f0-9]{64}")))
            require(bytes in 1024..67108864 && ms in 1000..43199999 && id !in tracks)
            tracks[id]=Entry(album,"$BASE$id-$hash.$ext",AudioPin(id,hash,bytes),ms)
        }
        return Library(obj.getLong("version"),tracks)
    }
    fun start(context:Context,offline:()->Boolean) {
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
