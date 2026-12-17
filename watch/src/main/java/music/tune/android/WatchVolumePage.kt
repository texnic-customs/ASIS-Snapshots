package music.tune.android

import android.graphics.Color
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.FrameLayout
import kotlin.math.roundToInt

/** Dedicated adjustment panel. Here the bezel always follows the displayed action. */
internal class WatchVolumePage(
    ui: TuneUi, phone: Boolean, adjust: (Boolean) -> Unit, done: () -> Unit, val seeking:Boolean = false,
) : FrameLayout(ui.context) {
    private val ring = WatchFaceProgress(context)
    private val title = WatchLine(context, ui.display, Palette.accent).apply { label(if(seeking) "Перемотка" else "Громкость") }
    private val device = WatchLine(context, ui.strong, Palette.muted).apply {
        label(if (phone) "Телефон" else "Часы")
    }
    private val amount = WatchLine(context, ui.strong, Color.WHITE).apply {
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val hint = WatchLine(context, ui.regular, Palette.muted).apply { label("Поверните безель") }
    private fun button(ui: TuneUi, text: String, description: String, main: Boolean, action: () -> Unit) =
        WatchLine(context,ui.strong,if (main) Color.BLACK else Color.WHITE, textRatio = if (main) .43f else .61f).apply {
            label(text)
            contentDescription = description
            background = ui.touch(if (main) Palette.accent else 0xff232328.toInt(),500)
            isFocusable = true
            pressFeedback(.91f)
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                action()
            }
        }
    private val less = button(ui, if(seeking) "−3" else "−",if(seeking) "Назад на 3 секунды" else "Тише",false) { adjust(false) }
    private val more = button(ui, if(seeking) "+3" else "+",if(seeking) "Вперёд на 3 секунды" else "Громче",false) { adjust(true) }
    private val exit = button(ui, "Готово","Вернуться к плееру",true,done)

    init {
        setBackgroundColor(Color.BLACK)
        listOf(ring,title,device,amount,hint,less,more,exit).forEach { addView(it) }
    }

    fun updatePosition(ms:Long,total:Long) {
        amount.label(timeLabel(ms))
        hint.label(if(total>0) "из " + timeLabel(total) else "Нет длительности")
        ring.update(ms,total,Palette.accent,WatchSkin.RIBBON)
    }

    fun update(level: Int?) {
        val pct = level?.coerceIn(0,100)
        amount.label(if (pct == null) "···" else "$pct%")
        ring.update(pct?.toLong() ?: 0,100,Palette.accent,WatchSkin.CONTOUR)
    }

    override fun onMeasure(widthMeasureSpec: Int,heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(w,h)
        val side = minOf(w,h)
        fun View.fit(x: Float,y: Float = x) {
            measure(MeasureSpec.makeMeasureSpec((side*x).roundToInt(),MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec((side*y).roundToInt(),MeasureSpec.EXACTLY))
        }
        ring.fit(1f)
        title.fit(.63f,.105f)
        device.fit(.62f,.071f)
        less.fit(.222f)
        more.fit(.222f)
        amount.fit(.355f,.15f)
        hint.fit(.76f,.079f)
        exit.fit(.55f,.192f)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val side = minOf(width,height)
        fun View.center(x: Float, y: Float) {
            val l = ((this@WatchVolumePage.width - measuredWidth)/2f + side*(x-.5f)).roundToInt()
            val t = ((this@WatchVolumePage.height - measuredHeight)/2f + side*(y-.5f)).roundToInt()
            layout(l,t,l+measuredWidth,t+measuredHeight)
        }
        ring.center(.5f,.5f)
        title.center(.5f,.19f)
        device.center(.5f,.277f)
        less.center(.195f,.45f)
        more.center(.805f,.45f)
        amount.center(.5f,.45f)
        hint.center(.5f,.61f)
        exit.center(.5f,.787f)
    }
}
