package music.tune.android

import android.Manifest
import android.content.ContentUris
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.view.Gravity
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.*

internal data class DeviceSong(val id: Long, val volume: String, val title: String, val artist: String) {
    val label: String get() = listOf(title,artist,when(volume) {
        "external_primary" -> "Внутренняя память"
        "external","" -> "Аудио Android"
        else -> "Накопитель $volume"
    }).filter { it.isNotBlank() && it != "<unknown>" }.joinToString(" · ")

    fun uri(): Uri {
        val source = if (Build.VERSION.SDK_INT >= 29 && volume.isNotBlank())
            MediaStore.Audio.Media.getContentUri(volume) else MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        return ContentUris.withAppendedId(source,id)
    }
}

internal class DeviceSongSelection(private val many: Boolean) {
    private val checked = linkedSetOf<DeviceSong>()
    val count get() = checked.size
    fun contains(song: DeviceSong) = song in checked
    fun select(song: DeviceSong, on: Boolean): Boolean {
        if (!on) checked.remove(song)
        else {
            if (!many) checked.clear()
            if (count >= ImportLimits.batch && song !in checked) return false
            checked.add(song)
        }
        return true
    }
    fun result() = checked.toList()
}

/** Separate, explicit local-audio fallback for head units without DocumentsUI.
 * Neither normal SAF requests nor a cancelled chooser ever prompt for this grant. */
internal class DeviceMusicPicker(private val host: MainActivity) {
    private data class Request(val uid: String, val many: Boolean, val deliver: (List<Uri>) -> Unit)
    private var pending: Request? = null
    private val permission = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO
        else Manifest.permission.READ_EXTERNAL_STORAGE
    private val grant = host.registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        val request = pending ?: return@registerForActivityResult
        if (allowed && valid(request)) show(request)
        else {
            host.toast("Без разрешения можно выбрать песню через файловый менеджер.")
            finish(request)
        }
    }

    init {
        host.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) { pending?.let { finish(it) } }
        })
    }

    private fun valid(req: Request) = pending === req && !host.isDestroyed && !host.isFinishing &&
        host.store.profile.value?.uid == req.uid

    private fun finish(req: Request, values: List<Uri> = emptyList()) {
        if (pending !== req) return
        val ok = valid(req)
        pending = null
        req.deliver(if (ok) values else emptyList())
    }

    fun open(many: Boolean, deliver: (List<Uri>) -> Unit) {
        val uid = host.store.profile.value?.uid
        if (pending != null) return deliver(emptyList())
        if (uid == null || host.isDestroyed || host.isFinishing || BuildConfig.IS_WATCH)
            return deliver(emptyList())
        val req = Request(uid,many,deliver)
        pending = req
        try {
            if (host.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) show(req)
            else grant.launch(permission)
        } catch (_: RuntimeException) {
            finish(req)
            host.toast("Не удалось открыть медиатеку Android.")
        }
    }

    private suspend fun page(after: Long): List<DeviceSong> = withContext(Dispatchers.IO) {
        val fields = mutableListOf(MediaStore.Audio.Media._ID, MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST, MediaStore.Audio.Media.DISPLAY_NAME)
        if (Build.VERSION.SDK_INT >= 29) fields.add(MediaStore.MediaColumns.VOLUME_NAME)
        val songs = mutableListOf<DeviceSong>()
        val id = MediaStore.Audio.Media._ID
        val cursor = host.contentResolver.query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            fields.toTypedArray(), "$id > ?", arrayOf(after.toString()), "$id ASC")
            ?: throw MusicError("Медиатека Android недоступна")
        cursor.use { c ->
            while (songs.size <= PAGE && c.moveToNext()) {
                currentCoroutineContext().ensureActive()
                val n = c.getLong(0)
                if (n <= after) continue
                val source = if (fields.size > 4) c.getString(4).orEmpty().take(80) else ""
                val name = c.getString(1)?.takeIf(String::isNotBlank) ?: c.getString(3) ?: "Аудио"
                songs.add(DeviceSong(n,source,name.take(180),c.getString(2).orEmpty().take(120)))
            }
        }
        songs
    }

    private fun show(req: Request) {
        val ui = host.ui
        val selection = DeviceSongSelection(req.many)
        val body = ui.column().apply { setPadding(ui.dp(15),ui.dp(10),ui.dp(15),ui.dp(10)) }
        val dialog = host.bottomSheet(body,scrollContent=false)
        val filter = EditText(host).apply {
            hint = "Поиск на странице"
            setTextColor(ui.palette.text)
            setHintTextColor(ui.palette.muted)
            setSingleLine()
        }
        val status = ui.text("",13,ui.palette.muted)
        body.addView(filter,ui.full(46))
        body.addView(status,ui.full())
        val list = ListView(host).apply {
            choiceMode = if (req.many) ListView.CHOICE_MODE_MULTIPLE else ListView.CHOICE_MODE_SINGLE
        }
        body.addView(list,LinearLayout.LayoutParams(-1,0,1f))
        val apply = ui.button("Выбрать",true) {
            if (valid(req)) {
                val result = selection.result().map(DeviceSong::uri)
                finish(req,result)
            }
            dialog.dismiss()
        }.apply { isEnabled = false }
        val back = ui.button("‹") {}.apply { contentDescription = "Предыдущая страница" }
        val next = ui.button("›") {}.apply { contentDescription = "Следующая страница" }
        body.addView(ui.row().apply {
            addView(back,LinearLayout.LayoutParams(ui.dp(46),ui.dp(46)))
            addView(apply,ui.weight().apply { marginStart = ui.dp(8);marginEnd = ui.dp(8) })
            addView(next,LinearLayout.LayoutParams(ui.dp(46),ui.dp(46)))
        },ui.full())
        var job: Job? = null
        var songs = emptyList<DeviceSong>()
        var shown = songs
        val starts = mutableListOf(-1L)
        val layout = if (req.many) android.R.layout.simple_list_item_multiple_choice else android.R.layout.simple_list_item_single_choice
        fun render() {
            val search = filter.text.toString().trim()
            shown = songs.filter { it.label.contains(search,ignoreCase=true) }
            list.clearChoices()
            list.adapter = object : ArrayAdapter<String>(host,layout,shown.map(DeviceSong::label)) {
                override fun getView(position:Int, reuse:android.view.View?, parent:android.view.ViewGroup):android.view.View {
                    return (super.getView(position,reuse,parent) as CheckedTextView).apply {
                        setTextColor(ui.palette.text)
                        checkMarkTintList = android.content.res.ColorStateList.valueOf(ui.palette.accent)
                        textSize = 14f
                        gravity = Gravity.CENTER_VERTICAL
                    }
                }
            }
            shown.forEachIndexed { index, song -> if (selection.contains(song)) list.setItemChecked(index,true) }
        }
        list.setOnItemClickListener { _,_,index,_ ->
            if (!selection.select(shown[index],list.isItemChecked(index))) {
                list.setItemChecked(index,false)
                host.toast("За один раз можно выбрать до ${ImportLimits.batch} файлов.")
            }
            apply.text = if (selection.count==0) "Выбрать" else "Выбрать · ${selection.count}"
            apply.isEnabled = selection.count>0
        }
        fun load() {
            job?.cancel()
            back.isEnabled = false
            next.isEnabled = false
            list.isEnabled = false
            status.text = "Открываю медиатеку Android…"
            job = host.action(onError = {
                back.isEnabled = starts.size>1
                status.text = "Нет доступа к аудио. Проверьте разрешение и подключение накопителя."
            }) {
                val rows = page(starts.last())
                if (!valid(req)) { dialog.dismiss();return@action }
                songs = rows.take(PAGE)
                status.text = if (songs.isEmpty()) "Нет аудио. Android мог ещё не добавить песни с USB в медиатеку."
                    else "Страница ${starts.size} · ${songs.size} записей. Видны только файлы, найденные Android."
                back.isEnabled = starts.size>1
                next.isEnabled = rows.size>PAGE
                list.isEnabled = true
                render()
            }
        }
        back.setOnClickListener { if (starts.size>1) { starts.removeAt(starts.lastIndex);load() } }
        next.setOnClickListener { songs.lastOrNull()?.let { starts.add(it.id);load() } }
        filter.doAfterTextChanged { render() }
        dialog.setOnDismissListener { job?.cancel(); finish(req) }
        dialog.show()
        dialog.window?.setLayout(-1,(host.window.decorView.height*.90f).toInt().takeIf { it>0 } ?: -1)
        load()
    }

    companion object { private const val PAGE = 500 }
}
