package music.tune.android

import android.net.Uri
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.AudioAttributes
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.*
import java.io.File
import java.io.InputStream
import java.util.UUID
import java.util.zip.ZipInputStream

private const val BUILTIN = "reference-sq.zip"

internal object SqArchive {
    private val number=Regex("""^(\d{1,3})[. ]+""")
    private fun index(name:String)=number.find(name)?.groupValues?.get(1)?.toIntOrNull() ?: Int.MAX_VALUE
    fun sorted(folder:File) = folder.listFiles().orEmpty().filter { it.isFile && it.extension.lowercase() in setOf("wav","flac") }
        .sortedWith(compareBy<File> { index(it.name) }.thenBy { it.name })
    fun title(file:File): String {
        val clean=file.nameWithoutExtension.replace(number,"").trim()
        return if (clean.isBlank()) "Запись № " + index(file.name) else clean
    }
    suspend fun read(input:InputStream, folder:File) {
        val buffer=ByteArray(65536)
        var total=0L
        val names=hashSetOf<String>()
        var count=0
        var entries=0
        ZipInputStream(input.buffered()).use { zip ->
            while (true) {
                val item=zip.nextEntry ?: break
                require(++entries <= 512)
                val path=item.name.replace('\\','/')
                require(!path.startsWith("/") && path.split('/').none { it==".." || ':' in it })
                val leaf=path.substringAfterLast('/')
                if (item.isDirectory) {
                    require(zip.read()==-1)
                    continue
                }
                require(leaf.isNotEmpty() && leaf.toByteArray().size<=235 && leaf.none { it.isISOControl() })
                val kind=leaf.substringAfterLast('.').lowercase()
                require(kind in setOf("wav","flac") && ++count<=180)
                require(names.add(leaf.lowercase()))
                val out=File(folder,leaf)
                require(out.createNewFile())
                out.outputStream().buffered().use { stream ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n=zip.read(buffer)
                        if (n<0) break
                        total+=n
                        require(total<=1_500_000_000L)
                        stream.write(buffer,0,n)
                    }
                }
                val info=inspectAudio(out)
                require(if(kind=="flac") info?.flac==true else info?.codec=="WAV" && out.length()>44)
            }
            require(count>0)
        }
    }
}

private fun MainActivity.referenceDir()=File(noBackupFilesDir,"sq-files")
private fun MainActivity.currentReferences():File {
    val id=store.preferences.getString("sq.pack",null)?.takeIf { it.matches(Regex("[a-f0-9-]{36}")) } ?: "builtin"
    return File(referenceDir(),id)
}

internal fun MainActivity.importSqZip(uri:Uri?) {
    if (store.localRole()==null || (uri!=null && uri.scheme!="content")) return
    if (sqPreparing?.isActive==true) { toast("Записи уже загружаются");return }
    val folder=File(referenceDir(),UUID.randomUUID().toString())
    val owner=store.profile.value?.uid ?: return
    toast("Проверяю и добавляю записи SQ…")
    sqPreparing=action {
        var complete=false
        try {
            withContext(Dispatchers.IO) {
                check(folder.mkdirs())
                val input=if (uri==null) assets.open(BUILTIN) else contentResolver.openInputStream(uri)
                requireNotNull(input).use { SqArchive.read(it,folder) }
            }
            if (store.localRole()==null || store.profile.value?.uid != owner) return@action
            val old=currentReferences()
            // Persist the pointer before retiring the previous folder. If the head
            // unit loses power mid-import, the last committed set is still usable.
            withContext(NonCancellable + Dispatchers.IO) {
                if (!store.preferences.edit().putString("sq.pack",folder.name).commit()) {
                    store.preferences.edit().putString("sq.pack",old.name).commit()
                    throw java.io.IOException()
                }
                complete=true
            }
            if(old.name!="builtin" && old!=folder) withContext(Dispatchers.IO) { old.deleteRecursively() }
            if(!isFinishing && !isDestroyed) showSqReferences()
        } catch (e:CancellationException) { throw e }
        catch (_: Exception) {
            toast("Не удалось загрузить набор. Нужен ZIP с WAV или FLAC без повторяющихся имён и свободное место.")
            if(uri!=null && !isFinishing && !isDestroyed && owner==store.profile.value?.uid) showSqReferences()
        }
        finally { if(!complete) withContext(NonCancellable+Dispatchers.IO) { folder.deleteRecursively() } }
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun MainActivity.showSqReferences() {
    if(store.localRole()==null || referencePlayer!=null) return
    val owner=store.profile.value?.uid ?: return
    action {
        val (files,builtIn)=withContext(Dispatchers.IO) {
            SqArchive.sorted(currentReferences()).map { it to inspectAudio(it) } to (assets.list("")?.contains(BUILTIN)==true)
        }
        if(isFinishing || isDestroyed || owner!=store.profile.value?.uid || store.localRole()==null || referencePlayer!=null) return@action
        if(files.isEmpty() && builtIn) { importSqZip(null);return@action }
        val exo=ExoPlayer.Builder(this@showSqReferences,hqRenderers(this@showSqReferences)).build().apply {
            setAudioAttributes(AudioAttributes.DEFAULT,true)
            setHandleAudioBecomingNoisy(true)
            volume=.35f
        }
        referencePlayer=exo
        var ticker:Job?=null
        val panel=ToolPanel(this@showSqReferences,"Эталоны SQ") {
            ticker?.cancel()
            if(referencePlayer===exo) {
                referencePlayer=null
                exo.release()
            }
        }
        val current=ui.line("Выберите запись",17,bold=true)
        val time=ui.line("",12,ui.palette.muted)
        val bar=SeekBar(this@showSqReferences).apply {
            max=1000
            progressTintList=android.content.res.ColorStateList.valueOf(ui.palette.accent)
            thumbTintList=progressTintList
            contentDescription="Позиция в записи"
            setOnSeekBarChangeListener(object: SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(b:SeekBar,v:Int,user:Boolean){ if(user && exo.duration>0) exo.seekTo(exo.duration*v/1000) }
                override fun onStartTrackingTouch(b:SeekBar) {}
                override fun onStopTrackingTouch(b:SeekBar) {}
            })
        }
        val pick:()->Unit={
            panel.sheet.dismiss()
            sqZip.launch(arrayOf("application/zip","application/x-zip-compressed","application/octet-stream"))
        }
        val header=ui.column().apply {
            setPadding(ui.dp(18),0,ui.dp(18),ui.dp(8))
            addView(ui.row().apply {
                addView(current,ui.weight())
                addView(time)
            })
            addView(bar,ui.full(34))
        }
        fun authorised() = referencePlayer===exo && owner==store.profile.value?.uid &&
            store.localRole()!=null && !isFinishing && !isDestroyed
        fun playFile(file:File, label:String) {
            if(!authorised()) return
            controller?.pause()
            current.text=label
            exo.setMediaItem(MediaItem.Builder().setMediaId(file.name).setUri(Uri.fromFile(file))
                .setMediaMetadata(MediaMetadata.Builder().setTitle(current.text).build()).build())
            exo.prepare()
            exo.play()
        }
        fun start(index:Int) {
            if(!authorised()) return
            val file=files[index].first
            playFile(file,SqArchive.title(file))
        }
        val play=ui.icon(Symbol.PLAY,"Пуск или пауза"){
            when {
                !authorised() -> panel.sheet.dismiss()
                exo.isPlaying -> exo.pause()
                exo.mediaItemCount==0 -> if (files.isEmpty()) toast("Выберите запись в списке") else start(0)
                else -> {
                    controller?.pause()
                    if(exo.playbackState==Player.STATE_ENDED) exo.seekTo(0)
                    exo.play()
                }
            }
        }
        val loop=ui.icon(Symbol.REPEAT_ONE,"Повтор записи") {
            exo.repeatMode=if(exo.repeatMode==Player.REPEAT_MODE_ONE) Player.REPEAT_MODE_OFF else Player.REPEAT_MODE_ONE
        }
        header.addView(ui.row().apply {
            addView(play)
            addView(loop)
            addView(ui.button("Настроить сцену",true) { showHqAudio(references=true) }.apply {
                textSize=13f
                setPadding(ui.dp(6),0,ui.dp(6),0)
            },ui.weight())
        })
        panel.shell.addView(header,1,ui.full())
        panel.note("Уровень плеера 35 %. Начните с небольшой громкости системы.")
        panel.list.addView(SeekBar(this@showSqReferences).apply {
            max=100
            progress=35
            contentDescription="Уровень эталонов"
            setOnSeekBarChangeListener(object:SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(b:SeekBar,v:Int,user:Boolean) {
                    if (user) { exo.volume=v/100f; time.text="$v %" }
                }
                override fun onStartTrackingTouch(b:SeekBar) {}
                override fun onStopTrackingTouch(b:SeekBar) {}
            })
        },ui.full(40))
        if(files.isEmpty()) {
            panel.row("Выбрать ZIP","WAV и FLAC с устройства",Symbol.FILE,pick)
        } else panel.section("На устройстве · "+files.size)
        var lastType=""
        files.forEachIndexed { i,(file,format) ->
            val group=if (file.extension.equals("flac",true)) "FLAC" else "WAV"
            if(lastType!=group) { panel.section(group);lastType=group }
            panel.row(SqArchive.title(file),format?.label ?: "Формат не определён",Symbol.PLAY) { start(i) }
        }
        if(files.isNotEmpty()) panel.row("Выбрать ZIP", "Импорт другого ZIP",Symbol.FILE) {
            tuneConfirm("Заменить записи?","Выбрать ZIP","Текущий набор в ASIS будет заменён после проверки нового архива. Исходные файлы останутся на устройстве.",action=pick)
        }
        if(builtIn) panel.row("Вернуть исходный набор",icon=Symbol.HISTORY) {
            tuneConfirm("Вернуть исходные записи?","Вернуть","Импортированный набор в ASIS будет заменён.") {
                panel.sheet.dismiss()
                importSqZip(null)
            }
        }
        exo.addListener(object:Player.Listener {
            override fun onPlayerError(error:PlaybackException) {
                Toast.makeText(this@showSqReferences,"Не удалось воспроизвести запись",Toast.LENGTH_SHORT).show()
            }
        })
        panel.show()
        ticker=lifecycleScope.launch {
            while (isActive && referencePlayer===exo) {
                if(!authorised()) {
                    panel.sheet.dismiss()
                    break
                }
                val length=exo.duration
                if (!bar.isPressed) bar.progress=if(length>0) (exo.currentPosition*1000/length).toInt() else 0
                bar.isEnabled=length>0
                if (length>0) time.text=timeLabel(exo.currentPosition)+" / "+timeLabel(length)
                play.symbol=if(exo.isPlaying) Symbol.PAUSE else Symbol.PLAY
                loop.tint=if(exo.repeatMode==Player.REPEAT_MODE_ONE) ui.palette.accentText else ui.palette.muted
                delay(300)
            }
        }
    }
}
