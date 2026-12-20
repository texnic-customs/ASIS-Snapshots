package music.tune.android

import android.app.Dialog
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.view.Gravity
import android.view.View

internal fun WavePreferences.profileDescription(name: String?) = when {
    !enabled -> "Обучение отключено"
    !learn -> "Реакции не учитываются"
    !smart || name == null -> "Общий профиль"
    else -> name
}

internal class PlayerOutputLabel(private val host: MainActivity, private val ui: TuneUi, private val kind: View) {
    private val store = host.store
    private var nextRead = 0L
    private var local: BluetoothOutput? = null
    private var lastPc: PcRemoteState? = null
    private var dialog: Dialog? = null
    private var detail: (() -> Unit)? = null
    val line = ui.line("", 12, Palette.accent, true).apply {
        visibility = View.GONE
        gravity = Gravity.CENTER
        compoundDrawablePadding = ui.dp(3)
        setCompoundDrawables(BluetoothMark().apply { setBounds(0,0,ui.dp(12),ui.dp(16)) }, null, null, null)
        setOnClickListener { show() }
        addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) { dialog?.dismiss() }
        })
    }

    fun update(remote: PcRemoteState?) {
        val now = SystemClock.elapsedRealtime()
        if (now < nextRead && lastPc?.bluetoothName == remote?.bluetoothName &&
            lastPc?.waveProfile == remote?.waveProfile && lastPc?.sqProfile == remote?.sqProfile &&
            (lastPc == null) == (remote == null)) return
        nextRead = now + 1000
        val device = if (remote == null) store.bluetoothOutput() else null
        if (device != local || lastPc?.bluetoothName != remote?.bluetoothName) dialog?.dismiss()
        local = device
        lastPc = remote
        val name = device?.name ?: remote?.bluetoothName?.let { "ПК · $it" }
        kind.visibility = if (name == null) View.VISIBLE else View.GONE
        line.visibility = if (name == null) View.GONE else View.VISIBLE
        if (name != null && line.text != name) line.text = name
        detail?.invoke()
    }

    private fun show() {
        val remote = host.displayedPc
        val device = if (remote == null) store.bluetoothOutput() else null
        val name = device?.name ?: remote?.bluetoothName?.let { "ПК · $it" } ?: return
        if (device != local || lastPc?.bluetoothName != remote?.bluetoothName) return
        val body = ui.column().apply { val p = ui.dp(18); setPadding(p,p,p,p) }
        val sheet = host.bottomSheet(body, dark = true)
        fun row(label: String, action: (() -> Unit)? = null) = ui.text(label, 16, bold = true).apply {
            minHeight = ui.dp(52)
            gravity = Gravity.CENTER_VERTICAL
            if (action != null) {
                background = ui.touch()
                setTextColor(Palette.accent)
                isFocusable = true
                setOnClickListener { sheet.dismiss(); action() }
            }
            body.addView(this, ui.full())
        }
        row("Звук · $name") {
            if (remote == null) SoundSheet(host).show { } else host.pcRemotePanel()
        }
        val wave = row("", if (remote == null) ({ host.closePlayer(); host.openWavePreferences() }) else null)
        val access = remote == null && store.localRole() != null
        val sq = row("", if (access) ({ host.showHqAudio() }) else null)
        body.addView(ui.button("Готово") { sheet.dismiss() }, ui.full())
        detail = {
            val pc = lastPc
            if (pc != null) {
                wave.text = "Моя волна · " + (pc.waveProfile ?: "Нет данных")
                sq.text = "SQ · " + (pc.sqProfile ?: "Нет данных")
            } else {
                val uid = store.profile.value?.uid
                val key = uid?.let { store.tasteRoute(it) }
                val title = key?.let { store.preferences.getString("$it:name", null) ?: device?.name }
                wave.text = "Моя волна · " + store.wavePrefs().profileDescription(title)
                val route = store.sqDevice()
                sq.text = "SQ · " + when {
                    store.localRole() == null -> "Нет доступа"
                    store.preferences.getBoolean("pureAudio", false) -> "Чистый звук · обход обработки"
                    route == null -> "Выход не привязан"
                    !route.enabled || !route.effective().active -> "Выключено"
                    route.key != SqRouteDisplay.value?.key || route.effective() != SqScene.mix -> "Настройки не применены"
                    else -> route.bank.selected.name
                }
            }
        }
        detail?.invoke()
        dialog = sheet
        sheet.setOnDismissListener { detail = null; dialog = null }
        sheet.show()
        sheet.window?.setLayout(-1, -2)
    }

    private class BluetoothMark : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Palette.accent
            style = Paint.Style.STROKE
            strokeWidth = 1.6f
            strokeJoin = Paint.Join.ROUND
        }
        private val path = Path().apply {
            moveTo(1f, 4f); lineTo(10f, 11f); lineTo(6f, 15f)
            lineTo(6f, 1f); lineTo(10f, 5f); lineTo(1f, 12f)
        }
        override fun draw(canvas: Canvas) {
            canvas.save()
            canvas.scale(bounds.width()/12f, bounds.height()/16f)
            canvas.drawPath(path, paint)
            canvas.restore()
        }
        override fun setAlpha(alpha: Int) { paint.alpha = alpha }
        override fun setColorFilter(filter: ColorFilter?) { paint.colorFilter = filter }
        override fun getOpacity() = PixelFormat.TRANSLUCENT
    }
}
