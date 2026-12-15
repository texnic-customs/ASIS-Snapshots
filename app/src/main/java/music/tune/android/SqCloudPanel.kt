package music.tune.android

import android.app.Dialog
import android.text.InputFilter
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID

/** Session scoped to this sheet. No token, URL, catalogue or playback state
 * enters SavedState, the main player queue, preferences or a network log. */
internal class SqCloudPanel(
    private val panel: ToolPanel,
    private val header: LinearLayout,
    private val authorised: () -> Boolean,
    private val clearPlayer: () -> Unit,
    private val playFile: (File, String) -> Unit,
) : LifecycleEventObserver {
    private val host = panel.host
    private val ui = panel.ui
    private val container = ui.column()
    private val status = ui.text("", 13, ui.palette.muted)
    private val progress = ui.line("", 14, ui.palette.accentText, true)
    private val loading = ui.row().apply {
        addView(progress, ui.weight())
        addView(ui.icon(Symbol.CLOSE, "Отменить загрузку") { cancelTransfer() })
        visibility = View.GONE
    }
    private val connect = ui.button("Закрытая подборка", true) {
        if (secret == null) prompt() else disconnect()
    }
    private var prompt: Dialog? = null
    private var secret: CharArray? = null
    private var active: Job? = null
    private var selected: File? = null
    private var closed = false
    private var serial = 0

    fun attach() {
        host.lifecycle.addObserver(this)
        header.addView(loading, ui.full(44))
        panel.list.addView(connect, ui.full())
        panel.list.addView(status, ui.full().apply { topMargin = ui.dp(6) })
        panel.list.addView(container, ui.full())
        resetStatus()
    }

    private fun resetStatus() {
        status.text = "По запросу · загружается только выбранная запись. В коллекцию она не добавляется."
    }

    private fun live() = !closed && panel.sheet.isShowing && authorised() &&
        host.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)

    override fun onStateChanged(source: LifecycleOwner, event: Lifecycle.Event) {
        if (event == Lifecycle.Event.ON_STOP || event == Lifecycle.Event.ON_DESTROY) {
            close()
            panel.sheet.dismiss()
        }
    }

    fun close() {
        if (closed) return
        closed = true
        host.lifecycle.removeObserver(this)
        prompt?.dismiss()
        prompt = null
        disconnect()
    }

    private fun cancelTransfer() {
        ++serial
        active?.cancel()
        active = null
        loading.visibility = View.GONE
        if (container.childCount == 0) {
            clearToken()
            resetStatus()
        }
    }

    private fun clearToken() {
        secret?.fill('\u0000')
        secret = null
        connect.isEnabled = true
        connect.text = "Закрытая подборка"
    }

    fun leaveTrack() {
        cancelTransfer()
        selected?.let {
            clearPlayer()
            it.delete()
        }
        selected = null
    }

    private fun disconnect() {
        leaveTrack()
        clearToken()
        container.removeAllViews()
        resetStatus()
    }

    private fun prompt() {
        if (!live() || prompt != null) return
        if (host.store.offline) {
            status.text = "Для доступа к подборке выключите офлайн-режим."
            return
        }
        val content = ui.column().apply { setPadding(ui.dp(18), ui.dp(16), ui.dp(18), ui.dp(20)) }
        val dialog = host.bottomSheet(content)
        prompt = dialog
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val input = EditText(host).apply {
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
            }
            imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            filters = arrayOf(InputFilter.LengthFilter(255))
            hint = "github_pat_…"
            contentDescription = "Токен GitHub для чтения подборки"
            textSize = 16f
            setTextColor(ui.palette.text)
            setHintTextColor(ui.palette.muted)
            background = ui.shape(ui.palette.lifted, 12)
            setPadding(ui.dp(14), 0, ui.dp(14), 0)
        }
        content.addView(ui.row().apply {
            addView(ui.text("Закрытая подборка", 20, bold = true), ui.weight())
            addView(ui.icon(Symbol.CLOSE, "Закрыть") { dialog.dismiss() })
        }, ui.full(48))
        content.addView(ui.text("Используйте личный fine-grained токен GitHub только для texnic-customs/ASIS-SQ с доступом Contents → Read-only. Токен действует здесь до закрытия «Эталонов SQ» или сворачивания приложения.", 14, ui.palette.muted),
            ui.full().apply { bottomMargin = ui.dp(14) })
        content.addView(input, ui.full(50))
        val feedback = ui.text("", 13, ui.palette.muted)
        content.addView(feedback, ui.full())
        fun open() {
            if (!live() || !dialog.isShowing) return
            val chars = CharArray(input.length())
            input.text.getChars(0, chars.size, chars, 0)
            input.text.clear()
            if (!SqCloudApi.tokenValid(chars)) {
                chars.fill('\u0000')
                feedback.text = "Проверьте формат токена GitHub."
                return
            }
            dialog.dismiss()
            secret = chars
            connect.isEnabled = false
            status.text = "Проверяю доступ к подборке…"
            start("Загрузка списка…") {
                val entries = SqCloudApi.catalog(chars)
                if (!live() || secret !== chars) return@start
                connect.isEnabled = true
                connect.text = "Отключить подборку"
                status.text = "Записей в подборке · " + entries.size + ". Нажмите на нужную для загрузки."
                entries.forEach { entry ->
                    container.addView(ui.row().apply {
                        minimumHeight = ui.dp(57)
                        setPadding(ui.dp(12), ui.dp(9), ui.dp(12), ui.dp(9))
                        isFocusable = true
                        background = ui.touch(ui.palette.lifted, 12)
                        addView(ui.column().apply {
                            addView(ui.text(entry.label, 15, bold = true), ui.full())
                            addView(ui.text(entry.subtitle, 12, ui.palette.muted), ui.full())
                        }, ui.weight())
                        addView(IconView(host, Symbol.PLAY, ui.palette.accentText),
                            LinearLayout.LayoutParams(ui.dp(21), ui.dp(21)))
                        setOnClickListener { fetch(entry) }
                    }, ui.full().apply { topMargin = ui.dp(6) })
                }
            }
        }
        content.addView(ui.button("Открыть список", true) { open() }, ui.full())
        input.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_DONE) { open(); true } else false
        }
        dialog.setOnDismissListener {
            input.text.clear()
            if (prompt === dialog) prompt = null
        }
        dialog.show()
        dialog.window?.setLayout(minOf(host.resources.displayMetrics.widthPixels, ui.dp(600)), -2)
        input.requestFocus()
    }

    private fun start(label: String, work: suspend (Int) -> Unit) {
        val generation = ++serial
        progress.text = label
        loading.visibility = View.VISIBLE
        active = host.lifecycleScope.launch(start = CoroutineStart.LAZY) {
            try {
                work(generation)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                if (live() && generation == serial) {
                    if ((error as? SqRequestError)?.revoked == true || container.childCount == 0) disconnect()
                    val note = (error as? SqRequestError)?.message ?: "Запись или список недоступны. Проверьте сеть и повторите."
                    status.text = note
                    host.toast(note)
                }
            } finally {
                if (generation == serial) {
                    loading.visibility = View.GONE
                    active = null
                }
            }
        }.also { it.start() }
    }

    private fun fetch(entry: SqRemoteTrack) {
        if (!live()) return
        val chars = secret ?: return
        if (host.store.offline) { host.toast("Выключите офлайн-режим"); return }
        leaveTrack()
        clearPlayer()
        start("0 % · " + entry.label) { generation ->
            val file = File(host.cacheDir, "sq-on-demand/" + UUID.randomUUID() + "." + entry.kind)
            try {
                SqCloudApi.download(entry, chars, file) { percent ->
                    progress.post {
                        if (live() && generation == serial && active != null) progress.text = "$percent % · " + entry.label
                    }
                }
                if (!live() || generation != serial || secret !== chars) return@start
                playFile(file, entry.label)
                selected = file
            } finally {
                if (selected != file) file.delete()
            }
        }
    }

    companion object {
        fun cleanCache(root: File) {
            val folder = File(root, "sq-on-demand")
            folder.mkdirs()
            folder.listFiles()?.forEach { if (it.isFile) it.delete() }
        }
    }
}
