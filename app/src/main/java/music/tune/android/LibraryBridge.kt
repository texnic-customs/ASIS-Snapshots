package music.tune.android

import android.graphics.BitmapFactory
import android.widget.EditText
import android.text.InputType
import android.view.View
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.*
import java.net.*
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.json.JSONObject

class LibraryBridgeProvider : FileProvider()

internal object BridgeWire {
    const val CHUNK = 262144
    const val IMAGE = 4194304
    fun key(code: String, uid: String, challenge: ByteArray, response: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").run {
            update("ASIS/bridge/1\u0000".toByteArray())
            update(code.toByteArray())
            update(uid.toByteArray())
            update(challenge)
            digest(response)
        }
    fun crypt(encrypt: Boolean, k: ByteArray, direction: Int, counter: Long, bytes: ByteArray): ByteArray {
        val iv = ByteBuffer.allocate(12).putInt(direction).putLong(counter).array()
        return Cipher.getInstance("AES/GCM/NoPadding").run {
            init(if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE, SecretKeySpec(k,"AES"), GCMParameterSpec(128,iv))
            doFinal(bytes)
        }
    }
    fun host(raw: String): InetAddress {
        val parts = raw.trim().split(".")
        require(parts.size == 4 && parts.all { it.length in 1..3 && it.all { c -> c in '0'..'9' } && it.toInt() in 0..255 })
        return InetAddress.getByAddress(parts.map { it.toInt().toByte() }.toByteArray()).also { require(it.isSiteLocalAddress) }
    }
    fun password(raw: String) = raw.uppercase(Locale.ROOT).replace(" ","").replace("-","").also {
        require(it.matches(Regex("[23456789ABCDEFGHJKLMNPQRSTUVWXYZ]{16}")))
    }
    // Only canonical LAN IPv4 literals and the fixed ASIS alphabet. No DNS, URLs or custom port.
    fun pairing(raw:String) = pairing(raw, "1")
    fun remotePairing(raw:String) = pairing(raw, "2")
    private fun pairing(raw:String, version:String):Pair<String,String>? {
        if(raw.length !in 32..39) return null
        val parts=raw.split(':')
        if(parts.size!=4 || parts[0]!="ASIS" || parts[1]!=version)return null
        return runCatching {
            val ip=host(parts[2]).hostAddress
            val secret=password(parts[3])
            require(ip!=null && ip==parts[2] && secret==parts[3])
            parts[2] to secret
        }.getOrNull()
    }
    fun header(v: JSONObject) {
        require(v.getString("sha").matches(Regex("[a-f0-9]{64}")))
        require(v.getString("ext") in listOf("flac","mp3","aac","m4a"))
        require(v.getLong("size") in 1..ImportLimits.maxBytes && v.getLong("cover") in 0..IMAGE.toLong())
        require(v.getString("words").toByteArray().size <= 98304 && v.getString("title").isNotBlank())
        require(v.getString("credit").matches(Regex("[0-9]{0,19}")))
    }
}

internal class BridgePipe(socket: Socket, uid:String, code:String) {
    private val source = DataInputStream(socket.getInputStream())
    private val out = DataOutputStream(socket.getOutputStream())
    private var sent = 0L
    private var got = 0L
    private val key: ByteArray
    init {
        val challenge = ByteArray(32).also { source.readFully(it) }
        val response = ByteArray(32).also { SecureRandom().nextBytes(it) }
        out.write(response)
        key = BridgeWire.key(code,uid,challenge,response)
    }
    fun send(bytes:ByteArray){
        val payload = BridgeWire.crypt(true,key,2,sent++,bytes)
        out.writeInt(payload.size)
        out.write(payload)
    }
    fun read(max:Int):ByteArray {
        val size = source.readInt()
        require(size in 16..(max+16))
        val data = ByteArray(size).also {source.readFully(it)}
        return BridgeWire.crypt(false,key,1,got++,data)
    }
    fun put(v:JSONObject) = send(v.toString().toByteArray())
    fun get() = JSONObject(read(512*1024).toString(Charsets.UTF_8))
}

private class LibraryExchange(val store:MusicStore, val uid:String, val progress:(String)->Unit) {
    private val base = File(store.context.cacheDir,"library-exchange")
    private val seen = hashSetOf<String>()
    private val hashes = mutableMapOf<String,Track>()
    private val original = store.personal.mine()
    private var skipped = 0
    private fun artHash(bytes:ByteArray?) = MessageDigest.getInstance("SHA-256")
        .digest(bytes ?: ByteArray(0)).joinToString("") { "%02x".format(Locale.ROOT,it) }
    private suspend fun valid() {
        currentCoroutineContext().ensureActive()
        if(store.profile.value?.uid!=uid) throw MusicError("Аккаунт изменился")
    }
    private suspend fun hash(file:File):String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use {input ->
            val block = ByteArray(BridgeWire.CHUNK)
            while(true) {
                valid()
                val count = input.read(block)
                if(count < 0) break
                md.update(block,0,count)
            }
        }
        return md.digest().joinToString("") { "%02x".format(Locale.ROOT,it) }
    }
    private fun ext(file:File):String? {
        val head=ByteArray(12)
        file.inputStream().use { if(it.read(head)!=head.size) return null }
        val first=head.toString(Charsets.ISO_8859_1)
        return when {
            first.startsWith("fLaC") -> "flac"
            first.substring(4,8)=="ftyp" -> "m4a"
            first.startsWith("ID3") -> "mp3"
            head[0].toInt()==-1 && head[1].toInt() and 0xf6 == 0xf0 -> "aac"
            head[0].toInt()==-1 && head[1].toInt() and 0xe0 == 0xe0 -> "mp3"
            else -> null
        }
    }
    private suspend fun receive(p:BridgePipe, pcWins:Boolean):Int {
        var count=0
        repeat(5001) {
            valid()
            val m=p.get()
            if(m.optBoolean("done")) { skipped += m.optInt("skipped").coerceIn(0,5000); return count }
            BridgeWire.header(m)
            val sha=m.getString("sha")
            val old=hashes[sha]
            if ((old!=null && !pcWins) || !seen.add(sha)) {
                p.put(JSONObject().put("need","skip"))
                return@repeat
            }
            if(old!=null) {
                val artist=old.artists.firstOrNull()
                val edit=store.overrides.read(uid,"track",old.id)
                val picture=MetadataOverrides.image(store.context,edit.cover.ifBlank{old.cover.orEmpty()})
                if(edit.title.ifBlank{old.title}==m.getString("title") &&
                    edit.artist.ifBlank{artist?.title.orEmpty()}==m.getString("artist") &&
                    (m.optString("credit").isBlank() || m.getString("credit")==artist?.id) &&
                    (m.getString("words").isBlank() || m.getString("words").trim()==store.lyricDraft(old,uid)?.trim()) &&
                    (m.getInt("cover")==0 || (picture!=null && picture.length()<=BridgeWire.IMAGE &&
                            artHash(picture.readBytes())==m.optString("art")))) {
                    p.put(JSONObject().put("need","skip"))
                    return@repeat
                }
            }
            progress("Приём с ПК · " + (count+1))
            var left=m.getLong("size")
            if(old==null && base.usableSpace < 2*left+ImportLimits.reserve) throw MusicError("Освободите место для музыки")
            p.put(JSONObject().put("need",if(old==null) "add" else "edit"))
            val length=m.getInt("cover")
            val picture=if(length==0) null else p.read(length).also { data ->
                require(data.size==length)
                val opt=BitmapFactory.Options().apply {inJustDecodeBounds=true}
                BitmapFactory.decodeByteArray(data,0,data.size,opt)
                require(opt.outWidth in 1..4096 && opt.outHeight in 1..4096 && opt.outMimeType=="image/jpeg")
            }
            val text=m.getString("words").takeIf { it.isNotBlank() }
            val title=m.getString("title").trim().take(160)
            val artist=Card(Kind.ARTIST,m.getString("credit").takeUnless(PersonalSongs::privateArtist).orEmpty(),
                m.getString("artist").trim().take(160).ifBlank{"Неизвестный исполнитель"})
            if(old==null) {
                val temp=File.createTempFile("receive-","."+m.getString("ext"),base)
                try {
                    temp.outputStream().use {f ->
                        while(left>0) {
                            valid()
                            val data=p.read(minOf(BridgeWire.CHUNK.toLong(),left).toInt())
                            require(data.isNotEmpty())
                            f.write(data)
                            left-=data.size
                        }
                    }
                    require(hash(temp)==sha)
                    val ctx=store.context
                    val uri=FileProvider.getUriForFile(ctx,ctx.packageName+".bridge",temp)
                    val track=store.personal.preview(uri).copy(title=title,artists=listOf(artist))
                    hashes[sha]=store.personal.add(track,uri,uid,artist.takeIf{it.id.isNotEmpty()},picture,text)
                } finally {temp.delete()}
            } else {
                store.personal.mergeFromDesktop(uid,old,title,artist,picture,text)
            }
            count++
            p.put(JSONObject().put("ok",true))
        }
        error("limit")
    }
    private suspend fun sendTracks(p:BridgePipe):Int {
        var count=0
        for((sha,t) in hashes) {
            valid()
            if(sha in seen) continue
            val file=store.files.personalSource(uid,t.id) ?: continue
            val format=ext(file)
            if(format==null) { skipped++;continue }
            val overrides=store.overrides.read(uid,"track",t.id)
            val picture=MetadataOverrides.image(store.context,overrides.cover.ifBlank{t.cover.orEmpty()})
            val words=store.lyricDraft(t,uid).orEmpty()
            if(words.toByteArray().size>98304 || (picture?.length() ?: 0)>BridgeWire.IMAGE) {skipped++;continue}
            val art=picture?.readBytes()
            val artist=t.artists.firstOrNull()
            val credit=artist?.id?.takeIf{it.matches(Regex("[1-9][0-9]{0,18}")) && !PersonalSongs.privateArtist(it)}.orEmpty()
            val m=JSONObject().put("title",overrides.title.ifBlank{t.title})
                .put("artist",overrides.artist.ifBlank{artist?.title ?: "Неизвестный исполнитель"})
                .put("sha",sha).put("size",file.length()).put("ext",format).put("credit",credit)
                .put("words",words).put("cover",art?.size ?: 0).put("art",artHash(art))
            p.put(m)
            val need=p.get().getString("need")
            if(need=="skip") continue
            require(need=="add"||need=="edit")
            progress("Отправка на ПК · "+(count+1))
            if(art!=null) p.send(art)
            if(need=="add") file.inputStream().use {f ->
                var left=m.getLong("size")
                while(left>0) {
                    valid()
                    val data=ByteArray(minOf(left,BridgeWire.CHUNK.toLong()).toInt())
                    DataInputStream(f).readFully(data)
                    p.send(data)
                    left-=data.size
                }
            }
            require(p.get().getBoolean("ok"))
            count++
        }
        p.put(JSONObject().put("done",true).put("skipped",skipped))
        require(p.get().getBoolean("end"))
        return count
    }
    suspend fun exchange(socket:Socket,host:InetAddress,code:String):String {
        valid()
        socket.connect(InetSocketAddress(host,46271),8000)
        socket.tcpNoDelay=true
        socket.soTimeout=15000
        val p=BridgePipe(socket,uid,code)
        p.put(JSONObject().put("hello",1))
        val answer=p.get()
        require(answer.getInt("hello")==1)
        socket.soTimeout=300000
        require(original.size<=5000)
        base.mkdirs()
        original.forEachIndexed { index,t ->
            valid()
            if(index%5==0) progress("Сверка записей · "+(index+1)+" из "+original.size)
            val file=store.files.personalSource(uid,t.id)
            if(file!=null && file.length() in 1..ImportLimits.maxBytes) hashes.putIfAbsent(hash(file),t) else skipped++
        }
        val got=receive(p,answer.getBoolean("pc"))
        val sent=sendTracks(p)
        return "Получено или обновлено на телефоне $got, на ПК $sent. Пропущено по размеру или формату $skipped."
    }
}

internal data class PcTransferState(val uid: String = "", val active: Boolean = false, val message: String = "")

/** One file exchange per MusicStore. Dismissing a sheet only removes its observer. */
internal class PcTransfers(private val store: MusicStore) {
    private val status = MutableStateFlow(PcTransferState())
    val state = status.asStateFlow()
    private var socket: Socket? = null
    private var task: Job? = null

    @Synchronized
    fun start(uid: String, host: InetAddress, code: String): Boolean {
        if (socket != null || store.profile.value?.uid != uid || uid.isBlank() ||
            host !is Inet4Address || !host.isSiteLocalAddress) return false
        val link = Socket()
        socket = link
        status.value = PcTransferState(uid, true, "Устанавливаем соединение…")
        // Blocking socket I/O must not retain an Activity or delay playback commands.
        var result = "Обмен остановлен"
        val job = store.scope.launch(Dispatchers.IO) {
            try {
                result = link.use {
                    LibraryExchange(store, uid) { text ->
                        status.value = PcTransferState(uid, true, text)
                    }.exchange(it, host, code)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                result = when (e) {
                    is MusicError -> e.message ?: "Не удалось завершить обмен"
                    is ConnectException, is SocketTimeoutException ->
                        "Проверьте общую сеть и входящий TCP 46271 на ПК. Через 5 минут нужен новый код."
                    else -> "Обмен прерван. Проверьте аккаунт и код с ПК."
                }
            }
        }
        task = job
        job.invokeOnCompletion { error ->
            runCatching { link.close() }
            synchronized(this@PcTransfers) {
                socket = null
                task = null
                status.value = if (store.profile.value?.uid != uid) PcTransferState()
                else PcTransferState(uid, false, if (error == null) result else "Обмен остановлен")
            }
        }
        return true
    }

    @Synchronized
    fun stop() {
        task?.cancel()
        runCatching { socket?.close() }
    }
}

internal fun MainActivity.scanPcCode(result: (String?) -> Unit) {
    if (bridgeScanResult != null) return
    bridgeScanResult = result
    try {
        // The shared source also builds for Wear. Only the phone APK packages this local Activity.
        val intent = android.content.Intent("com.google.zxing.client.android.SCAN")
            .setClassName(this, "com.journeyapps.barcodescanner.CaptureActivity")
            .putExtra("SCAN_FORMATS", "QR_CODE").putExtra("SCAN_ORIENTATION_LOCKED", false)
            .putExtra("PROMPT_MESSAGE", "Наведите камеру на QR-код ASIS на экране ПК")
            .putExtra("BEEP_ENABLED", false).putExtra("BARCODE_IMAGE_ENABLED", false)
        scanLibraryQr.launch(intent)
    } catch (_: Exception) {
        bridgeScanResult = null
        result(null)
    }
}

internal fun MainActivity.libraryExchange() {
    val uid = store.profile.value?.uid ?: return toast("Войдите в ASIS")
    val transfers = store.pcTransfers
    val body = ui.column().apply { setPadding(ui.dp(22), ui.dp(20), ui.dp(22), ui.dp(26)) }
    fun add(v: View) = body.addView(v,ui.full().apply { topMargin=ui.dp(12) })
    fun field(h: String) = EditText(this).apply {
        hint=h;typeface=ui.regular;textSize=16f;setTextColor(ui.palette.text);setHintTextColor(ui.palette.muted)
        setSingleLine(true); isSaveEnabled=false;inputType=InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        setPadding(ui.dp(14),ui.dp(12),ui.dp(14),ui.dp(12));background=ui.shape(ui.palette.lifted,12)
    }
    val host = field("Локальный IP компьютера")
    val code = field("Одноразовый код с ПК")
    val status = ui.text("",14,ui.palette.muted)
    lateinit var dialog: android.app.Dialog
    add(ui.row().apply {
        addView(ui.text("Обмен с ПК",21,bold=true),ui.weight())
        addView(ui.icon(Symbol.CLOSE,"Закрыть"){dialog.dismiss()})
    })
    val help = ui.text("Подключите устройства к одной сети Wi-Fi. На ПК в настройках откройте «Личная библиотека по Wi-Fi». ASIS передаст личные файлы, обложки и тексты в обе стороны. Приоритет правок выбирается на ПК.",15)
    add(help)
    val scan = ui.button("Сканировать QR-код") {
        if (transfers.state.value.active) return@button
        scanPcCode { raw ->
            if (dialog.isShowing && store.profile.value?.uid == uid && !transfers.state.value.active) {
                val pair = raw?.let(BridgeWire::pairing)
                if (pair != null) {
                    host.setText(pair.first)
                    code.setText(pair.second)
                    status.text = "ПК ${pair.first}. Сверьте адрес и нажмите «Сверить библиотеку»."
                } else {
                    code.text.clear()
                    status.text = if (raw == null) "Камера недоступна или сканирование отменено. Можно ввести код вручную."
                        else "Откройте QR-код обмена библиотекой. Для управления музыкой выберите «Пульт компьютера»."
                }
            }
        }
    }
    add(scan)
    add(host)
    add(code)
    add(status)
    val start = ui.button("Сверить библиотеку", true) {
        if (store.profile.value?.uid != uid) return@button
        val address = runCatching { BridgeWire.host(host.text.toString()) }.getOrNull()
        val secret = runCatching { BridgeWire.password(code.text.toString()) }.getOrNull()
        if (address == null || secret == null) {
            status.text = "Проверьте адрес и 16 символов кода"
            return@button
        }
        if (transfers.start(uid, address, secret)) code.text.clear()
        else status.text = "Дождитесь окончания обмена"
    }
    val stop = ui.button("Остановить обмен") {
        if (transfers.state.value.uid == uid) transfers.stop()
    }
    val hide = ui.button("Свернуть") { dialog.dismiss() }
    add(start)
    add(stop)
    add(hide)
    dialog=bottomSheet(body)
    dialog.show()
    dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
    dialog.window?.setLayout(-1,-2)
    val observer = lifecycleScope.launch {
        launch { store.profile.collect { if (it?.uid != uid) dialog.dismiss() } }
        transfers.state.collect { state ->
            val busy = state.active && state.uid == uid
            listOf(help,scan,host,code,start).forEach { it.visibility = if (busy) View.GONE else View.VISIBLE }
            stop.visibility = if (busy) View.VISIBLE else View.GONE
            hide.visibility = stop.visibility
            val message = if (state.uid == uid) state.message else ""
            status.text = if (busy) "$message\nОбмен продолжится, если свернуть окно."
                else message.ifEmpty { "Код действует 5 минут." }
        }
    }
    dialog.setOnDismissListener {
        observer.cancel()
        bridgeScanResult = null
        code.text.clear()
    }
    observer.invokeOnCompletion { if (dialog.isShowing) dialog.dismiss() }
}
