package music.tune.android

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/** A single round surface. Local playback and the phone remote share the same controls. */
internal class WatchFace(context: Context, private val onAction: (Action) -> Unit) : FrameLayout(context) {
    enum class Action { MENU, MODE, WAVE, PREVIOUS, TOGGLE, NEXT, LIKE, SEARCH, LIKES, SEEK }

    data class State(
        val title: String = "",
        val artist: String = "",
        val cover: WatchArtwork? = null,
        val playing: Boolean = false,
        val liked: Boolean = false,
        val positionMs: Long = 0L,
        val durationMs: Long = 0L,
        val phone: Boolean = false,
        val busy: Boolean = false,
        val hint: String = "",
        val skin: WatchSkin = WatchSkin.RIBBON,
        val scrubbing: Boolean = false,
        val volumeHint: Int? = null,
    )

    private val ui = TuneUi(context)
    private var state = State()
    private var first = true
    private var accent = Palette.accent
    private val idle get() = state.title.isBlank()

    private val light = WatchFaceLight(context)
    private val progress = WatchFaceProgress(context)
    private val cover = WatchCoverView(context, tone = { color -> light.tone(color) }).apply {
        clipToOutline = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    }
    private val seekBadge = WatchSeekBadge(context).apply {
        bindAction { Action.SEEK }
        contentDescription = "Перемотка. Нажмите и поверните безель"
    }
    private val brand = ImageView(context).apply {
        setImageResource(R.drawable.asis_wordmark)
        scaleType = ImageView.ScaleType.FIT_CENTER
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private val menu = WatchFaceShortcut(context, true).apply {
        bindAction { Action.MENU }
        contentDescription = "Меню ASIS"
    }
    private val mode = WatchFaceShortcut(context, false).apply { bindAction { Action.MODE } }

    private val name = WatchLine(context, ui.display, Color.WHITE, marquee = true)
    private val artist = WatchLine(context, ui.strong, 0xffc7c3ca.toInt(), marquee = true)
    private val before = key { if (idle) Action.LIKES else Action.PREVIOUS }
    private val after = key { if (idle) Action.SEARCH else Action.NEXT }
    private val play = key { if (idle) Action.WAVE else Action.TOGGLE }.apply {
        background = ui.touch(accent, 500)
    }
    private val waiting = ProgressBar(context).apply {
        indeterminateTintList = ColorStateList.valueOf(Color.BLACK)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val heart = key { Action.LIKE }
    private val elapsed = WatchLine(context, ui.strong, 0xffd0cdd4.toInt())
    private val total = WatchLine(context, ui.strong, 0xffaba7b1.toInt())

    private fun key(action: () -> Action) =
        IconView(context, Symbol.PLAY, Color.WHITE).apply { bindAction(action) }

    private fun View.bindAction(action: () -> Action) {
        isFocusable = true
        pressFeedback(.88f)
        accessibilityDelegate = object : AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = Button::class.java.name
            }
        }
        setOnClickListener {
            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            onAction(action())
        }
    }

    init {
        setBackgroundColor(Color.BLACK)
        listOf(light, progress, brand, cover, seekBadge, menu, mode, name, artist, before, play, waiting, after,
            elapsed, heart, total).forEach { addView(it) }
        render(state)
    }

    private fun IconView.change(glyph: Symbol, color: Int, label: String) {
        if (contentDescription != label) contentDescription = label
        if (symbol == glyph && tint == color) return
        val animate = !first && symbol != glyph
        symbol = glyph
        tint = color
        if (animate) animateGlyph()
        invalidate()
    }

    fun render(state: State) {
        if (!first && state == this.state && accent == Palette.accent) return
        val last = this.state
        val switched = first || state.phone != last.phone || state.title != last.title ||
            state.artist != last.artist || state.cover != last.cover
        val refresh = first || Palette.accent != accent || state.skin != last.skin
        this.state = state
        if (refresh) {
            accent = Palette.accent
            play.background = ui.touch(accent, 500)
            light.style(accent, state.skin)
            brand.imageTintList = if (AppAccents.current == AppAccents.choices.first()) null
                else ColorStateList.valueOf(accent)
            cover.background = ui.shape(0xff211c25.toInt(), when (state.skin) {
                WatchSkin.PULSE, WatchSkin.ORBITS -> 500
                WatchSkin.CONTOUR -> 3
                else -> 9
            })
        }
        val home = idle
        if (switched || refresh || last.hint != state.hint || last.volumeHint != state.volumeHint) {
            mode.device(state.phone, accent)
            menu.device(false, accent)
            light.home(home)
            brand.visibility = if (home) VISIBLE else GONE
            val playerVisibility = if (home) GONE else VISIBLE
            cover.visibility = playerVisibility
            seekBadge.visibility = playerVisibility
            heart.visibility = playerVisibility
            elapsed.visibility = playerVisibility
            total.visibility = playerVisibility
            progress.visibility = playerVisibility
            val sides = if (home && state.phone) GONE else VISIBLE
            before.visibility = sides
            after.visibility = sides
            name.label(if (home) "Моя волна" else state.title)
            before.change(if (home) Symbol.HEART else Symbol.PREVIOUS, Color.WHITE,
                if (home) "Мне нравится" else "Предыдущий трек")
            after.change(if (home) Symbol.SEARCH else Symbol.NEXT, Color.WHITE,
                if (home) "Поиск" else "Следующий трек")
            if (first || state.cover != last.cover || home != last.title.isBlank()) {
                light.tone(Palette.lifted)
                cover.bind(if (home) null else state.cover, 200)
            }
            if (switched && !first && isShown && ValueAnimator.areAnimatorsEnabled()) {
                for (line in listOf(name, artist)) {
                    line.animate().cancel()
                    line.alpha = .55f
                    line.translationY = height * .018f
                    line.animate().alpha(1f).translationY(0f).setDuration(160).start()
                }
            }
        }
        if (switched || refresh || last.hint != state.hint || last.volumeHint != state.volumeHint || state.scrubbing != last.scrubbing ||
            (state.scrubbing && state.positionMs != last.positionMs)) {
            artist.setTextColor(if (state.scrubbing || state.volumeHint != null) accent else 0xffc7c3ca.toInt())
            artist.label(when {
                state.volumeHint != null -> "Громкость · ${state.volumeHint}%"
                home -> state.hint.ifBlank { if (state.phone) "ASIS на телефоне" else "ASIS на часах" }
                state.scrubbing -> timeLabel(state.positionMs) + " / " + timeLabel(state.durationMs)
                else -> state.artist.ifBlank { state.hint }
            })
        }
        if (first || last.busy != state.busy || last.playing != state.playing || switched) {
            val pause = !home && state.playing
            val loading = state.busy && !pause
            waiting.visibility = if (loading) VISIBLE else GONE
            play.isEnabled = !loading
            play.change(if (pause) Symbol.PAUSE else Symbol.PLAY,
                if (loading) Color.TRANSPARENT else Color.BLACK,
                when {
                    loading -> "Загрузка"
                    home -> "Включить Мою волну"
                    pause -> "Пауза"
                    else -> "Продолжить"
                })
        }
        if (!home) {
            heart.change(if (state.liked) Symbol.HEART_FILLED else Symbol.HEART,
                if (state.liked) accent else Color.WHITE,
                if (state.liked) "Убрать из любимых" else "Мне нравится")
            if (switched || last.positionMs / 1000 != state.positionMs / 1000)
                elapsed.label(timeLabel(state.positionMs))
            if (switched || last.durationMs != state.durationMs)
                total.label(if (state.durationMs > 0) timeLabel(state.durationMs) else "···")
            progress.update(state.positionMs, state.durationMs, accent, state.skin,
                playing = state.playing && !state.scrubbing && !state.busy)
        }
        first = false
    }

    /** All positions share the same inscribed square, also in a rectangular emulator window. */
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(w, h)
        val side = min(w, h).toFloat()
        fun View.fit(x: Float, y: Float = x) {
            measure(MeasureSpec.makeMeasureSpec((side*x).roundToInt(), MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec((side*y).roundToInt(), MeasureSpec.EXACTLY))
        }
        fun IconView.glyph(ratio: Float) {
            iconSize = (ratio * side / resources.displayMetrics.density).roundToInt()
        }
        light.fit(1f)
        progress.fit(1f)
        cover.fit(.26f)
        seekBadge.fit(.26f)
        brand.fit(.25f)
        menu.fit(.218f)
        mode.fit(.218f)
        name.fit(.826f, if (idle) .142f else .117f)
        artist.fit(.78f, if (idle) .086f else .084f)
        before.fit(.222f)
        after.fit(.222f)
        before.glyph(if (idle) .125f else .149f)
        after.glyph(if (idle) .125f else .149f)
        play.fit(if (idle) .266f else .245f)
        play.glyph(if (idle) .139f else .132f)
        waiting.fit(.131f)
        heart.fit(.224f, .195f)
        heart.glyph(.111f)
        elapsed.fit(.172f, .069f)
        total.fit(.172f, .069f)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val side = min(width, height)
        fun View.center(x: Float, y: Float) {
            val l = ((this@WatchFace.width - measuredWidth) / 2f + side*(x-.5f)).roundToInt()
            val t = ((this@WatchFace.height - measuredHeight) / 2f + side*(y-.5f)).roundToInt()
            layout(l,t,l + measuredWidth,t + measuredHeight)
        }
        light.center(.5f,.5f)
        progress.center(.5f,.5f)
        cover.center(.5f,.188f)
        seekBadge.center(.5f,.188f)
        brand.center(.5f,.207f)
        menu.center(.242f,.25f)
        mode.center(.758f,.25f)
        name.center(.5f,if (idle) .394f else .384f)
        artist.center(.5f,if (idle) .503f else .473f)
        val baseline = if (idle) .713f else .654f
        before.center(.242f,baseline)
        after.center(.758f,baseline)
        play.center(.5f,baseline)
        waiting.center(.5f,baseline)
        heart.center(.5f,.875f)
        elapsed.center(.304f,.843f)
        total.center(.696f,.843f)
    }

    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var originX = 0f
    private var originY = 0f
    private var dragging = false
    private var allowDrag = false

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        val dx = event.x - originX
        val dy = event.y - originY
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                originX = event.x
                originY = event.y
                dragging = false
                // Leave the left edge for the system back gesture.
                allowDrag = event.x > width * .10f
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> allowDrag = false
            MotionEvent.ACTION_MOVE -> if (allowDrag && !dragging &&
                maxOf(abs(dx),abs(dy)) > slop && (abs(dx) > abs(dy) || dy < 0)) {
                dragging = true
                val cancel = MotionEvent.obtain(event)
                cancel.action = MotionEvent.ACTION_CANCEL
                super.dispatchTouchEvent(cancel)
                cancel.recycle()
            }
            MotionEvent.ACTION_UP -> if (dragging && allowDrag) {
                dragging = false
                when {
                    -dy > height * .16f && -dy > abs(dx) * 1.25f -> onAction(Action.MENU)
                    !idle && abs(dx) > width * .18f && abs(dx) > abs(dy) * 1.25f ->
                        onAction(if (dx < 0) Action.NEXT else Action.PREVIOUS)
                }
                return true
            }
        }
        if (!dragging) super.dispatchTouchEvent(event)
        return true
    }
}

internal class WatchLine(context: Context, face: Typeface, color: Int, private val marquee: Boolean = false,
                         private val textRatio: Float = .79f) :
    TextView(context) {
    init {
        typeface = face
        setTextColor(color)
        gravity = Gravity.CENTER
        includeFontPadding = false
        isSingleLine = true
        ellipsize = if (marquee) TextUtils.TruncateAt.MARQUEE else TextUtils.TruncateAt.END
        marqueeRepeatLimit = 1
        isSelected = marquee
    }
    fun label(value: String) {
        if (text.toString() != value) text = value
    }
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val h = MeasureSpec.getSize(heightMeasureSpec)
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val target = h * textRatio
        if (h > 0) {
            val size = target.coerceAtLeast(1f)
            val widthAtSize = paint.measureText(text, 0, text.length) * size / paint.textSize.coerceAtLeast(1f)
            val scale = if (widthAtSize > w * .97f) (w * .97f / widthAtSize).coerceAtLeast(if (marquee) .79f else .7f) else 1f
            // A long line starts at the first letter. A centered marquee would cut off both ends.
            val align = if (marquee && widthAtSize * scale > w) Gravity.START or Gravity.CENTER_VERTICAL else Gravity.CENTER
            if (gravity != align) gravity = align
            if (textSize != size * scale) setTextSize(TypedValue.COMPLEX_UNIT_PX, size * scale)
        }
        super.onMeasure(widthMeasureSpec,heightMeasureSpec)
    }
}
