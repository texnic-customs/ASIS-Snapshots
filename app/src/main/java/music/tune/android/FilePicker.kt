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
            receive(emptyList())
        } else receive(if (multiple) items else items.take(1))
    }

    fun launch(types: Array<String>) {
        if (host.isFinishing || host.isDestroyed) return
        for (action in listOf(Intent.ACTION_OPEN_DOCUMENT, Intent.ACTION_GET_CONTENT)) {
            val intent = Intent(action).addCategory(Intent.CATEGORY_OPENABLE)
                .setType(types.singleOrNull() ?: "*/*")
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, multiple)
                .putExtra(Intent.EXTRA_LOCAL_ONLY, true)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (types.size > 1 && action == Intent.ACTION_OPEN_DOCUMENT)
                intent.putExtra(Intent.EXTRA_MIME_TYPES, types)
            try {
                picker.launch(intent)
                return
            } catch (_: RuntimeException) {
                // ActivityNotFoundException, SecurityException or faulty OEM picker.
            }
        }
        receive(emptyList())
        host.toast("Нет доступного выбора файлов. Установите или включите файловый менеджер.")
    }
}

internal fun MainActivity.pickDocument(callback: (Uri?) -> Unit) =
    FilePicker(this, false) { callback(it.firstOrNull()) }
