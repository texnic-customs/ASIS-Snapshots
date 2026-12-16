package music.tune.android

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import java.io.File

internal object WatchUpdatePolicy {
    const val PERIOD = 6L * 60 * 60 * 1000
    fun due(now: Long, checked: Long) = checked <= 0L || now < checked || now - checked >= PERIOD
    fun automatic(enabled: Boolean, allowed: Boolean, metered: Boolean, idle: Boolean) =
        enabled && allowed && !metered && idle
}

/** The receiver is private. Only the system installer gets our explicit callback token. */
class WatchInstallResult : BroadcastReceiver() {
    @Suppress("DEPRECATION")
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        if (id < 0 || intent.action != WatchInstaller.action(id)) return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            val confirmation = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
            if (confirmation != null) {
                WatchInstaller.result.value = WatchInstaller.Result(id, confirmation)
                return
            }
            WatchInstaller.abandon(context, id)
        }
        val text = when (status) {
            PackageInstaller.STATUS_SUCCESS -> "ASIS обновлён"
            PackageInstaller.STATUS_FAILURE_ABORTED -> "Установка отменена"
            PackageInstaller.STATUS_FAILURE_STORAGE -> "Освободите место на часах"
            PackageInstaller.STATUS_FAILURE_BLOCKED -> "Система запретила установку. Проверьте разрешение ASIS."
            else -> "Не удалось установить обновление. Повторите попытку или установите APK с телефона."
        }
        WatchInstaller.result.value = WatchInstaller.Result(id, message = text)
    }
}

internal object WatchInstaller {
    data class Result(val id: Int, val confirmation: Intent? = null, val message: String = "")
    val result = MutableStateFlow<Result?>(null)
    fun action(id: Int) = BuildConfig.APPLICATION_ID + ".WATCH_UPDATE." + id
    fun abandon(context: Context, id: Int) {
        runCatching { context.packageManager.packageInstaller.abandonSession(id) }
    }

    // Called only with a private APK just checked for digest, package, platform, version and signer.
    suspend fun install(context: Context, file: File, update: AppUpdate) =
        withContext(Dispatchers.IO) {
            require(BuildConfig.IS_WATCH && update.watch && file.length() == update.size)
            val installer = context.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                setAppPackageName(context.packageName)
                setSize(update.size)
                // This is always a self-update. The user either tapped Update or enabled
                // automatic updates. Android can still require confirmation via the receiver.
                if (Build.VERSION.SDK_INT >= 31 && context.packageManager.canRequestPackageInstalls()) {
                    setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                }
            }
            val id = installer.createSession(params)
            var committed = false
            try {
                installer.openSession(id).use { session ->
                    session.openWrite("base.apk", 0, update.size).use { out ->
                        file.inputStream().use { UpdateInstaller.copyChecked(it, out, update) }
                        session.fsync(out)
                    }
                    currentCoroutineContext().ensureActive()
                    val callback = Intent(context, WatchInstallResult::class.java).setAction(action(id))
                    val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                        (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                    val status = PendingIntent.getBroadcast(context, id, callback, flags)
                    session.commit(status.intentSender)
                    committed = true
                }
            } finally {
                if (!committed) abandon(context, id)
                file.delete()
            }
        }
}
