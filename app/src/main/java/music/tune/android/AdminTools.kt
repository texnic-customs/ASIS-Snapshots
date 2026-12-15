package music.tune.android

import android.content.ClipData
import android.content.ClipboardManager
import android.media.AudioManager
import android.os.Build
import android.text.format.Formatter
import android.widget.Toast
import kotlinx.coroutines.Dispatchers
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
            refresh()
        }
    }
    panel.show()
    update()
}
