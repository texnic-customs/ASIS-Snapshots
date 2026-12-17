package music.tune.android

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** Only verified release APKs enter the directory exposed by this provider. */
class UpdateFileProvider : FileProvider()

internal object UpdateInstaller {
    private const val RELEASES = "https://github.com/texnic-customs/ASIS/releases/download"
    private const val MAX_BYTES = 128L * 1024 * 1024
    private const val DIRECTORY = "asis-updates"
    private const val WATCH_DIRECTORY = "asis-watch-export"
    private val versionPattern = Regex("[0-9]{1,6}[.][0-9]{1,6}[.][0-9]{1,6}")
    private val hashPattern = Regex("[0-9a-fA-F]{64}")
    private val mutex = Mutex()

    // Independent of the Yandex session, its interceptors, cookies and credentials.
    private val client by lazy {
        OkHttpClient.Builder()
            .followRedirects(false).followSslRedirects(false)
            .connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(4, TimeUnit.MINUTES).build()
    }

    internal fun allowed(update: AppUpdate): Boolean = with(update) {
        val prefix = if (watch) "ASIS-Watch" else "ASIS"
        versionPattern.matches(version) && code > 0 && size in 1..MAX_BYTES &&
            hashPattern.matches(sha256) && downloadUrl == "$RELEASES/v$version/$prefix-$version.apk"
    }

    internal fun allowedRedirect(address: String): Boolean {
        val url = try { URI(address) } catch (_: java.net.URISyntaxException) { return false }
        return url.scheme == "https" && url.rawUserInfo == null && url.port == -1 &&
            url.rawFragment == null && url.rawAuthority == url.host &&
            (url.host == "release-assets.githubusercontent.com" || url.host == "objects.githubusercontent.com")
    }

    private fun invalidFile(): Nothing = throw MusicError("Файл обновления не прошёл проверку. Установка отменена.")

    internal suspend fun copyChecked(
        input: InputStream, output: OutputStream, update: AppUpdate, progress: (Int) -> Unit = {}
    ) {
        if (!allowed(update)) invalidFile()
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        var received = 0L
        var reported = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val n = input.read(buffer)
            if (n < 0) break
            received += n
            if (received > update.size) invalidFile()
            digest.update(buffer, 0, n)
            output.write(buffer, 0, n)
            val percent = (received * 100 / update.size).toInt()
            if (percent > reported) {
                reported = percent
                progress(percent)
            }
        }
        val expected = update.sha256.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        if (received != update.size || !MessageDigest.isEqual(expected, digest.digest())) invalidFile()
    }

    private suspend fun fetch(update: AppUpdate, part: File, progress: (Int) -> Unit): Unit = coroutineScope {
        var address = update.downloadUrl
        repeat(3) {
            currentCoroutineContext().ensureActive()
            val request = Request.Builder().url(address)
                .header("Accept-Encoding", "identity")
                .header("User-Agent", "ASIS-Android").build()
            val call = client.newCall(request)
            // Cancel a blocking network read immediately if the prompt is closed.
            val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
                try { awaitCancellation() } finally { call.cancel() }
            }
            try {
                call.execute().use { response ->
                    when (response.code) {
                        200 -> {
                            val body = response.body ?: invalidFile()
                            val length = body.contentLength()
                            if (length >= 0 && length != update.size) invalidFile()
                            part.outputStream().use { output ->
                                copyChecked(body.byteStream(), output, update, progress)
                                output.fd.sync()
                            }
                            return@coroutineScope
                        }
                        301, 302, 303, 307, 308 ->
                            address = response.header("Location")?.takeIf(::allowedRedirect) ?: invalidFile()
                        else -> throw MusicError("GitHub не отдал обновление. Попробуйте позже.")
                    }
                }
            } finally {
                watcher.cancel()
            }
        }
        invalidFile()
    }

    // Compare the actual current signers, not the certificate rotation history.
    @Suppress("DEPRECATION")
    private fun verifyArchive(context: Context, apk: File, update: AppUpdate) {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES
            else PackageManager.GET_SIGNATURES
        val installed = pm.getPackageInfo(context.packageName, flags)
        val candidate = pm.getPackageArchiveInfo(apk.absolutePath, flags or PackageManager.GET_CONFIGURATIONS)
            ?: invalidFile()
        fun PackageInfo.code() = if (Build.VERSION.SDK_INT >= 28) longVersionCode else versionCode.toLong()
        fun PackageInfo.signers() = (if (Build.VERSION.SDK_INT >= 28) signingInfo?.apkContentsSigners
            else signatures)?.toSet().orEmpty()
        val watchOnly = candidate.reqFeatures.orEmpty().any {
            it.name == PackageManager.FEATURE_WATCH &&
                it.flags and android.content.pm.FeatureInfo.FLAG_REQUIRED != 0
        }
        if (candidate.packageName != context.packageName || candidate.versionName != update.version ||
            candidate.code() != update.archiveCode ||
            !acceptTarget(update, watchOnly, installed.code(), installed.versionName, BuildConfig.IS_WATCH)) invalidFile()
        val trusted = installed.signers()
        if (trusted.isEmpty() || trusted != candidate.signers()) {
            throw MusicError("У обновления другая подпись. Установка отменена.")
        }
    }

    internal fun acceptTarget(update: AppUpdate, watchOnly: Boolean, code: Long, version: String?,
                              onWatch: Boolean = false): Boolean =
        allowed(update) && update.watch == watchOnly &&
            when {
                onWatch -> watchOnly && update.archiveCode > code
                watchOnly -> (code >= 136 && update.code >= 136) || (update.code.toLong() == code && update.version == version)
                else -> update.code > code
            }

    suspend fun download(context: Context, update: AppUpdate, progress: (Int) -> Unit = {}): File =
        verifiedFile(context, update, false, progress)

    suspend fun watchApk(context: Context, release: AppUpdate, progress: (Int) -> Unit): File =
        verifiedFile(context, release, true, progress)

    // Kept separate from both FileProvider and ACTION_VIEW. Never offer the
    // watch package to the installer on the phone, even with a valid signature.
    internal fun watchExportName(version: String): String {
        if (!versionPattern.matches(version)) invalidFile()
        return "ASIS-Watch-$version.apk"
    }

    fun watchExport(context: Context): File = File(context.cacheDir, WATCH_DIRECTORY)
        .listFiles()?.singleOrNull {
            it.isFile && it.name.startsWith("ASIS-Watch-") && it.name.endsWith(".apk") &&
                versionPattern.matches(it.name.removePrefix("ASIS-Watch-").removeSuffix(".apk"))
        } ?: throw MusicError("Скачайте APK часов ещё раз")

    private suspend fun verifiedFile(context: Context, update: AppUpdate, watch: Boolean,
                                     progress: (Int) -> Unit): File = withContext(Dispatchers.IO) {
        mutex.withLock {
            // Exporting a companion on a phone and installing a newer watch APK are distinct operations.
            if (watch && BuildConfig.IS_WATCH) invalidFile()
            if (!acceptTarget(update,watch || BuildConfig.IS_WATCH,BuildConfig.VERSION_CODE.toLong(),
                    BuildConfig.VERSION_NAME,BuildConfig.IS_WATCH)) invalidFile()
            try {
                val folder = File(context.cacheDir, if (watch) WATCH_DIRECTORY else DIRECTORY)
                if (!folder.isDirectory && !folder.mkdirs()) throw IOException()
                // Same filesystem, but outside FileProvider's read scope until verified.
                val part = File.createTempFile("asis-release-", ".apk", context.cacheDir)
                try {
                    fetch(update, part, progress)
                    currentCoroutineContext().ensureActive()
                    verifyArchive(context, part, update)
                    currentCoroutineContext().ensureActive()
                    val target = if (watch) File(folder, watchExportName(update.version))
                        else File(folder, "ASIS-${update.code}-${update.sha256.lowercase()}.apk")
                    if (!part.renameTo(target)) throw IOException()
                    folder.listFiles()?.filter { it != target && it.isFile && it.extension == "apk" }
                        ?.forEach { it.delete() }
                    target
                } finally {
                    part.delete()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: MusicError) {
                throw e
            } catch (_: IOException) {
                // Avoid showing/logging CDN URLs with temporary query parameters.
                throw MusicError("Не удалось скачать обновление. Проверьте сеть и свободное место.")
            }
        }
    }

    fun open(activity: Activity, file: File) {
        if (file.parentFile != File(activity.cacheDir, DIRECTORY) || !file.isFile) invalidFile()
        val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.updates", file)
        val install = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            activity.startActivity(install)
        } catch (_: android.content.ActivityNotFoundException) {
            throw MusicError("На устройстве не найден установщик APK.")
        } catch (_: SecurityException) {
            throw MusicError("Разрешите установку обновлений из ASIS в настройках Android.")
        }
    }
}
