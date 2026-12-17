package music.tune.android

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.text.InputType
import android.text.format.Formatter
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.Switch
import android.widget.Toast
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun MainActivity.showAdminTools(refresh:()->Unit) {
    if (store.localRole()!=LocalRole.ADMIN) return
    val account=store.profile.value?.uid ?: return
    val panel=ToolPanel(this,"Администратор")
    val prefs=store.preferences
    val files=store.files
    fun permitted()=panel.sheet.isShowing && store.localRole()==LocalRole.ADMIN && store.profile.value?.uid==account
    fun alert(message:String) = Toast.makeText(this,message,Toast.LENGTH_SHORT).show()
    fun size(n:Long)=Formatter.formatFileSize(this,n)
    val audio=getSystemService(AudioManager::class.java)
    fun status():String {
        val (sound,songs,albums)=store.versions.activeCounts()
        val state=files.status.value.values
        val music=currentTrack()?.let { files.playingFormat(it.id) } ?: "нет данных"
        val rate=audio?.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE) ?: "?"
        return listOf(
            "ASIS "+BuildConfig.VERSION_NAME+" · "+BuildConfig.VERSION_CODE+" · Android "+Build.VERSION.RELEASE,
            "Источник · $music",
            currentTrack()?.let { track ->
                val duration = controller?.duration?.takeIf { it > 0 } ?: track.duration
                "ID ${track.id} · $duration мс · ${files.playingSource(track.id) ?: "источник не определён"}"
            } ?: "Трек не выбран",
            "Каталоги · " + store.versions.catalogSignature().split('|').joinToString(" / ") { it.take(10).ifBlank { "выкл." } },
            "Экономия трафика · " + (store.trafficLimit?.let { "до $it кбит/с" } ?: "выключена"),
            "Частота микшера по умолчанию · $rate Гц",
            "Режим волны · "+waveFormatModes.first { it.first==store.waveFormatMode }.second,
            "Pure Audio · "+if (prefs.getBoolean("pureAudio",false)) "включён" else "выключен",
            "Очередь плеера · "+(controller?.mediaItemCount ?: 0),
            "Загрузки · "+state.count { it.error==null }+" в очереди, "+state.count { it.error!=null }+" с ошибкой",
            "Каталог · $songs песен, $albums альбомов, $sound аудиоверсий",
            "Свободно · "+size(filesDir.usableSpace)
        ).joinToString("\n")
    }
    val diagnostics=panel.note(status())
    val detail=panel.note("Анализ памяти…")
    fun update() {
        if (!permitted()) return
        diagnostics.text=status()
        action {
            val count=files.diskUsage()
            val cache=files.streamCacheSize()
            val learned=withContext(Dispatchers.IO){ store.waveLearning(account).count }
            if (permitted()) detail.text="Сохранено · "+count.size+" записей, "+size(count.sumOf { it.second })+
                "\nАудиокэш · "+size(cache)+"\nСобытия обучения волны · "+learned
        }
    }
    fun command(label:String, work:suspend ()->String) {
        var running=false
        panel.row(label,icon=Symbol.SETTINGS) {
            if (!permitted() || running) return@row
            running=true
            action(onError={alert(it.take(160))}) {
                try {
                    val result=work()
                    if (permitted()) { alert(result);update();refresh() }
                } finally { running=false }
            }
        }
    }
    panel.row("Скопировать диагностику","Только показанные выше сведения, без токенов и адресов",Symbol.FILE) {
        if (permitted()) {
            val report=status()+"\n"+detail.text
            getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("Диагностика ASIS",report))
            alert("Отчёт скопирован")
        }
    }
    panel.row("Обновить показатели",icon=Symbol.STATS){ update() }
    if (ModerationAccess.enabled) {
        var opening = false
        panel.row("Модерация","Тексты и цензура",Symbol.BALLOON) {
            if (opening || !permitted()) return@row
            val encrypted = LocalGrants(prefs).envelope(account) ?: return@row
            fun stillOpen() = permitted() && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                ModerationAccess.current(store,account,encrypted)
            lifecycleScope.launch {
                opening = true
                try {
                    if (!stillOpen()) return@launch
                    val ticket = withContext(Dispatchers.IO) { ModerationAccess.session(store,account,encrypted) }
                    if (!stillOpen()) return@launch
                    if (ticket == null) {
                        alert("Вход в модерацию недоступен. Проверьте сеть или введите код заново")
                        return@launch
                    }
                    startActivity(Intent(Intent.ACTION_VIEW,Uri.parse(ModerationAccess.link(ticket)))
                        .addCategory(Intent.CATEGORY_BROWSABLE)
                        .addFlags(Intent.FLAG_ACTIVITY_NO_HISTORY or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS))
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    // Intent and networking errors may contain private data. Never forward their text.
                    if (stillOpen()) alert("Не удалось открыть модерацию. Проверьте подключение и повторите вход")
                } finally {
                    opening = false
                }
            }
        }
    }
    panel.section("Экономия трафика")
    val trafficKey = store.trafficKey(account)
    val saved = prefs.getInt(trafficKey, -DEFAULT_TRAFFIC_LIMIT)
    val enabled = Switch(this).apply {
        isChecked = saved > 0
        text = "Ограничивать битрейт"
        setTextColor(ui.palette.text)
        textSize = 16f
        switchPadding = ui.dp(8)
    }
    panel.list.addView(enabled, ui.full(54))
    val label = panel.note("Максимальный битрейт, кбит/с")
    val limit = EditText(this).apply {
        id = android.view.View.generateViewId()
        inputType = InputType.TYPE_CLASS_NUMBER
        setSingleLine()
        imeOptions = EditorInfo.IME_ACTION_DONE
        setTextColor(ui.palette.text)
        textSize = 17f
        setText(kotlin.math.abs(saved).toString())
        setSelectAllOnFocus(true)
        background = ui.shape(ui.palette.lifted, 12)
        setPadding(ui.dp(14), 0, ui.dp(14), 0)
    }
    label.labelFor = limit.id
    panel.list.addView(limit, ui.full(50))
    fun applyLimit(showFeedback: Boolean) {
        if (!permitted()) return
        val value = trafficSetting(limit.text.toString(), enabled.isChecked)
        if (value == null) {
            limit.error = "Введите целое число больше нуля"
            enabled.isChecked = store.trafficLimit != null
            return
        }
        limit.error = null
        prefs.edit().putInt(trafficKey, value).apply()
        files.updateNetworkPolicy(restart = true)
        diagnostics.text = status()
        if (showFeedback) alert(if (value > 0) "Лимит · $value кбит/с" else "Лимит сохранён. Экономия выключена")
    }
    enabled.setOnCheckedChangeListener { _, _ -> applyLimit(false) }
    limit.setOnEditorActionListener { _, action, _ ->
        if (action == EditorInfo.IME_ACTION_DONE) { applyLimit(true); true } else false
    }
    panel.list.addView(ui.button("Сохранить лимит", true) { applyLimit(true) }, ui.full().apply { topMargin = ui.dp(8) })
    panel.note("Действует при прослушивании, предзагрузке и скачивании. Приоритет выше «Только FLAC» и Pure Audio. Сохранённые файлы играют в исходном качестве. Для переменного битрейта учитываем данные сервиса или среднее по размеру файла.")
    panel.section("Звук и записи")
    panel.row("HQ Audio","Сцена, сигналы и профили",Symbol.SPEAKER){ if (permitted()) { panel.sheet.dismiss();showHqAudio() } }
    panel.row("Анализ скачанной музыки","Проверить форматы и открыть FLAC",Symbol.NOTE){ if (permitted()) showDownloadAudit() }
    panel.row("Текущий трек","Посмотреть формат или сменить запись",Symbol.PLAY) {
        if (!permitted()) return@row
        val track=currentTrack() ?: return@row alert("Сначала включите трек")
        choose(track.title,listOf("Параметры записи","Выбрать версию","Перезагрузить запись","Открыть меню трека")) {
            if (permitted()) when(it) {
                0 -> showRecordingDetails(track)
                1 -> chooseVersion(track)
                2 -> reloadVersion(track.id)
                3 -> trackMenu(track)
            }
        }
    }
    panel.section("Обслуживание")
    command("Обновить каталоги и привязки") {
        if(store.offline) "Включён офлайн-режим"
        else if(store.refreshVersions(forceCatalog=true)) "Каталоги проверены" else "Не все каталоги доступны"
    }
    command("Повторить неудачные загрузки") {
        val failed=files.status.value.values.filter { it.error!=null }.map { it.track }
        if (failed.isEmpty()) "Нет ошибок загрузки"
        else { files.enqueue(failed); "Запросов на повтор · "+failed.size }
    }
    command("Обновить данные коллекции") {
        if(store.offline) "Включён офлайн-режим"
        else { store.refreshAccount(); "Коллекция обновлена" }
    }
    panel.row("Очистить аудиокэш","Офлайн-музыка и личные файлы сохранятся",Symbol.TRASH) {
        tuneConfirm("Очистить временные записи?","Очистить") {
            if (permitted()) action { files.clearStreamCache();update();refresh() }
        }
    }
    panel.row("Сбросить обучение волны","Только локальная история подбора",Symbol.HISTORY) {
        tuneConfirm("Сбросить локальное обучение?","Сбросить","Лайки и статистика сохранятся.",destructive=true) {
            if(permitted()) { store.clearWaveLearning();update() }
        }
    }
    panel.row("Сбросить режимы звука","Выключить Pure и вернуть обычный подбор",Symbol.OUTPUT){
        if (permitted()) {
            store.waveFormatMode="any"
            store.disableHqAudio()
            update()
            refresh()
        }
    }
    panel.section("Приложение")
    panel.row("Журнал ошибок",icon=Symbol.FILE){ if(permitted()){panel.sheet.dismiss();adminOpenLog()} }
    panel.row("Очистить журнал",icon=Symbol.TRASH){
        tuneConfirm("Очистить журнал этой сессии?","Очистить") {
            if(permitted()) { adminClearLog();alert("Журнал очищен") }
        }
    }
    panel.row("Проверить обновления",icon=Symbol.DOWNLOAD){if(permitted()){panel.sheet.dismiss();adminCheckUpdates()} }
    panel.row("Заблокировать доступ","Закроет оба раздела до нового ввода кода",Symbol.LOCK){
        if(permitted()){
            store.lockLocalAccess()
            panel.sheet.dismiss()
            if (carMode) applyCarLayout() else refresh()
        }
    }
    panel.show()
    update()
}
