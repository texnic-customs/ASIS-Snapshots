package music.tune.android

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.text.InputFilter
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

internal class SleepSheet(private val activity: MainActivity) {
    private val ui = TuneUi(activity)
    private val timer = activity.store.sleepTimer
    private val prefs = activity.store.preferences
    private val keyboard = activity.getSystemService(InputMethodManager::class.java)

    fun show(onDismiss: (Dialog) -> Unit): Dialog {
        val visible = Rect().also(activity.window.decorView::getWindowVisibleDisplayFrame)
        val density = activity.resources.displayMetrics.density
        val width = (visible.width() / density).roundToInt()
        val height = (visible.height() / density).roundToInt()
        val sideBySide = width >= 586 && width > height
        val sheetWidth = min(width, if (sideBySide) 680 else 434)
        val size = if (sideBySide) min(sheetWidth * 2 / 5, (height - 46).coerceAtLeast(186))
            else min(sheetWidth - 38, (height - 274).coerceIn(190, 284))
        val body = ui.column().apply {
            setPadding(ui.dp(18), ui.dp(10), ui.dp(18), ui.dp(20))
            setBackgroundColor(0xff0d0d10.toInt())
            isFocusableInTouchMode = true
        }
        val dialog = activity.bottomSheet(body, dark = true)
        val initial = timer.value
        val minutes = (if (initial.active) initial.minutes else prefs.getInt("sleepMinutes", 30))
            .coerceIn(1, SleepTimer.MAX_MINUTES)
        val dial = SleepDial(ui, minutes)
        val status = ui.text("", 14, Palette.muted).apply {
            fontFeatureSettings = "tnum"
            gravity = Gravity.CENTER
        }
        val field = EditText(activity).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            filters = arrayOf(InputFilter.LengthFilter(3))
            setSingleLine()
            setText(minutes.toString())
            gravity = Gravity.CENTER
            typeface = ui.display
            fontFeatureSettings = "tnum"
            includeFontPadding = false
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, size * .20f)
            setTextColor(Palette.text)
            contentDescription = "Ввести время в минутах"
            background = null
            setPadding(0, 0, 0, 0)
            setSelectAllOnFocus(true)
        }
        fun finishEditing() {
            body.requestFocus()
            keyboard?.hideSoftInputFromWindow(field.windowToken, 0)
        }
        field.setOnEditorActionListener { _, action, _ ->
            if (action != EditorInfo.IME_ACTION_DONE) false else {
                if (SleepTimer.parse(field.text.toString()) != null) finishEditing()
                true
            }
        }
        val unit = ui.line("мин", 14, Palette.muted, bold = true)
        val clock = FrameLayout(activity).apply {
            addView(dial, FrameLayout.LayoutParams(-1, -1))
            addView(ui.column().apply {
                gravity = Gravity.CENTER
                addView(field, ui.full((size * .27f).roundToInt()))
                addView(ui.row().apply {
                    gravity = Gravity.CENTER
                    addView(unit)
                    addView(IconView(activity, Symbol.EDIT, Palette.muted).apply { iconSize = 14 },
                        LinearLayout.LayoutParams(ui.dp(20), ui.dp(20)).apply { marginStart = ui.dp(4) })
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    setOnClickListener {
                        field.requestFocus()
                        field.selectAll()
                        keyboard?.showSoftInput(field, InputMethodManager.SHOW_IMPLICIT)
                    }
                }, ui.full(32))
            }, FrameLayout.LayoutParams(ui.dp(size * 44 / 100), -2, Gravity.CENTER))
        }
        val check = CheckBox(activity).apply {
            text = "До конца трека или выпуска"
            isChecked = if (initial.active) initial.afterTrack else prefs.getBoolean("sleepFinishItem", false)
            typeface = ui.strong
            textSize = 15f
            setTextColor(Palette.text)
            minHeight = ui.dp(50)
            gravity = Gravity.CENTER_VERTICAL
            buttonTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(Palette.accent, Palette.muted))
            setPadding(ui.dp(6), ui.dp(6), 0, ui.dp(6))
        }
        var sending = false
        fun submit(value: Int) {
            if (sending) return
            val player = activity.controller
            if (player == null || !player.isConnected) {
                activity.toast("Плеер ещё подключается")
                return
            }
            finishEditing()
            val wait = check.isChecked
            val args = Bundle().apply {
                putInt(SleepTimer.MINUTES, value)
                putBoolean(SleepTimer.FINISH_ITEM, wait)
            }
            val result = player.sendCustomCommand(SessionCommand(QueueItems.SLEEP, Bundle.EMPTY), args)
            sending = true
            result.addListener({
                sending = false
                if (runCatching { result.get().resultCode }.getOrNull() == SessionResult.RESULT_SUCCESS) {
                    if (value > 0) prefs.edit().putInt("sleepMinutes", value).putBoolean("sleepFinishItem", wait).apply()
                    if (dialog.isShowing) {
                        dialog.dismiss()
                        activity.toast(if (value > 0) "Таймер запущен на $value мин" else "Таймер выключен")
                    }
                } else if (dialog.isShowing) activity.toast("Не удалось изменить таймер")
            }, ContextCompat.getMainExecutor(activity))
        }
        val run = ui.button("Запустить", primary = true) {
            SleepTimer.parse(field.text.toString())?.let { submit(it) }
        }
        val off = ui.button("Отключить") { submit(0) }.apply {
            background = ui.touch(Palette.lifted, 22)
        }
        val controls = ui.column()
        controls.addView(ui.row().apply {
            addView(ui.text("Таймер сна", 23, bold = true), ui.weight())
            addView(ui.icon(Symbol.CLOSE, "Закрыть", Palette.muted) { dialog.dismiss() })
        }, ui.full())
        if (sideBySide) {
            body.addView(ui.row().apply {
                addView(clock, LinearLayout.LayoutParams(ui.dp(size), ui.dp(size)).apply { marginEnd = ui.dp(16) })
                addView(controls, ui.weight())
            }, ui.full())
        } else {
            body.addView(controls, ui.full())
            controls.addView(clock, LinearLayout.LayoutParams(ui.dp(size), ui.dp(size)).apply { gravity = Gravity.CENTER_HORIZONTAL })
        }
        controls.addView(status, ui.full())
        controls.addView(ui.space(10))
        controls.addView(check, ui.full())
        controls.addView(ui.space(10))
        controls.addView(ui.row().apply {
            addView(off, ui.weight().apply { marginEnd = ui.dp(8) })
            addView(run, ui.weight())
        }, ui.full())

        fun refresh() {
            val state = timer.value
            val value = SleepTimer.parse(field.text.toString())
            val remaining = SleepTimer.remaining(state, SystemClock.elapsedRealtime())
            if (value != null) dial.minute = value
            run.isEnabled = value != null
            run.alpha = if (run.isEnabled) 1f else .42f
            val title = if (state.active) "Изменить" else "Запустить"
            if (run.text != title) run.text = title
            off.visibility = if (state.active) View.VISIBLE else View.GONE
            status.setTextColor(if (state.active || value == null) Palette.accent else Palette.muted)
            val label = when {
                value == null -> "Введите от 1 до ${SleepTimer.MAX_MINUTES} минут"
                remaining != null -> "Осталось ${SleepTimer.countdown(remaining)}"
                state.afterTrack -> if (activity.currentTrack()?.isPodcastEpisode == true) "Доигрываем выпуск" else "Доигрываем трек"
                check.isChecked -> "Когда время истечёт, запись доиграет"
                else -> "По таймеру музыка остановится сразу"
            }
            if (status.text != label) status.text = label
        }
        field.doAfterTextChanged { refresh() }
        check.setOnCheckedChangeListener { _, _ -> refresh() }
        dial.onValue = { value ->
            if (field.hasFocus()) finishEditing()
            if (field.text.toString() != value.toString()) field.setText(value.toString())
        }
        val ticker = object : Runnable {
            override fun run() {
                refresh()
                if (timer.value.active) body.postDelayed(this, 500L)
            }
        }
        dialog.setOnDismissListener {
            body.removeCallbacks(ticker)
            onDismiss(dialog)
        }
        dialog.window?.apply {
            setWindowAnimations(R.style.TuneSheetAnimation)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        body.requestFocus()
        ticker.run()
        dialog.show()
        dialog.window?.setLayout(ui.dp(sheetWidth), -2)
        return dialog
    }
}

@SuppressLint("ViewConstructor")
private class SleepDial(ui: TuneUi, initial: Int) : View(ui.context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        typeface = ui.strong
        textAlign = Paint.Align.CENTER
    }
    private val accent = Palette.accent
    var onValue: (Int) -> Unit = {}
    var minute = initial
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    init {
        contentDescription = "Продолжительность в минутах"
        isFocusable = true
        isClickable = true
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width * .5f
        val cy = height * .5f
        val r = min(cx, cy) * .85f
        val angle = SleepTimer.angle(minute)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = r * .095f
        paint.color = 0xff303036.toInt()
        canvas.drawArc(cx - r, cy - r, cx + r, cy + r, SleepTimer.START, SleepTimer.SWEEP, false, paint)
        paint.color = accent
        canvas.drawArc(cx - r, cy - r, cx + r, cy + r, SleepTimer.START, angle - SleepTimer.START, false, paint)
        paint.style = Paint.Style.FILL
        paint.textSize = r * .107f
        for (value in 0..SleepTimer.MAX_MINUTES step 5) {
            val theta = Math.toRadians((SleepTimer.START + SleepTimer.SWEEP * value / SleepTimer.MAX_MINUTES).toDouble())
            val vx = cos(theta).toFloat() * r
            val vy = sin(theta).toFloat() * r
            val major = value % 30 == 0
            paint.color = if (value <= minute) AppAccents.tint(185) else 0xff5d5d64.toInt()
            paint.strokeWidth = r * if (major) .016f else .011f
            val start = if (major) .80f else .85f
            canvas.drawLine(cx + vx * start, cy + vy * start, cx + vx * .89f, cy + vy * .89f, paint)
            if (major) {
                paint.color = 0xffb7b7be.toInt()
                canvas.drawText(value.coerceAtLeast(1).toString(), cx + vx * .68f,
                    cy + vy * .68f - (paint.ascent() + paint.descent()) / 2f, paint)
            }
        }
        val theta = Math.toRadians(angle.toDouble())
        val x = cx + cos(theta).toFloat() * r
        val y = cy + sin(theta).toFloat() * r
        paint.color = AppAccents.tint(55)
        canvas.drawCircle(x, y, r * if (isPressed || isFocused) .17f else .132f, paint)
        paint.color = accent
        canvas.drawCircle(x, y, r * .098f, paint)
        paint.color = Color.BLACK
        canvas.drawCircle(x, y, r * .038f, paint)
    }

    private fun select(value: Int) {
        val next = value.coerceIn(1, SleepTimer.MAX_MINUTES)
        if (next / 5 != minute / 5) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        minute = next
        onValue(next)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val dx = event.x - width * .5f
        val dy = event.y - height * .5f
        val radius = hypot(dx, dy) / min(width, height)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (radius < .265f) return false
                parent?.requestDisallowInterceptTouchEvent(true)
                isPressed = true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                isPressed = false
                if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> Unit
            else -> return true
        }
        if (radius > .17f) select(SleepTimer.minutesAt(Math.toDegrees(atan2(dy, dx).toDouble()).toFloat(), minute))
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_DOWN -> select(minute - 1)
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_UP -> select(minute + 1)
            else -> return super.onKeyDown(keyCode, event)
        }
        return true
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = SeekBar::class.java.name
        info.rangeInfo = AccessibilityNodeInfo.RangeInfo.obtain(AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_INT,
            1f, SleepTimer.MAX_MINUTES.toFloat(), minute.toFloat())
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS)
        if (minute < SleepTimer.MAX_MINUTES) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
        if (minute > 1) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        when (action) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> select(minute + 1)
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> select(minute - 1)
            AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id -> {
                val progress = arguments?.getFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, Float.NaN)
                if (progress == null || !progress.isFinite()) return false
                select(progress.roundToInt())
            }
            else -> return super.performAccessibilityAction(action, arguments)
        }
        return true
    }
}
