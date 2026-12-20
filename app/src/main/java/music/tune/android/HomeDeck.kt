package music.tune.android

import android.annotation.SuppressLint
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import androidx.core.graphics.ColorUtils
import kotlin.math.abs
import kotlin.math.min

/** The cover and both lines travel together. The persistent mini-player owns transport. */
@SuppressLint("ViewConstructor")
internal class HomeDeck(
    private val activity: MainActivity,
    private val spec: HomeGeometry,
    launch: () -> Unit,
    open: () -> Unit
): FrameLayout(activity) {
    private val ui = activity.ui
    val signal = SignalArt(activity)
    private val compact = spec.compact
    private val head = spec.head
    private val gap = spec.gap
    private val artistHeight = spec.artistHeight
    private val titleHeight = spec.titleHeight
    private val space = spec.space
    private val side = spec.side
    private val at = spec.coverTop
    private val halo = if (spec.illustrated) GradientDrawable().apply {
        gradientType = GradientDrawable.RADIAL_GRADIENT
    } else null

    private fun placeHalo() {
        val stage = spec.stage
        val light = halo ?: return
        val deckWidth = spec.width - spec.rail
        val centerY = at + side / 2f
        light.setGradientCenter(.5f, centerY / stage)
        // The tint must fade out before either horizontal edge of the scrolling row.
        light.gradientRadius = ui.dp(minOf(side, centerY.toInt(), stage - centerY.toInt(),
            deckWidth / 2).coerceAtLeast(1)).toFloat()
    }

    private fun coverLight(tone: Int?) {
        if (halo == null) {
            signal.coverTone(tone)
            return
        }
        val theme = AsisThemes.find(spec.themeId).accent
        val color = if (tone == null) theme else ColorUtils.blendARGB(tone, theme, .36f)
        halo.colors = intArrayOf(ColorUtils.setAlphaComponent(color, 96),
            ColorUtils.setAlphaComponent(color, 64), ColorUtils.setAlphaComponent(color, 0))
    }

    private val face = ui.art(null,600,corner=7,tone=::coverLight).apply {
        background = ui.shape(ui.palette.lifted, if(compact) 10 else 14)
        clipToOutline = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        contentDescription = "Открыть плеер"
        isFocusable = true
        setOnClickListener { open() }
        pressFeedback(.97f)
    }
    private val name = ui.text("",32,ui.palette.text,true).apply {
        typeface = ui.display
        letterSpacing = -.014f
        gravity = Gravity.CENTER
        setPadding(ui.dp(5),0,ui.dp(5),0)
        if (spec.illustrated) setShadowLayer(ui.dp(4).toFloat(), 0f, ui.dp(1).toFloat(), 0xbb000000.toInt())
        setAutoSizeTextTypeUniformWithConfiguration(11,if(compact) 27 else 36,1,TypedValue.COMPLEX_UNIT_SP)
        isFocusable = true
        setOnClickListener {
            val item = track ?: return@setOnClickListener
            if (item.artists.any { it.id.isNotBlank() }) activity.openTrackArtist(item) else open()
        }
        pressFeedback(.985f)
    }
    private val title = ui.line("",16,ui.palette.muted,true).apply {
        gravity = Gravity.CENTER
        if (spec.illustrated) {
            setTextColor(0xe6ffffff.toInt())
            setShadowLayer(ui.dp(4).toFloat(), 0f, ui.dp(1).toFloat(), 0xbb000000.toInt())
        }
        setAutoSizeTextTypeUniformWithConfiguration(12,if(compact) 16 else 18,1,TypedValue.COMPLEX_UNIT_SP)
        setOnClickListener { open() }
        isFocusable = true
    }
    private val incoming = ui.art(null, 600, corner = 7).apply {
        background = ui.shape(ui.palette.lifted, if (compact) 10 else 14)
        visibility = INVISIBLE
    }
    private var sliding = false
    private var previewTrack: Track? = null

    fun slide(fraction: Float, neighbor: Track?) {
        if (fraction == 0f || neighbor == null || track == null || !isShown || dragging) {
            if (sliding) {
                sliding = false
                incoming.visibility = INVISIBLE
                face.translationX = 0f
            }
            return
        }
        if (!sliding) face.animate().cancel()
        sliding = true
        if (neighbor !== previewTrack) {
            previewTrack = neighbor
            incoming.bind(neighbor.artworkUri, 600)
        }
        val step = song.width.toFloat()
        face.translationX = fraction * step
        incoming.translationX = face.translationX + if (fraction < 0f) step else -step
        incoming.visibility = VISIBLE
    }

    private val song = FrameLayout(context).apply {
        visibility = GONE
        fun place(v:View,y:Int,w:Int,h:Int) {
            addView(v,LayoutParams(ui.dp(w),ui.dp(h),Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
                topMargin=ui.dp(y)
            })
        }
        val textStart = at+side+gap
        place(incoming,at,side,side)
        place(face,at,side,side)
        place(name,textStart,space,artistHeight)
        place(title,textStart+artistHeight+2,space,titleHeight)
    }
    private val idleCaption = ui.text("Моя волна", if (compact) 20 else 24, ui.palette.text, true).apply {
        typeface = ui.display
        gravity = Gravity.CENTER
        letterSpacing = -.018f
        setPadding(0, ui.dp(if (compact) 9 else 13), 0, 0)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        setOnClickListener { launch() }
    }
    private val captionSlot = ui.column().apply {
        gravity = Gravity.CENTER
        addView(idleCaption)
    }

    /** Replace just the idle caption. Never cover playback controls or block the first frame. */
    fun startupCredit(visible: Boolean) {
        if (visible && captionSlot.childCount == 1) {
            val credit = ui.startupMark(compact = true).apply {
                setOnClickListener { idleCaption.performClick() }
                contentDescription = "ASIS made by texnic customs. Включить Мою волну"
            }
            captionSlot.addView(credit,ui.full())
            idleCaption.visibility = GONE
        } else if (!visible && captionSlot.childCount > 1) {
            captionSlot.removeViewAt(1)
            idleCaption.visibility = VISIBLE
        }
    }

    private val idle = FrameLayout(context).apply {
        val button = ((spec.stage-head)*.43f).toInt().coerceIn(74,112)
        val stack = ui.column().apply {
            gravity = Gravity.CENTER
            addView(ui.icon(Symbol.PLAY,"Включить Мою волну", Color.BLACK,launch).apply {
                iconSize = button*44/100
                background = ui.touch(ui.palette.accent,button)
                decorateForWinter(activity.store.preferences)
            },android.widget.LinearLayout.LayoutParams(ui.dp(button),ui.dp(button)))
            addView(captionSlot,android.widget.LinearLayout.LayoutParams(-1,-2))
        }
        addView(stack, LayoutParams(-1, -2, Gravity.CENTER))
    }
    private var track:Track? = null
    private var go = 0
    private val slop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private var startX = 0f
    private var startY = 0f
    private var downTime = 0L
    private var dragging = false
    private var ignore = false

    init {
        // The procedural canvas is opaque. Illustrated themes supply their own
        // motion underneath this deck, without a second continuous draw loop.
        if (halo == null) {
            addView(signal,LayoutParams(-1,-1))
        } else {
            placeHalo()
            coverLight(null)
            background = halo
        }
        addView(idle,LayoutParams(-1,-1).apply { topMargin=ui.dp(head-8) })
        addView(song,LayoutParams(-1,-1))
    }

    fun bind(item:Track?) {
        val changed = item?.id != track?.id
        if (changed && dragging) { dragging=false; ignore=true }
        track = item
        idle.visibility = if(item==null) VISIBLE else GONE
        song.visibility = if(item!=null) VISIBLE else GONE
        if (item == null) {
            if (changed) face.bind(null,600)
            coverLight(null)
            return
        }
        val artists = item.artistText.ifBlank { item.album?.subtitle.orEmpty().ifBlank { "Исполнитель неизвестен" } }
        if (name.text != artists) {
            name.maxLines = if (artists.length>23 && ' ' in artists) 2 else 1
            name.text = artists
        }
        name.contentDescription = if (item.artists.any { it.id.isNotBlank() }) artists
            else "$artists, открыть плеер"
        title.text = item.title + if(item.explicit) "  Ⓔ" else ""
        face.bind(item.artworkUri,600)
        if (changed && !sliding) {
            if (activity.playbackMotion.enabled && isShown) move(go * width * .19f)
            settle()
            go = 0
        }
    }

    private fun move(delta:Float) {
        face.translationX=delta
        name.translationX=delta*.8f
        title.translationX=delta*.8f
    }

    private fun settle() {
        for (v in arrayOf(face,name,title)) {
            v.animate().cancel()
            if (!activity.playbackMotion.enabled || !isShown) v.translationX=0f
            else v.animate().translationX(0f).setDuration(208).setInterpolator(DecelerateInterpolator()).start()
        }
    }
    override fun onInterceptTouchEvent(e:MotionEvent): Boolean {
        if (e.actionMasked==MotionEvent.ACTION_DOWN) {
            startX=e.x
            startY=e.y
            downTime=e.eventTime
            dragging=false
            ignore=track==null || startY<ui.dp(head)
        }
        if (ignore) return false
        if (e.pointerCount>1) { ignore=true; return false }
        if (e.actionMasked==MotionEvent.ACTION_MOVE) {
            val dx=abs(e.x-startX)
            val dy=abs(e.y-startY)
            if(dy>slop && dy>dx) { ignore=true; return false }
            if(dx>slop && dx>dy*1.25f) {
                dragging=true
                parent.requestDisallowInterceptTouchEvent(true)
                for(v in arrayOf(face,name,title)) v.animate().cancel()
                return true
            }
        }
        return dragging
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e:MotionEvent):Boolean {
        if (!dragging) return super.onTouchEvent(e)
        val delta=e.x-startX
        when(e.actionMasked) {
            MotionEvent.ACTION_MOVE -> if(activity.playbackMotion.enabled) move(delta*.61f)
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_UP -> {
                dragging=false
                parent.requestDisallowInterceptTouchEvent(false)
                val velocity=delta*1000f/(e.eventTime-downTime).coerceAtLeast(1L)
                go=if(e.actionMasked==MotionEvent.ACTION_UP)
                    MiniSwipe.direction(delta,velocity,width.toFloat(),slop,resources.displayMetrics.density)
                else 0
                settle()
                if (go != 0) activity.skipDisplayed(go > 0)
            }
        }
        return true
    }
}

internal fun TuneUi.startupMark(compact: Boolean = false) = column().apply {
    val size = dp(if (compact) 32 else 88)
    gravity = Gravity.CENTER
    addView(android.widget.ImageView(context).apply {
        setImageResource(R.drawable.asis_mark)
        contentDescription = "ASIS"
    },android.widget.LinearLayout.LayoutParams(size,size))
    addView(text("made by texnic customs", 11, palette.muted).apply { gravity = Gravity.CENTER },full())
}
