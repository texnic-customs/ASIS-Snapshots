package music.tune.android

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewTreeObserver
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.core.graphics.ColorUtils
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

internal object FoldRecommendation {
    fun number(index: Int) = (index + 1).toString().padStart(2, '0')

    fun caption(item: WheelItem): String {
        val card = item.card
        val seed = card?.seeds?.firstOrNull()?.substringBefore(':')
        return when {
            card?.kind == Kind.ALBUM || item.type == "ALBUM" || seed == "album" -> "Альбом"
            card?.kind == Kind.ARTIST || seed == "artist" -> "Артист"
            seed == "track" -> "Трек"
            card == null -> "Настройки"
            seed == "genre" -> "Жанр"
            item.title.contains("встрях", ignoreCase = true) -> "Для вас"
            seed == "mood" -> "Настроение"
            else -> "Волна"
        }
    }

    fun active(item: WheelItem, activeKey: String?) = !activeKey.isNullOrBlank() &&
        item.card?.kind == Kind.WAVE && item.card.id == activeKey
}

/** Independent vertical recommendation list inside the Fold home header.
 * Each card remains a fixed tap target while its contents react to selection. */
@SuppressLint("ViewConstructor")
internal class FoldWaveRail(
    private val ui: TuneUi,
    private val click: (WheelItem) -> Unit,
    private val seen: (WheelItem) -> Unit,
) : ScrollView(ui.context) {
    private val stack = ui.column()
    private var data = emptyList<WheelItem>()
    private var slots = emptyList<Slot>()
    private var slotHeight = 0
    private var artSide = 0
    private val visible = Rect()
    private var pendingReport = false
    private val report = Runnable {
        pendingReport = false
        if (isShown && windowVisibility == VISIBLE) {
            val first = firstVisibleIndex(slots.size, scrollY - stack.top) { slots[it].bottom }
            for (i in first until slots.size) {
                val slot = slots[i]
                if (stack.top + slot.top >= scrollY + height) break
                if (!slot.reported && slot.getLocalVisibleRect(visible) && visible.height() * 2 > slot.height) {
                    slot.reported = true
                    seen(slot.item)
                }
            }
        }
    }
    private var touching = false
    private val settle = Runnable {
        if (!touching && isAttachedToWindow && slots.isNotEmpty()) {
            val nearest = slots.minByOrNull { abs(it.top - scrollY) }?.top ?: 0
            if (abs(nearest - scrollY) > 1) smoothScrollTo(0, nearest)
        }
    }

    private val ancestorScroll = ViewTreeObserver.OnScrollChangedListener { scheduleReport() }

    init {
        isNestedScrollingEnabled = false
        isVerticalScrollBarEnabled = false
        isVerticalFadingEdgeEnabled = false
        overScrollMode = OVER_SCROLL_NEVER
        addView(stack, LayoutParams(-1, -2))
    }

    fun bind(items: List<WheelItem>, activeKey: String?) {
        visibility = if (items.isEmpty()) GONE else VISIBLE
        if (items != data) {
            data = items.toList()
            stack.removeAllViews()
            slots = data.mapIndexed { index, item ->
                Slot(item, index).also { stack.addView(it, ui.full()) }
            }
            scrollTo(0, 0)
            requestLayout()
        }
        for (slot in slots) slot.active(FoldRecommendation.active(slot.item, activeKey))
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        // ListView and pull-to-refresh would otherwise claim the first move
        // before ScrollView sees enough displacement to start its own drag.
        val finished = event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL
        touching = !finished
        removeCallbacks(settle)
        if (finished) postDelayed(settle, 140)
        if (!finished) parent?.requestDisallowInterceptTouchEvent(true)
        val handled = super.dispatchTouchEvent(event)
        if (finished || !handled) parent?.requestDisallowInterceptTouchEvent(false)
        return handled
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val available = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED)
            ui.dp(480) else MeasureSpec.getSize(heightMeasureSpec)
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val rows = homeRailRows(available, resources.displayMetrics.density)
        slotHeight = (available / rows).coerceAtLeast(1)
        artSide = minOf(slotHeight - ui.dp(20), (width * .235f).roundToInt())
            .coerceIn(ui.dp(44), ui.dp(66))
        for ((i, slot) in slots.withIndex()) slot.resize(slotHeight + if (i % rows < available % rows) 1 else 0)
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        prefetch()
    }

    override fun onScrollChanged(x: Int, y: Int, oldX: Int, oldY: Int) {
        super.onScrollChanged(x, y, oldX, oldY)
        if (!touching) {
            removeCallbacks(settle)
            postDelayed(settle, 140)
        }
        prefetch()
    }

    private fun prefetch() {
        val half = height * .5f
        if (half <= 0f || width <= 0) return
        val middle = scrollY + half - stack.top
        val pad = (slotHeight + 1) * 2
        val first = firstVisibleIndex(slots.size, scrollY - stack.top - pad) { slots[it].bottom }
        for (i in first until slots.size) {
            val slot = slots[i]
            if (stack.top + slot.top >= scrollY + height + pad) break
            val delta = slot.top + slot.height * .5f - middle
            if (abs(delta) <= half + slot.height * 1.65f) slot.loadCover()
        }
        scheduleReport()
    }

    private fun scheduleReport() {
        if (pendingReport || !isAttachedToWindow || slots.isEmpty()) return
        pendingReport = true
        postDelayed(report, 125)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        viewTreeObserver.addOnScrollChangedListener(ancestorScroll)
        scheduleReport()
    }

    override fun onDetachedFromWindow() {
        viewTreeObserver.removeOnScrollChangedListener(ancestorScroll)
        removeCallbacks(settle)
        removeCallbacks(report)
        pendingReport = false
        super.onDetachedFromWindow()
    }

    private inner class Slot(val item: WheelItem, index: Int) : FrameLayout(ui.context) {
        private val caption = FoldRecommendation.caption(item)
        private val card = item.card
        private val shake = item.title.contains("встрях", ignoreCase = true)
        private val picture = if (!shake && !card?.cover.isNullOrBlank())
            ui.art(null, 180, corner = 7, backdrop = false) else null
        private var bound = false
        var reported = false
        private var motion: ValueAnimator? = null
        private var amount = 0f
        private val shade = recommendationShade(ui, item, index, shake)
        private val mark = IconView(context, Symbol.CHECK, Color.BLACK).apply {
            iconSize = 14
            background = ui.shape(ui.palette.accent, 5)
            alpha = 0f
        }
        private val artwork = FrameLayout(context).apply {
            addView(recommendationArt(ui, item, index, shade, shake), LayoutParams(-1, -1))
            if (picture != null) addView(picture, LayoutParams(-1, -1))
            addView(mark, LayoutParams(ui.dp(21), ui.dp(21), Gravity.BOTTOM or Gravity.END))
        }
        private val title = ui.text(item.title, 17, ui.palette.text, bold = true).apply {
            typeface = ui.display
            val single = item.title.trim().let { it.length <= 16 && ' ' !in it }
            maxLines = if (single) 1 else 2
            setAutoSizeTextTypeUniformWithConfiguration(11, 17, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
            ellipsize = TextUtils.TruncateAt.END
            letterSpacing = -.022f
        }
        private val glow = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(
            AppAccents.tint(if (ui.palette.light) 0x58 else 0x42), AppAccents.tint(0x04)
        )).apply {
            cornerRadius = ui.dp(11).toFloat()
            setStroke(ui.dp(1), ColorUtils.setAlphaComponent(ui.palette.accentText, 158))
            alpha = 0
        }
        private val content = ui.row().apply {
            setPadding(ui.dp(8), ui.dp(3), ui.dp(8), ui.dp(3))
            val surface = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(
                ColorUtils.blendARGB(ui.palette.panel, shade, if (ui.palette.light) .11f else .14f),
                ui.palette.panel
            )).apply { cornerRadius = ui.dp(11).toFloat() }
            background = LayerDrawable(arrayOf(surface, glow))
            addView(artwork, LinearLayout.LayoutParams(0, 0))
            addView(ui.column().apply {
                addView(ui.row().apply {
                    addView(ui.line(FoldRecommendation.number(index), 12, ui.palette.accentText).apply {
                        typeface = Typeface.create("monospace", Typeface.BOLD)
                    })
                    addView(View(context).apply {
                        setBackgroundColor(ColorUtils.setAlphaComponent(ui.palette.muted, 128))
                    }, LinearLayout.LayoutParams(ui.dp(10), ui.dp(1)).apply {
                        marginStart = ui.dp(6)
                        marginEnd = ui.dp(6)
                    })
                    addView(ui.line(caption.uppercase(Locale.ROOT), 10, ui.palette.muted, bold = true).apply {
                        letterSpacing = .085f
                    }, ui.weight())
                }, ui.full())
                addView(ui.space(2))
                addView(title, ui.full())
            }, ui.weight().apply { marginStart = ui.dp(9) })
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }

        init {
            addView(content, LayoutParams(-1, -1, Gravity.CENTER_VERTICAL).apply {
                topMargin = ui.dp(3)
                bottomMargin = ui.dp(3)
            })
            render(0f)
            contentDescription = listOf(caption, item.title).joinToString(", ")
            isFocusable = true
            pressFeedback(.96f)
            setOnClickListener { click(item) }
        }

        fun resize(rowHeight: Int) {
            if (layoutParams.height != rowHeight) layoutParams = layoutParams.apply { height = rowHeight }
            val params = artwork.layoutParams
            if (params.width != artSide) {
                params.width = artSide
                params.height = artSide
                artwork.layoutParams = params
            }
        }

        private fun render(value: Float) {
            amount = value
            glow.alpha = (value * 255).roundToInt()
            content.scaleX = .98f + .02f * value
            content.scaleY = .98f + .02f * value
            mark.alpha = value
            mark.scaleX = .68f + .32f * value
            mark.scaleY = .68f + .32f * value
        }

        fun active(value: Boolean) {
            if (isSelected == value) return
            isSelected = value
            title.setTextColor(if (value) ui.palette.accentText else ui.palette.text)
            val target = if (value) 1f else 0f
            motion?.cancel()
            if (!isShown || !isLaidOut || !ValueAnimator.areAnimatorsEnabled()) {
                render(target)
                return
            }
            motion = ValueAnimator.ofFloat(amount, target).apply {
                duration = 220
                interpolator = DecelerateInterpolator()
                addUpdateListener { render(it.animatedValue as Float) }
                start()
            }
        }

        override fun onDetachedFromWindow() {
            motion?.cancel()
            render(if (isSelected) 1f else 0f)
            super.onDetachedFromWindow()
        }

        fun loadCover() {
            if (bound || picture == null) return
            bound = true
            picture.bind(card?.cover, 180)
        }
    }
}

private fun recommendationShade(ui: TuneUi, item: WheelItem, index: Int, shake: Boolean): Int {
    if (shake) return Color.BLACK
    if (item.card == null) return ui.palette.accent
    val source = parseHexColor(item.color ?: item.card.color)
    if (source != null) {
        val opaque = ColorUtils.setAlphaComponent(source, 255)
        val hsv = FloatArray(3)
        Color.colorToHSV(opaque, hsv)
        if (hsv[1] > .18f) {
            hsv[1] = hsv[1].coerceIn(.50f, .84f)
            hsv[2] = hsv[2].coerceIn(.78f, .97f)
            return Color.HSVToColor(hsv)
        }
    }
    return when (index % 5) {
        0 -> 0xfffd9251.toInt()
        1 -> 0xff52c5c6.toInt()
        2 -> 0xfffc6589.toInt()
        3 -> 0xff8e71ec.toInt()
        else -> 0xff74acff.toInt()
    }
}

/** A colored jacket stays behind network covers while loading and on errors. */
private fun recommendationArt(ui: TuneUi, item: WheelItem, index: Int, shade: Int, shake: Boolean): View {
    val seed = item.card?.seeds?.firstOrNull().orEmpty()
    val symbol = when {
        shake -> Symbol.SHUFFLE
        item.card == null -> Symbol.SETTINGS
        item.type == "ALBUM" -> Symbol.LIBRARY
        seed.startsWith("artist:") -> Symbol.MIC
        seed.startsWith("genre:") -> Symbol.MIC_MUSIC
        seed.contains("night") -> Symbol.MOON
        seed.contains("energ") -> Symbol.STATS
        else -> when (index % 3) {
            0 -> Symbol.WAVE
            1 -> Symbol.SPEAKER
            else -> Symbol.NOTE
        }
    }
    val dark = ColorUtils.calculateLuminance(shade) > .27
    val ink = if (shake) ui.palette.accent else if (dark) 0xff161418.toInt() else Color.WHITE
    return FrameLayout(ui.context).apply {
        background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(
            ColorUtils.blendARGB(shade, Color.WHITE, if (shake) 0f else .24f), shade,
            ColorUtils.blendARGB(shade, Color.BLACK, if (shake) .08f else .23f)
        )).apply { cornerRadius = ui.dp(7).toFloat() }
        clipToOutline = true
        addView(object : View(context) {
            private val path = Path()
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x28ffffff }
            override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
                val x = w.toFloat()
                val y = h.toFloat()
                path.rewind()
                path.moveTo(x * .22f, 0f)
                path.lineTo(x * .60f, 0f)
                path.lineTo(0f, y * .61f)
                path.lineTo(0f, y * .23f)
                path.close()
                path.moveTo(x, y * .55f)
                path.lineTo(x, y * .71f)
                path.lineTo(x * .73f, y)
                path.lineTo(x * .57f, y)
                path.close()
            }
            override fun onDraw(canvas: Canvas) = canvas.drawPath(path, paint)
        }, FrameLayout.LayoutParams(-1, -1))
        addView(IconView(context, symbol, ink).apply { iconSize = 31 }, FrameLayout.LayoutParams(-1, -1))
    }
}
