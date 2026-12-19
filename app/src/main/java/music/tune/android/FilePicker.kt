package music.tune.android

import android.app.Activity
import android.content.Intent
import android.net.Uri
import androidx.activity.result.contract.ActivityResultContracts

/** Many head units ship with a vendor file manager but without DocumentsUI. */
internal class FilePicker(
    private val host: MainActivity,
    private val multiple: Boolean,
    private val receive: (List<Uri>) -> Unit
) {
    private var busy = false
    private var owner: String? = null
    private fun finish(result: List<Uri>) {
        val valid = !busy || owner == host.store.profile.value?.uid
        busy = false
        owner = null
        if (!host.isDestroyed && !host.isFinishing) receive(if (valid) result else emptyList())
        else if (multiple) receive(emptyList())
    }
    private val picker = host.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data
        val items = if (result.resultCode == Activity.RESULT_OK && data != null) {
            runCatching {
                val choices = linkedSetOf<Uri>()
                data.data?.let { choices.add(it) }
                data.clipData?.let { group ->
                    for (n in 0 until minOf(group.itemCount, ImportLimits.batch + 1))
                        group.getItemAt(n).uri?.let { choices.add(it) }
                }
                choices.filter { it.scheme == "content" && !it.authority.isNullOrBlank() }
            }.getOrDefault(emptyList()).also {
                if (it.isEmpty()) host.toast("Файловый менеджер не дал доступ к файлу. Выберите другой.")
            }
        } else emptyList()
        if (items.size > ImportLimits.batch) {
            host.toast("Выберите не более 300 файлов")
            finish(emptyList())
        } else finish(if (multiple) items else items.take(1))
    }

    fun localAudio() {
        if (busy) return
        busy = true
        owner = host.store.profile.value?.uid
        host.deviceMusicPicker.open(multiple,::finish)
    }

    fun launch(types: Array<String>) {
        if (busy || host.isFinishing || host.isDestroyed) return
        busy = true
        owner = host.store.profile.value?.uid
        val mime = types.singleOrNull() ?: "*/*"
        val methods = listOf(Intent.ACTION_OPEN_DOCUMENT to mime, Intent.ACTION_GET_CONTENT to mime,
            Intent.ACTION_GET_CONTENT to "*/*").distinct()
        for ((action,type) in methods) {
            val intent = Intent(action).addCategory(Intent.CATEGORY_OPENABLE)
                .setType(type)
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, multiple)
                .putExtra(Intent.EXTRA_LOCAL_ONLY, true)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (types.size > 1 && action == Intent.ACTION_OPEN_DOCUMENT)
                intent.putExtra(Intent.EXTRA_MIME_TYPES, types)
            try {
                picker.launch(intent)
                return
            } catch (e: RuntimeException) {
                // ActivityNotFoundException, SecurityException or faulty OEM picker.
                host.recordPickerFailure(action.substringAfterLast('.'),e)
            }
        }
        if (mime=="audio/*" && !BuildConfig.IS_WATCH) {
            android.app.AlertDialog.Builder(host)
                .setTitle("Файловый менеджер недоступен")
                .setMessage("Можно выбрать песни, которые Android уже видит в своей медиатеке. Понадобится разрешение на чтение аудио.")
                .setNegativeButton("Отмена") { _,_ -> finish(emptyList()) }
                .setOnCancelListener { finish(emptyList()) }
                .setPositiveButton("Из медиатеки Android") { _,_ ->
                    if (owner == host.store.profile.value?.uid) host.deviceMusicPicker.open(multiple,::finish)
                    else finish(emptyList())
                }.show()
        } else {
            finish(emptyList())
            host.toast("Нет доступного выбора файлов. Установите или включите файловый менеджер.")
        }
    }
}

internal fun MainActivity.pickDocument(callback: (Uri?) -> Unit) =
    FilePicker(this, false) { callback(it.firstOrNull()) }
