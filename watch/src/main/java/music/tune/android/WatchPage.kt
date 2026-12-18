package music.tune.android

import android.graphics.Color
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.roundToInt

/** Keep controls close to the middle of the dial and leave a scroll runway for the last item. */
internal class WatchPage(val ui: TuneUi, title: String) : ScrollView(ui.context) {
    var lyricControls = false
    val column = ui.column().apply { gravity = Gravity.CENTER_HORIZONTAL }
    private val diameter = minOf(resources.configuration.screenWidthDp, resources.configuration.screenHeightDp)
    val span = ui.dp((diameter * .805f).roundToInt())
    private val gap = ui.dp(5)

    init {
        isVerticalScrollBarEnabled = false
        isVerticalFadingEdgeEnabled = true
        setFadingEdgeLength(ui.dp(32))
        overScrollMode = OVER_SCROLL_NEVER
        setBackgroundColor(Color.BLACK)
        isFocusableInTouchMode = true
        column.setPadding(0, ui.dp((diameter * .135f).toInt()), 0, ui.dp((diameter * .31f).toInt()))
        addView(column, LayoutParams(-1,-2))
        val label = ui.text(title, 16, Palette.accent, true).apply {
            typeface = ui.display
            gravity = Gravity.CENTER
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        insert(label, (span * .81f).toInt(), 0, ui.dp(4))
        setOnScrollChangeListener { _, _, _, _, _ -> adjustEdges() }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        adjustEdges()
    }

    private fun adjustEdges() {
        val radius = height / 2f
        if (radius < 1f) return
        val middle = scrollY + radius
        val first = firstVisibleIndex(column.childCount, (middle - 1.5f * radius).toInt()) {
            column.getChildAt(it).bottom
        }
        for (i in first until column.childCount) {
            val item = column.getChildAt(i)
            if (item.top > middle + 1.5f * radius) break
            val delta = abs((item.top + item.bottom) / 2f - middle) / radius
            if (delta > 1.5f) continue
            val edge = ((delta - .47f) / .55f).coerceIn(0f,1f)
            val size = 1f - .22f * edge * edge
            item.scaleX = size
            item.scaleY = size
            item.alpha = 1f - .8f * edge * edge
        }
    }

    fun insert(v: View, width: Int = span, top: Int = gap, bottom: Int = 0) {
        column.addView(v, LinearLayout.LayoutParams(width, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = top
            bottomMargin = bottom
        })
    }

    fun note(value: String, size: Int = 13, color: Int = Palette.muted): TextView =
        ui.text(value, size, color).apply {
            gravity = Gravity.CENTER
            setLineSpacing(ui.dp(1).toFloat(), 1f)
            insert(this, (span*.92f).roundToInt())
        }

    fun row(label: String, icon: Symbol, detail: String = "", active: Boolean = false, run: () -> Unit): View {
        val tint = if (active) Color.BLACK else Palette.accent
        val row = ui.row().apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = ui.dp(44)
            setPadding(ui.dp(12),ui.dp(5),ui.dp(10),ui.dp(5))
            background = ui.touch(if (active) Palette.accent else 0xff1d1b20.toInt(), 28)
            addView(IconView(context,icon,tint), LinearLayout.LayoutParams(ui.dp(20),ui.dp(20)))
            addView(ui.column().apply {
                addView(ui.text(label, 13, if(active) Color.BLACK else Color.WHITE, true).apply {
                    typeface = ui.strong
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                })
                if (detail.isNotEmpty()) addView(ui.line(detail, 11, if(active) Color.BLACK else Palette.muted))
            }, LinearLayout.LayoutParams(0,-2,1f).apply { marginStart=ui.dp(8) })
            isFocusable = true
            contentDescription = listOf(label,detail).filter(String::isNotBlank).joinToString(", ")
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                run()
            }
        }
        insert(row)
        return row
    }
}
