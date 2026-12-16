package music.tune.android

import android.content.Intent
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Automatic checks run only while ASIS is being used. No periodic wakeups or access to the music account. */
internal class WatchUpdates(
    private val activity: ComponentActivity,
    private val settings: () -> Unit,
    private val player: () -> Unit,
    private val message: (String) -> Unit,
    private val screen: (String, () -> Unit, WatchPage.() -> Unit) -> WatchPage,
    private val showing: (WatchPage) -> Boolean,
    private val idle: () -> Boolean,
) {
    private val prefs = activity.getSharedPreferences("watch.update", 0)
    private val enabled get() = prefs.getBoolean("enabled", true)
    private val foreground get() = activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
    private var update: AppUpdate? = null
    private var check: Job? = null
    private var download: Job? = null
    private var pending = false
    private var awaitingPermission = false
    private var progress: TextView? = null
    private var panel: WatchPage? = null
    private var checked = false
    private var notice = ""
    private var offered = false
    val available get() = update != null || prefs.getLong("found",0) > BuildConfig.VERSION_CODE
    val label get() = if (available) "Есть новая версия" else "ASIS " + BuildConfig.VERSION_NAME

    fun observe() {
        activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                WatchInstaller.result.collect { result ->
                    if (result == null || !WatchInstaller.result.compareAndSet(result, null)) return@collect
                    if (result.confirmation != null) {
                        try {
                            activity.startActivity(result.confirmation)
                            return@collect
                        } catch (_: Exception) {
                            WatchInstaller.abandon(activity, result.id)
                            notice = "Часы не открыли установщик. Установите APK через телефон."
                        }
                    } else notice = result.message
                    pending = false
                    refresh()
                    if (!visible()) message(notice)
                }
            }
        }
    }

    fun onStart() {
        if (awaitingPermission) {
            awaitingPermission = false
            activity.lifecycleScope.launch {
                delay(300)
                if (visible() && foreground && permitted()) install(false)
                else {
                    notice = "Для установки дайте ASIS разрешение на часах."
                    refresh()
                }
            }
            return
        }
        if (!enabled || pending || download?.isActive == true || check?.isActive == true) return
        if (WatchUpdatePolicy.due(System.currentTimeMillis(),prefs.getLong("checked",0))) check(true)
    }

    private fun permitted() = runCatching { activity.packageManager.canRequestPackageInstalls() }.getOrDefault(false)
    private fun automatic(): Boolean {
        val metered = activity.getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered ?: true
        return Build.VERSION.SDK_INT >= 31 && foreground &&
            WatchUpdatePolicy.automatic(enabled, permitted(), metered, idle())
    }
    private fun visible() = panel?.let(showing) == true
    private fun refresh() { if (visible()) display() }
    fun open() {
        display()
        if (!checked && !pending && download?.isActive != true && check?.isActive != true) check(false)
    }

    private fun display() {
        progress = null
        panel = screen("Обновления",settings) {
            val release = update
            when {
                pending -> note("Ждём установщик часов")
                download?.isActive == true -> {
                    progress = note("Загрузка APK")
                    row("Отменить",Symbol.BACK) {
                        download?.cancel()
                        download = null
                        notice = "Загрузка отменена"
                        display()
                    }
                }
                check?.isActive == true -> note("Проверяем GitHub…")
                else -> {
                    note(if (release != null) "Доступна ASIS " + release.version
                        else if (checked && notice.isEmpty()) "Установлена последняя версия"
                        else "ASIS " + BuildConfig.VERSION_NAME)
                    if (release != null) row("Обновить",Symbol.DOWNLOAD,
                        "%.1f МБ".format(release.size / 1048576.0),active=true) { install(false) }
                    if (notice.isNotBlank()) note(notice)
                    row("Проверить",Symbol.DOWNLOAD_CIRCLE,"GitHub") { check(false) }
                    row("Автообновление",if (enabled) Symbol.CHECK_CIRCLE else Symbol.CIRCLE,
                        if (enabled) "Включено" else "Выключено") {
                        prefs.edit().putBoolean("enabled",!enabled).apply()
                        display()
                    }
                    note("Проверяем при открытии ASIS. Автоустановка только при безлимитном подключении и на паузе, если система разрешает.")
                }
            }
            row("К плееру",Symbol.BACK) { player() }
        }
    }

    private fun check(auto: Boolean) {
        if (check?.isActive == true || download?.isActive == true || pending) return
        notice = ""
        check = activity.lifecycleScope.launch {
            if (auto) delay(1500)
            if (auto && !foreground && !visible()) return@launch
            try {
                update = AppUpdates.check()
                checked = true
                prefs.edit().putLong("checked",System.currentTimeMillis())
                    .putLong("found",update?.archiveCode ?: 0L).apply()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                notice = (e as? MusicError)?.message ?: "Не удалось связаться с GitHub"
            }
            check = null
            if (visible()) display()
            else if (auto && enabled && update != null && notice.isEmpty()) {
                if (automatic()) install(true)
                else if (foreground && !offered) {
                    offered = true
                    if (idle()) display() else message("Новая версия ASIS в меню часов")
                }
            }
        }
        refresh()
    }

    private fun install(auto: Boolean) {
        val release = update ?: return
        if (download?.isActive == true || pending) return
        if (!auto && !permitted()) {
            val permission = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:" + activity.packageName))
            // Some Wear builds expose permission only through the system installer.
            if (runCatching { activity.startActivity(permission) }.isSuccess) {
                awaitingPermission = true
                return
            }
        }
        notice = ""
        download = activity.lifecycleScope.launch {
            try {
                val apk = UpdateInstaller.download(activity,release) { percent ->
                    activity.runOnUiThread { progress?.text = "Загрузка · $percent %" }
                }
                if (!foreground || (auto && !automatic()) || (!auto && !visible())) {
                    apk.delete()
                    notice = "Установка отложена"
                } else {
                    pending = true
                    WatchInstaller.install(activity,apk,release)
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                pending = false
                notice = (e as? MusicError)?.message ?: "Проверьте разрешение на установку приложений на часах."
            }
            download = null
            refresh()
            if (notice.isNotEmpty() && !visible() && foreground) message(notice)
        }
        refresh()
    }
}
