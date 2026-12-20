package music.tune.android

import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import android.util.TypedValue
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.SeekBar
import android.view.MotionEvent
import android.view.View
import androidx.core.graphics.PathParser
import kotlin.math.roundToInt

/** Dashboard viewBox 360 x 228. The end targets sit on the side mirrors. */
internal class SqCarView(private val ui: TuneUi, embedded: Boolean = false,
    onPreset: (SqPoint) -> Unit = {},
    private val beginDrag: () -> Unit = {},
    private val endDrag: (Boolean) -> Unit = {},
    select: (Int) -> Unit) : FrameLayout(ui.context) {
    private lateinit var dashboard: SqDashboard
    var anchors = listOf(1000, 500, 0, -500, -1000)
    private val labels = SqPoint.entries.map { point ->
        ui.line(point.name, 17, Color.WHITE, true).apply {
            gravity = Gravity.CENTER
            contentDescription = "${point.name} · ${point.title}"
            setAutoSizeTextTypeUniformWithConfiguration(11, 18, 1, TypedValue.COMPLEX_UNIT_DIP)
            isFocusable = true
            pressFeedback()
            setOnClickListener { onPreset(point); select(1000 - anchors[point.ordinal]) }
            this@SqCarView.addView(this)
        }
    }
    private val accent = ui.palette.accent
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val paths = HashMap<String, Path>()
    private val bodyPaint = LinearGradient(40f, 0f, 320f, 0f,
        intArrayOf(0xff272b35.toInt(),0xff565c69.toInt(),0xff252832.toInt(),0xff333842.toInt(),
            0xff252832.toInt(),0xff565c69.toInt(),0xff272b35.toInt()),
        floatArrayOf(0f,.065f,.2f,.5f,.8f,.935f,1f), Shader.TileMode.CLAMP)
    private val glass = LinearGradient(0f, 26f, 0f, 90f, 0xff303b4b.toInt(), 0xff10141a.toInt(), Shader.TileMode.CLAMP)
    private val fade = LinearGradient(0f, 183f, 0f, 228f, 0x0013151b, 0xff121318.toInt(), Shader.TileMode.CLAMP)
    private val glow = RadialGradient(0f,0f,45f, AppAccents.tint(0x8a), AppAccents.tint(0), Shader.TileMode.CLAMP)
    private var active = -1
    private var selectedPreset = -1
    private var indicator = 2f
    private var motion: ValueAnimator? = null

    // Retain native keyboard and accessibility range actions. Draw just the moving
    // loudspeaker, with its centre sharing the exact x axis of the five targets.
    private val speaker = object : SeekBar(ui.context) {
        private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
        }
        private val cone = Path().apply {
            moveTo(-10f,-3f); lineTo(-6f,-3f); lineTo(-1f,-8f); lineTo(-1f,8f)
            lineTo(-6f,3f); lineTo(-10f,3f); close()
        }
        private var dragOffset = 0f

        init {
            max = 2000
            progress = 1000
            keyProgressIncrement = 1
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            background = null
            progressDrawable = null
            thumb = null
            setOnSeekBarChangeListener(object : OnSeekBarChangeListener {
                override fun onStartTrackingTouch(bar: SeekBar?) = Unit
                override fun onStopTrackingTouch(bar: SeekBar?) = Unit
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) select(progress)
                }
            })
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            if (!isEnabled) return false
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    beginDrag()
                    parent.requestDisallowInterceptTouchEvent(true)
                    val diff = e.x - dashboard.speakerX(progress)
                    dragOffset = if (kotlin.math.abs(diff) < height / 2f) diff else 0f
                    isPressed = true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    isPressed = false
                    parent.requestDisallowInterceptTouchEvent(false)
                    if (e.actionMasked == MotionEvent.ACTION_CANCEL) {
                        endDrag(false)
                        return true
                    }
                }
                MotionEvent.ACTION_MOVE -> Unit
                else -> return true
            }
            val value = dashboard.positionAt(e.x - dragOffset)
            if (value != progress || active < 0) select(value)
            if (e.actionMasked == MotionEvent.ACTION_UP) {
                endDrag(true)
                performClick()
            }
            invalidate()
            return true
        }
        override fun performClick(): Boolean {
            super.performClick()
            return true
        }

        override fun onDraw(c: Canvas) {
            val x = dashboard.speakerX((indicator * 500).roundToInt())
            val k = height / 48f
            c.save()
            c.translate(x, height / 2f)
            c.scale(k, k)
            ink.style = Paint.Style.FILL
            ink.color = 0xff15161d.toInt()
            c.drawCircle(0f,0f,22f,ink)
            ink.color = if (active >= 0 || isPressed) accent else 0xff373b49.toInt()
            c.drawCircle(0f,0f,19f,ink)
            ink.color = if (active >= 0 || isPressed) Color.BLACK else Color.WHITE
            c.drawPath(cone,ink)
            ink.style = Paint.Style.STROKE
            ink.strokeWidth = 2f
            c.drawArc(-6f,-6f,6f,6f,-45f,90f,false,ink)
            c.drawArc(-10f,-10f,10f,10f,-45f,90f,false,ink)
            ink.color = 0xcaffffff.toInt()
            for (dir in -1..1 step 2) {
                if (x * dir + 34f * k > (if (dir > 0) width.toFloat() else 0f)) continue
                c.drawLine(27f * dir,-4f,31f * dir,0f,ink)
                c.drawLine(31f * dir,0f,27f * dir,4f,ink)
            }
            c.restore()
        }
    }
    init {
        addView(speaker)
        setWillNotDraw(false)
        background = ui.shape(if (embedded) 0x66000000 else 0xff121318.toInt(), 20)
        clipToOutline = true
    }

    fun setStep(step: Int) { speaker.keyProgressIncrement = step }

    fun setPosition(position: Int?, label: String, editing: SqPoint? = null) {
        speaker.progress = position ?: 1000
        speaker.contentDescription = "Положение сцены · " + label
        val index = position ?: -1
        val selected = editing?.ordinal ?: anchors.indexOf(1000 - index)
        if (selectedPreset != selected) {
            selectedPreset = selected
            labels.forEachIndexed { i, v ->
                v.isSelected = i == selected
                v.setTextColor(if (v.isSelected) Color.BLACK else Color.WHITE)
            }
            invalidate()
        }
        if (index == active) return
        motion?.cancel()
        val previous = active
        active = index
        if (index < 0) indicator = 2f
        else {
            if (previous < 0 || index % 500 != 0 || kotlin.math.abs(index-previous)<100 || !ValueAnimator.areAnimatorsEnabled()) {
                indicator = index / 500f
            } else motion = ValueAnimator.ofFloat(indicator, index / 500f).apply {
                duration = 190
                addUpdateListener {
                    indicator = it.animatedValue as Float
                    speaker.invalidate()
                    invalidate()
                }
                start()
            }
        }
        speaker.invalidate()
        invalidate()
    }

    override fun onDetachedFromWindow() {
        motion?.cancel()
        if (active >= 0) indicator = active / 500f
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val width = MeasureSpec.getSize(widthSpec)
        val height = resolveSize((width * 228f / 360f).roundToInt(), heightSpec)
        setMeasuredDimension(width, height)
        dashboard = SqDashboard(width, height, resources.displayMetrics.density)
        val spec = MeasureSpec.makeMeasureSpec(dashboard.touch, MeasureSpec.EXACTLY)
        labels.forEach { it.measure(spec, spec) }
        speaker.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(dashboard.speakerHeight, MeasureSpec.EXACTLY))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        speaker.layout(0, dashboard.speakerTop, dashboard.width, dashboard.speakerTop + dashboard.speakerHeight)
        labels.forEachIndexed { i, v ->
            val size = v.measuredWidth
            val x = dashboard.targetLeft(i)
            val y = dashboard.targetTop(i)
            v.layout(x,y,x+size,y+size)
        }
    }

    private fun path(c: Canvas, d: String, color: Long, stroke: Float = 0f, gradient: Shader? = null) {
        paint.style = if (stroke > 0) Paint.Style.STROKE else Paint.Style.FILL
        paint.strokeWidth = stroke
        paint.color = color.toInt()
        paint.shader = gradient
        c.drawPath(paths.getOrPut(d) { checkNotNull(PathParser.createPathFromPathData(d)) }, paint)
        paint.shader = null
    }

    private fun seat(c: Canvas, left: Float) {
        c.save()
        c.translate(left, 0f)
        path(c,"M-47,215 L-44,180 Q-42,165 -28,166 L28,166 Q42,165 44,180 L47,215 L42,235 H-42 Z",0xff090a0f)
        path(c,"M-43,216 L-40,183 Q-38,169 -26,170 H26 Q38,169 40,183 L43,216 Q0,202 -43,216 Z",0xff292c35)
        path(c,"M-32,202 L-28,181 Q-27,175 -17,175 H17 Q27,175 28,181 L32,202 Z",0xff1a1d25)
        path(c,"M-27,184 H27 M-28,191 H28 M-29,198 H29",0xff363944,1f)
        path(c,"M-39,195 Q-39,205 -27,205 H27 Q39,205 39,195",0xff565965,1f)
        path(c,"M-41,206 Q0,214 41,206 L44,232 H-44 Z",0xff353741)
        c.restore()
    }

    override fun onDraw(c: Canvas) {
        super.onDraw(c)
        val k = dashboard.scale
        if (k <= 0f || dashboard.touch == 0) return
        c.save()
        c.translate(dashboard.left, dashboard.top)
        c.scale(k,k)
        path(c,"M40,232 L46,96 Q55,16 77,-3 H283 Q305,16 314,96 L320,232 Z",0xffffffff,gradient=bodyPaint)
        path(c,"M63,96 L76,31 Q180,4 284,31 L297,96 Z",0xffffffff,gradient=glass)
        path(c,"M84,34 L159,22 L112,73 L75,85 Z M220,74 L261,28 L274,30 L240,75 Z",0x0bffffff)
        path(c,"M63,97 L76,31 Q180,4 284,31 L297,97 M62,36 Q180,-7 298,36",0x639aa4b7,1f)
        path(c,"M54,229 L59,100 Q180,69 301,100 L306,229 Z",0xff0e1016)
        path(c,"M58,92 Q180,51 302,92 V115 Q180,94 58,115 Z",0xff232734)
        path(c,"M62,109 Q180,87 298,109",0xff777e8d,1f)
        path(c,"M153,111 L158,87 H202 L207,111 Z",0xff12141b)
        path(c,"M165,95 H195 M165,100 H195",0xff444654,1.5f)
        path(c,"M163,111 L154,228 H206 L197,111 Z",0xff262933)
        path(c,"M173,121 H187 V141 H173 Z M167,154 H193 V189 H167 Z",0xff0d1016)
        path(c,"M177,122 H183 V129 H177 Z",0xff8c94a1)
        repeat(2) { i ->
            c.save()
            if (i == 1) c.scale(-1f,1f,180f,0f)
            path(c,"M53,90 L39,73 Q8,60 3,85 Q0,109 30,109 L56,101 Z",0xff373c4a)
            path(c,"M54,90 L39,73 Q11,60 4,83 M53,103 L48,226",0xff727988,1f)
            path(c,"M57,132 L56,187 L63,179 L65,125 Z",0xff383e4b)
            c.restore()
        }
        seat(c,103f)
        seat(c,257f)
        // Recessed wheel with a three-spoke hub.
        paint.style = Paint.Style.STROKE
        paint.color = 0xff545967.toInt()
        paint.strokeWidth = 7f
        c.drawCircle(103f,132f,24f,paint)
        paint.color = 0xff191c25.toInt()
        paint.strokeWidth = 4f
        c.drawCircle(103f,132f,24f,paint)
        path(c,"M80,127 L97,124 H109 L126,127 L124,132 L112,135 L106,154 H100 L94,135 L82,132 Z",0xff494e5d)
        paint.style = Paint.Style.FILL
        paint.color = 0xff222631.toInt()
        c.drawCircle(103f,131f,9f,paint)
        path(c,"M25,88 Q180,52 335,88",if (active < 0) 0x60ffffff else AppAccents.tint(0xa0).toLong(),1.7f)
        if (active >= 0) {
            c.save()
            c.translate(dashboard.x(indicator), (dashboard.projectedY(indicator) - dashboard.top) / k)
            paint.shader = glow
            paint.color = Color.WHITE
            paint.style = Paint.Style.FILL
            c.drawCircle(0f,0f,45f,paint)
            paint.shader = null
            c.restore()
        }
        paint.shader = fade
        paint.color = Color.WHITE
        paint.style = Paint.Style.FILL
        c.drawRect(0f,183f,360f,228f,paint)
        paint.shader = null
        c.restore()
        val radius = dashboard.touch * .42f
        labels.forEach { label ->
            val x = (label.left + label.right) / 2f
            val y = (label.top + label.bottom) / 2f
            paint.style = Paint.Style.FILL
            paint.color = if (label.isSelected) accent else 0xff16181e.toInt()
            c.drawCircle(x,y,radius,paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = resources.displayMetrics.density * 1.5f
            paint.color = if (label.isSelected) accent else 0xff717987.toInt()
            c.drawCircle(x,y,radius,paint)
        }
    }
}
