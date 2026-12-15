package music.tune.android

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.os.Process
import android.view.Gravity
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.util.UUID

/** One-shot file playback. Don't retain a provider grant or import into the user's collection. */
internal object OpenAudio {
    private const val LIMIT = 300L * 1024 * 1024
    private val key = Regex("83[0-9]{13}")
    fun temporary(id: String) = key.matches(id)
    private fun directory(context: Context, uid: String) = File(context.cacheDir, "open-audio/" + digest(uid))
    fun file(context: Context, uid: String, id: String): File {
        require(temporary(id))
        return File(directory(context, uid), "$id.audio")
    }

    fun trim(context: Context, uid: String, keep: Set<String>) {
        directory(context, uid).listFiles()?.forEach { file ->
            if (file.extension == "audio" && temporary(file.nameWithoutExtension) && file.nameWithoutExtension !in keep) {
                file.delete()
            }
        }
    }

    suspend fun read(context: Context, uid: String, source: Uri): Track = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        require(source.scheme == "content" && !source.authority.isNullOrBlank())
        require(context.checkUriPermission(source, Process.myPid(), Process.myUid(),
            Intent.FLAG_GRANT_READ_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED)
        require(resolver.getType(source)?.startsWith("audio/") == true)
        val directory = directory(context, uid).apply { mkdirs() }
        val id = (830_000_000_000_000L + Math.floorMod(UUID.randomUUID().leastSignificantBits, 10_000_000_000_000L)).toString()
        val target = file(context, uid, id)
        val temp = File.createTempFile("audio", ".part", directory)
        try {
            resolver.openFileDescriptor(source, "r")?.use { descriptor ->
                // Ignore pipes and streams. Validate the bytes of the exact private copy we'll play.
                require(descriptor.statSize in 1..LIMIT)
                FileInputStream(descriptor.fileDescriptor).use { input ->
                    temp.outputStream().use { output ->
                        val buffer = ByteArray(65536)
                        var total = 0L
                        while (true) {
                            ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            total += count
                            require(total <= LIMIT)
                            output.write(buffer, 0, count)
                        }
                    }
                }
            } ?: throw MusicError("Файл недоступен")
            val extractor = MediaExtractor()
            try {
                temp.inputStream().use { extractor.setDataSource(it.fd) }
                val streams = (0 until extractor.trackCount).map { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty() }
                require(streams.any { it.startsWith("audio/") } && streams.none { it.startsWith("video/") })
            } finally { extractor.release() }
            val reader = MediaMetadataRetriever()
            val track = try {
                temp.inputStream().use { reader.setDataSource(it.fd) }
                fun tag(field: Int) = reader.extractMetadata(field)?.take(160)?.trim().orEmpty()
                val title = tag(MediaMetadataRetriever.METADATA_KEY_TITLE).ifBlank { "Аудиофайл" }
                val artist = tag(MediaMetadataRetriever.METADATA_KEY_ARTIST).ifBlank { "На устройстве" }
                val duration = tag(MediaMetadataRetriever.METADATA_KEY_DURATION).toLongOrNull() ?: 0L
                require(duration > 0L)
                Track(id, title, listOf(Card(Kind.ARTIST, "", artist)), duration = duration,
                    alternate = true, originalAvailable = false)
            } finally { reader.release() }
            ensureActive()
            check(temp.renameTo(target))
            track
        } finally { temp.delete() }
    }
}

class OpenAudioActivity : ComponentActivity() {
    private var connection: ListenableFuture<MediaController>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri = intent.data
        if (intent.action != Intent.ACTION_VIEW || uri?.scheme != "content" ||
            intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION == 0) {
            finish()
            return
        }
        val store = (application as TuneApp).store
        val uid = store.profile.value?.uid
        if (uid == null) {
            Toast.makeText(this, "Войдите в аккаунт и откройте файл ещё раз", Toast.LENGTH_LONG).show()
            startActivity(Intent(this, MainActivity::class.java))
            finish()
            return
        }
        setContentView(TextView(this).apply {
            gravity = Gravity.CENTER
            text = "Открываем аудио…"
            textSize = 17f
            setTextColor(0xFFFFD123.toInt())
        })
        lifecycleScope.launch {
            try {
                val track = OpenAudio.read(this@OpenAudioActivity, uid, uri)
                val token = SessionToken(this@OpenAudioActivity, ComponentName(this@OpenAudioActivity, PlaybackService::class.java))
                val ready = MediaController.Builder(this@OpenAudioActivity, token).buildAsync()
                connection = ready
                ready.addListener({
                    if (!isFinishing && !isDestroyed && uid == store.profile.value?.uid) {
                        try {
                            val controller = ready.get()
                            controller.setMediaItem(QueueItems.make(track, PlayContext(name = "На устройстве")))
                            controller.prepare()
                            controller.play()
                            startActivity(Intent(this@OpenAudioActivity, MainActivity::class.java)
                                .setAction(MainActivity.OPEN_PLAYER)
                                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
                        } catch (_: Exception) { failed() }
                    }
                    finish()
                }, ContextCompat.getMainExecutor(this@OpenAudioActivity))
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { failed() }
        }
    }

    private fun failed() {
        Toast.makeText(this, "Не удалось открыть аудио. Выберите локальный файл до 300 МБ", Toast.LENGTH_LONG).show()
        finish()
    }

    override fun onDestroy() {
        connection?.let(MediaController::releaseFuture)
        super.onDestroy()
    }
}
