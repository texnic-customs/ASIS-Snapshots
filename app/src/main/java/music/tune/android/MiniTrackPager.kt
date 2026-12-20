package music.tune.android

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.core.graphics.ColorUtils
import kotlin.math.abs

/**
 * The card, both controls, artwork and played area share one transform. Touch dispatch stays
 * with Android's real buttons until a drag wins, then intercept cancels the pressed child.
 */
@SuppressLint("ViewConstructor")
internal class MiniTrackPager(
    private val ui: TuneUi,
    private val openPlayer: () -> Unit,
    private val previous: () -> Unit,
    private val next: () -> Unit,
    private val like: () -> Unit,
    private val toggle: () -> Unit,
) : FrameLayout(ui.context) {
    var onSlide: ((Float, Track?) -> Unit)? = null
    var onAccent: ((Int?) -> Unit)? = null

    fun refreshAccent() = pages[1].publishColor()

    fun retint() = pages.forEach { it.retint() }

    private class Surface(ui: TuneUi) : LinearLayout(ui.context) {
        private var tint = 0xff292929.toInt()
        private var target = tint
        private var transition: ValueAnimator? = null
        private val darkness = 0xff0e0e0e.toInt()
        private val shade = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(tint, 0xff202020.toInt())).apply { cornerRadius = ui.dp(12).toFloat() }
        private val elapsed = Paint().apply { color = 0x1cffffff }
        var progress = 0f
            set(value) {
                if (field == value) return
                field = value
                invalidate()
            }

        init {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = shade
            clipToOutline = true
            setWillNotDraw(false)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (progress > 0f) canvas.drawRect(0f, 0f, width * progress, height.toFloat(), elapsed)
        }

        fun progressTint() {
            elapsed.color = if (AppAccents.current == AppAccents.base) 0x1cffffff
                else AppAccents.tint(0x55)
            invalidate()
        }

        private fun paintTint(color: Int) {
            tint = color
            shade.setColors(intArrayOf(color, ColorUtils.blendARGB(color, darkness, .31f)))
        }

        fun tone(value: Int) {
            val color = ColorUtils.blendARGB(value, 0xff181818.toInt(), .46f)
            if (target == color) return
            target = color
            transition?.cancel()
            if (!isShown || !ValueAnimator.areAnimatorsEnabled()) {
                paintTint(color)
                return
            }
            transition = ValueAnimator.ofArgb(tint, color).apply {
                duration = 245
                addUpdateListener { paintTint(it.animatedValue as Int) }
                start()
            }
        }

        override fun onDetachedFromWindow() {
            transition?.cancel()
            transition = null
            paintTint(target)
            super.onDetachedFromWindow()
        }
    }

    private inner class Page {
        val view = Surface(ui)
        var track: Track? = null
        private val art = ui.art(null, 200, corner = 6, tone = view::tone).apply {
            onSample = { if (pages[1] === this@Page) publishColor() }
        }

        fun publishColor() {
            if (!art.pending || art.average != null) onAccent?.invoke(art.average)
        }

        fun retint() {
            view.progressTint()
            if (heart.symbol == Symbol.HEART_FILLED) {
                heart.tint = ui.palette.accent
                heart.invalidate()
            }
        }
        private val title = TrackTitle(ui, 15, badgeSize = 12, onDark = true).apply {
            label.setSingleLine(true)
            label.ellipsize = android.text.TextUtils.TruncateAt.MARQUEE
            label.marqueeRepeatLimit = 3
        }
        private val artist = ui.line("", 13, 0xffd6d6d6.toInt()).apply {
            typeface = ui.display
            gravity = Gravity.CENTER
            setSingleLine(true)
            ellipsize = android.text.TextUtils.TruncateAt.MARQUEE
            marqueeRepeatLimit = 3
            setAutoSizeTextTypeUniformWithConfiguration(11, 13, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
        }
        private val buttonWidth = ui.dp(if ((ui.context as? MainActivity)?.carMode == true) 68 else 48)
        private val body = ui.row().apply {
            val inset = ui.dp(8)
            val artSize = ui.dp(42)
            val gap = ui.dp(4)
            setPaddingRelative(inset, 0, gap, 0)
            addView(art, LinearLayout.LayoutParams(artSize, artSize))
            addView(ui.column().apply {
                gravity = Gravity.CENTER
                // Match both control slots on the opposite side, so both lines sit over Search.
                setPaddingRelative(2 * buttonWidth + gap - inset - artSize, 0, 0, 0)
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                addView(title, LinearLayout.LayoutParams(-2,-2))
                addView(ui.space(3))
                addView(artist, ui.full())
            }, ui.weight())
            setOnClickListener { if (current()) openPlayer() }
            accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = "android.widget.Button"
                    info.isScrollable = true
                    info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
                    info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
                }

                override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean {
                    if (current()) when (action) {
                        AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> { switch(1); return true }
                        AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> { switch(-1); return true }
                    }
                    return super.performAccessibilityAction(host, action, args)
                }
            }
        }
        private val heart = ui.icon(Symbol.HEART, "Мне нравится") {
            if (current()) like()
        }.apply {
            iconSize = 23
            scrollX = -ui.dp(1) // Move just the glyph. Keep the full tap area.
        }
        private val transport = ui.icon(Symbol.PLAY, "Воспроизвести") {
            if (current()) toggle()
        }.apply { iconSize = 23 }

        init {
            view.addView(body, LinearLayout.LayoutParams(0, -1, 1f))
            view.addView(heart, LinearLayout.LayoutParams(buttonWidth, -1))
            view.addView(transport, LinearLayout.LayoutParams(buttonWidth, -1))
            view.visibility = INVISIBLE
        }

        fun selectLabel(selected: Boolean) {
            artist.isSelected = selected && ValueAnimator.areAnimatorsEnabled()
            title.label.isSelected = artist.isSelected
        }

        private fun current(): Boolean = pages[1] === this && track != null && requested == 0 && axis == 0

        private fun icon(button: IconView, glyph: Symbol, label: String, tint: Int, animate: Boolean) {
            val changed = button.symbol != glyph
            if (changed || button.tint != tint) {
                button.symbol = glyph
                button.tint = tint
                button.invalidate()
                if (changed && animate) button.animateGlyph()
            }
            if (button.contentDescription != label) {
                button.contentDescription = label
                button.tooltipText = label
            }
        }

        fun bind(item: Track?, active: Boolean, playing: Boolean, buffering: Boolean, liked: Boolean) {
            val same = item != null && track?.id == item.id
            val enabled = active && item != null
            if (!same || !active) view.progress = 0f
            track = item
            view.visibility = if (item != null) VISIBLE else INVISIBLE
            view.importantForAccessibility = if (enabled) IMPORTANT_FOR_ACCESSIBILITY_AUTO
                else IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            for (target in listOf(body, heart, transport)) {
                target.isFocusable = enabled
                target.isClickable = enabled
                target.isEnabled = enabled
            }
            title.bind(item)
            heart.visibility = if (canLike) VISIBLE else INVISIBLE
            val subtitle = if (computer) listOf("ПК", item?.artistText.orEmpty()).filter { it.isNotBlank() }.joinToString(" · ")
                else item?.artistText.orEmpty()
            if (artist.text != subtitle) artist.text = subtitle
            selectLabel(enabled && !covered)
            artist.visibility = if (artist.text.isBlank()) GONE else VISIBLE
            art.bind(item?.artworkUri, 200)
            body.contentDescription = item?.let {
                listOfNotNull(if (computer) "Пульт компьютера" else "Открыть плеер", it.title, it.artistText.takeIf(String::isNotBlank),
                    "Ненормативная лексика".takeIf { _ -> it.explicit },
                    "Личный трек".takeIf { _ -> PersonalSongs.personalId(it.id) },
                    "Без цензуры".takeIf { _ -> it.alternate && !PersonalSongs.personalId(it.id) },
                    "Каталог Tune".takeIf { _ -> it.catalog }).joinToString(", ")
            }
            icon(heart, if (liked) Symbol.HEART_FILLED else Symbol.HEART,
                if (liked) "Убрать из «Мне нравится»" else "Мне нравится",
                if (liked) ui.palette.accent else ui.palette.text, enabled && same)
            icon(transport, if (playing) Symbol.PAUSE else Symbol.PLAY,
                if (playing) "Пауза" else "Воспроизвести", ui.palette.text, enabled && same)
            transport.alpha = if (enabled && buffering) .63f else 1f
        }
    }

    var computer = false
    var canLike = true
    private val inset = ui.dp(16)
    private val gutter = ui.dp(8)
    private val slop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val density = resources.displayMetrics.density
    var covered = false
        set(value) {
            field = value
            pages.forEachIndexed { index, page ->
                page.selectLabel(!value && index == 1)
            }
        }

    private var pages: List<Page> = List(3) { Page() }
    private var index = -1
    private var downX = 0f
    private var downY = 0f
    private var axis = 0
    private var touching = false
    private var offset = 0f
    private var velocity: VelocityTracker? = null
    private var motion: ValueAnimator? = null
    private var requested = 0
    private val timeout = Runnable { requested = 0; settle(0f) }

    init {
        clipChildren = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        pages.forEach { page ->
            addView(page.view, LayoutParams(-1, -1, Gravity.CENTER).apply {
                leftMargin = inset
                rightMargin = inset
            })
        }
    }

    fun progress(positionMs: Long, durationMs: Long) {
        pages[1].view.progress = MiniSwipe.fraction(positionMs, durationMs)
    }

    fun bind(before: Track?, current: Track?, after: Track?, playing: Boolean = false, buffering: Boolean = false,
             likes: Set<String> = emptySet(), index: Int = -1) {
        val oldId = pages[1].track?.id
        val direction = MiniSwipe.rotation(pages[0].track?.id, oldId, pages[2].track?.id,
            current?.id, requested, this.index, index)
        val changed = oldId != current?.id || direction != 0
        this.index = index
        if (changed) {
            motion?.cancel()
            removeCallbacks(timeout)
            requested = 0
            if (touching) axis = 3
            pages = when (direction) {
                1 -> listOf(pages[1], pages[2], pages[0])
                -1 -> listOf(pages[2], pages[0], pages[1])
                else -> pages
            }
        }
        pages[1].bind(current, true, playing, buffering, current != null && current.id in likes)
        pages[0].bind(before, false, playing, buffering, before != null && before.id in likes)
        pages[2].bind(after, false, playing, buffering, after != null && after.id in likes)
        refreshAccent()
        if (changed) {
            val animate = direction != 0 && width > 0 && isShown && ValueAnimator.areAnimatorsEnabled()
            place(if (animate) (offset + direction * stride()).coerceIn(-stride(), stride()) else 0f)
            settle(0f)
        }
    }

    private fun stride() = MiniSwipe.stride(width, inset, gutter)

    private fun place(x: Float) {
        offset = x
        val step = stride()
        pages.forEachIndexed { i, page -> page.view.translationX = (i - 1) * step + x }
        onSlide?.invoke(if (step > 0) x / step else 0f, pages[if (x > 0f) 0 else 2].track)
    }

    private fun settle(target: Float) {
        motion?.cancel()
        if (offset == target || !ValueAnimator.areAnimatorsEnabled() || !isShown) {
            place(target)
            return
        }
        motion = ValueAnimator.ofFloat(offset, target).apply {
            duration = (120 + 145 * abs(offset - target) / stride()).toLong()
            interpolator = DecelerateInterpolator(1.45f)
            addUpdateListener { place(it.animatedValue as Float) }
            start()
        }
    }

    private fun switch(direction: Int) {
        if (requested != 0 || abs(direction) != 1) return
        val neighbor = pages[1 + direction].track
        if (neighbor != null) {
            requested = direction
            removeCallbacks(timeout)
            postDelayed(timeout, 520L)
            settle(-direction * stride())
        } else settle(0f)
        // Request immediately. If MediaController responds synchronously, bind() continues the
        // same motion with rotated views. A canceled animator never triggers another skip.
        if (direction > 0) next() else previous()
    }

    override fun onSizeChanged(w: Int, h: Int, oldW: Int, oldH: Int) {
        super.onSizeChanged(w, h, oldW, oldH)
        if (touching) axis = 3
        motion?.cancel()
        place(0f)
    }

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean = axis != 0

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent) = true

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_DOWN) {
            touching = true
            axis = if (requested == 0) 0 else 3
            if (axis == 0) {
                motion?.cancel()
                place(0f)
            }
            downX = event.x
            downY = event.y
            velocity?.recycle()
            velocity = VelocityTracker.obtain()
        }
        if (!touching) return super.dispatchTouchEvent(event)
        velocity?.addMovement(event)
        val dx = event.x - downX
        val dy = event.y - downY
        if (action == MotionEvent.ACTION_POINTER_DOWN) axis = 3
        if (action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_UP) {
            if (axis == 0 && maxOf(abs(dx), abs(dy)) > slop) {
                axis = if (abs(dx) > abs(dy)) 1 else 2
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            if (axis == 1) {
                val neighbor = pages[if (dx < 0f) 2 else 0].track != null
                place(MiniSwipe.offset(dx, stride(), neighbor))
            }
        }
        val handled = super.dispatchTouchEvent(event)
        if (action == MotionEvent.ACTION_CANCEL || action == MotionEvent.ACTION_UP) {
            val canceled = action == MotionEvent.ACTION_CANCEL
            val speed = velocity?.let { it.computeCurrentVelocity(1000); it.xVelocity } ?: 0f
            val gesture = axis
            clearTouch()
            if (gesture == 1 && !canceled) {
                val direction = MiniSwipe.direction(dx, speed, stride(), slop, density)
                if (direction != 0) switch(direction) else settle(0f)
            } else if (requested == 0 && gesture != 0) {
                settle(0f)
                if (!canceled && gesture == 2 && dy < -ui.dp(30)) openPlayer()
            }
        }
        return handled
    }

    private fun clearTouch() {
        touching = false
        axis = 0
        velocity?.recycle()
        velocity = null
        parent?.requestDisallowInterceptTouchEvent(false)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(timeout)
        motion?.cancel()
        motion = null
        requested = 0
        clearTouch()
        place(0f)
        super.onDetachedFromWindow()
    }
}
