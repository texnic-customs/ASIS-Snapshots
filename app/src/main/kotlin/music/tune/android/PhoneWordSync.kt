package music.tune.android

import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.vosk.LibVosk
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

/** Audio never goes to the download host. Only the selected language pack is downloaded. Verify the pinned archive before installation. */
internal object PhoneWordSync {
    private val lock = Mutex()
    private val client by lazy {
        OkHttpClient.Builder().connectTimeout(12,TimeUnit.SECONDS).callTimeout(5,TimeUnit.MINUTES)
            .followRedirects(false).followSslRedirects(false).build()
    }

    private enum class Pack(val key: String, val size: Long, val hash: String) {
        RU("vosk-model-small-ru-0.22",46236750,"961d5ff98a17f4aa6de69864d0aa71fa5bac682301d2b5d17a3f24c5c99a46d4"),
        EN("vosk-model-small-en-us-0.15",41205931,"30f26242c4eb449f948e42cb302dd7a686cb29a3423a8367f99ff41780942498");
        fun folder(context: Context) = File(context.noBackupFilesDir, key)
    }
    private fun pack(plan: RhythmLyrics): Pack {
        var ru = 0
        var en = 0
        for (row in plan.plain) for (ch in row.text) when (ch.lowercaseChar()) {
            in 'а'..'я', 'ё' -> ru++
            in 'a'..'z' -> en++
        }
        return if (en > ru) Pack.EN else Pack.RU
    }
    fun label(plan: RhythmLyrics): String = when(pack(plan)) {
        Pack.RU -> "RU · 44 МБ"
        Pack.EN -> "EN · 39 МБ"
    }
    fun installed(context: Context, plan: RhythmLyrics) = File(pack(plan).folder(context),"am/final.mdl").isFile

    private val pending = mutableMapOf<Pack, Deferred<Unit>>()

    /** All open players await one verified archive. Closing a lyrics panel
     * only cancels its waiter, never another screen's installation. */
    suspend fun ensure(store: MusicStore, plan: RhythmLyrics) {
        val pack = pack(plan)
        val job = synchronized(pending) {
            pending[pack] ?: store.scope.async(Dispatchers.IO, start = CoroutineStart.LAZY) {
                val network = store.context.getSystemService(android.net.ConnectivityManager::class.java)
                val economy = if (BuildConfig.IS_WATCH) store.preferences.getBoolean("watch.economy", true)
                    else store.trafficLimit != null
                fun allowed() = !store.offline && store.preferences.getBoolean("syncWords", true) &&
                    (!economy || network?.isActiveNetworkMetered == false)
                if (installed(store.context, plan)) return@async
                if (!allowed() || store.context.noBackupFilesDir.usableSpace < pack.size + 128L * 1024 * 1024)
                    throw IOException("Нет места или загрузка ограничена")
                fetch(store.context, plan) {
                    if (!allowed()) throw IOException("Загрузка приостановлена")
                }
                Unit
            }.also { next ->
                pending[pack] = next
                next.invokeOnCompletion {
                    synchronized(pending) {
                        if (pending[pack] === next) pending.remove(pack)
                    }
                }
            }
        }
        job.await()
    }

    suspend fun fetch(context: Context, plan: RhythmLyrics, progress: (Int) -> Unit) = withContext(Dispatchers.IO) {
        lock.withLock {
            if (installed(context,plan)) return@withLock
            val pack = pack(plan)
            val temp = File.createTempFile("asr", ".zip",context.cacheDir)
            val dest = pack.folder(context)
            val partial = File(context.noBackupFilesDir,pack.key+".partial")
            try {
                partial.deleteRecursively()
                if (!partial.mkdir()) throw IOException()
                download(pack,temp,progress)
                currentCoroutineContext().ensureActive()
                unpack(temp,partial,pack.key)
                if (!File(partial,"am/final.mdl").isFile || !File(partial,"conf/model.conf").isFile ||
                    !partial.renameTo(dest)) throw IOException()
            } finally {
                temp.delete()
                partial.deleteRecursively()
            }
        }
    }

    private suspend fun download(pack: Pack, out: File, progress: (Int) -> Unit) = coroutineScope {
        var url = "https://github.com/BartekReterski/VoskModels/releases/download/v1/${pack.key}.zip"
        for (attempt in 0..2) {
            val call = client.newCall(Request.Builder().url(url).header("Accept-Encoding","identity").build())
            val cancel = launch(start=CoroutineStart.UNDISPATCHED) {
                try { awaitCancellation() } finally { call.cancel() }
            }
            try {
                call.execute().use { response ->
                    if (response.isRedirect) {
                        url = response.header("Location")?.takeIf(UpdateInstaller::allowedRedirect) ?: throw IOException()
                        return@use
                    }
                    val body = response.body ?: throw IOException()
                    if (response.code != 200 || body.contentLength().let { it >= 0 && it != pack.size }) throw IOException()
                    val digest = MessageDigest.getInstance("SHA-256")
                    var count = 0L
                    var shown = 0
                    val buffer = ByteArray(65536)
                    val input = body.byteStream()
                    out.outputStream().use { stream ->
                        while (true) {
                            ensureActive()
                            val n = input.read(buffer)
                            if (n < 0) break
                            count += n
                            if (count > pack.size) throw IOException()
                            digest.update(buffer,0,n)
                            stream.write(buffer,0,n)
                            val pct = (count * 100 / pack.size).toInt()
                            if (pct > shown) { shown = pct; progress(pct) }
                        }
                    }
                    if (count != pack.size || digest.digest().joinToString("") { "%02x".format(it) } != pack.hash)
                        throw IOException("Model integrity")
                    return@coroutineScope
                }
            } finally { cancel.cancel() }
        }
        throw IOException()
    }

    internal suspend fun unpack(zip: File, root: File, key: String) {
        val buf = ByteArray(65536)
        var sum = 0L
        var files = 0
        ZipInputStream(zip.inputStream().buffered()).use { input ->
            while (true) {
                val entry = input.nextEntry ?: break
                if (!entry.name.startsWith("$key/") || ++files > 100) throw IOException()
                val rel = entry.name.drop(key.length+1)
                if (entry.isDirectory) continue
                if (!rel.matches(Regex("[a-zA-Z0-9._/-]+")) || rel.split('/').any { it in listOf("",".","..") }) throw IOException()
                val target = File(root,rel)
                if (!target.canonicalPath.startsWith(root.canonicalPath + File.separator) || target.exists()) throw IOException()
                target.parentFile?.mkdirs()
                target.outputStream().buffered().use { out ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = input.read(buf)
                        if (n < 0) break
                        sum += n
                        if (sum > 128L*1024*1024) throw IOException()
                        out.write(buf,0,n)
                    }
                }
            }
        }
    }

    suspend fun follow(context: Context, plan: RhythmLyrics, expected: () -> Int,
                       preview: (Int,Long) -> Unit = { _, _ -> },
                       file: File? = null,
                       apply: (Int,Long) -> Unit) = withContext(Dispatchers.Default) {
        // The small dynamic graph is restricted to lyric phrases and an unknown-word path.
        // Results must still pass phrase matching. A single word can never realign the song.
        val language = pack(plan)
        val alphabet = if (language == Pack.RU) Regex("[а-я]+") else Regex("[a-z]+")
        val phrases = plan.plain.asSequence().take(500).map { it.text.trim() }
            .filterNot { it.startsWith("[") && it.endsWith("]") }
            .map { alphabet.findAll(it.lowercase().replace('ё','е')).take(36).joinToString(" ") { match -> match.value } }
            .filter { it.isNotBlank() }.distinct().toList()
        if (phrases.isEmpty()) throw IOException()
        LibVosk.vosk_set_log_level(-1)
        val grammar = JSONArray(phrases + "[unk]").toString()
        Model(language.folder(context).absolutePath).use { model ->
            ensureActive()
            val guide = if (file != null) plan.timeline(includeWords = false) else null
            val source = file?.let { VocalFileDecoder.open(it, plan.duration) }
            val clock = LocalWordClock(plan.plain, detached = source != null)
            clock.start()
            try {
                suspend fun read() = if (source != null) source.next(clock) else clock.poll()
                while (isActive) {
                    val first = read()
                    if (first == null && source != null) break
                    if (first == null) { delay(80); continue }
                    Recognizer(model,16000f,grammar).use { recognizer ->
                        recognizer.setWords(true)
                        recognizer.setPartialWords(true)
                        val recent = ArrayList<Pair<String,Long>>()
                        var last = -1L
                        var previous = ""
                        var hint = -1
                        var chunk: LocalWordClock.Chunk? = first
                        while (isActive && first.generation == clock.generation) {
                            val block = chunk ?: read()
                            chunk = null
                            if (block == null && source != null) break
                            if (block == null) { delay(60); continue }
                            if (block.generation != first.generation) break
                            val final = recognizer.acceptWaveForm(block.pcm,block.pcm.size)
                            if (final) {
                                previous = ""
                                hint = -1
                            } else if (source == null) {
                                // Query two views of the same decoder, without feeding audio twice.
                                // Partial words with confidence scores can trail the live path by
                                // a full line. A tentative prefix must never become a timing mark.
                                recognizer.setPartialWords(false)
                                val path = JSONObject(recognizer.partialResult).optString("partial")
                                recognizer.setPartialWords(true)
                                if (path != previous) {
                                    previous = path
                                    val line = clock.preview(path, expected())
                                    if (line != null && line != hint) {
                                        hint = line
                                        withContext(Dispatchers.Main.immediate) {
                                            if (clock.generation == first.generation) preview(line, block.positionMs)
                                        }
                                    }
                                }
                            }
                            val data = JSONObject(if (final) recognizer.result else recognizer.partialResult)
                            val list = data.optJSONArray(if (final) "result" else "partial_result") ?: continue
                            val heard = recent.toMutableList()
                            for (i in maxOf(0,list.length()-24) until list.length()) {
                                val word = list.getJSONObject(i)
                                val stamp = word.optDouble("start")
                                val confidence = word.optDouble("conf",0.0)
                                val text = word.optString("word")
                                if (stamp.isFinite() && confidence >= .67 && text.isNotBlank() && text != "[unk]")
                                    heard.add(text to first.positionMs + (stamp * 1000).toLong())
                            }
                            if (final) { recent.clear(); recent.addAll(heard.takeLast(10)) }
                            if (heard.size < 3 || first.generation != clock.generation) continue
                            val found = clock.match(heard, guide?.lineAt(block.positionMs) ?: expected()) ?: continue
                            val at = found.second
                            if ((last >= 0 && at <= last + 250) || at !in 0L..block.positionMs+200 || block.positionMs-at > 10_000) continue
                            last = at
                            withContext(Dispatchers.Main.immediate) {
                                if (clock.generation == first.generation) apply(found.first, at)
                            }
                        }
                    }
                }
            } finally {
                clock.close()
                source?.close()
            }
        }
    }
}
