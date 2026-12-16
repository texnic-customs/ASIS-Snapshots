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
import androidx.core.graphics.PathParser
import kotlin.math.roundToInt

/** Dashboard viewBox 360 x 228. The end targets sit on the side mirrors. */
internal class SqCarView(private val ui: TuneUi, embedded: Boolean = false, select: (SqPoint) -> Unit) : FrameLayout(ui.context) {
    private lateinit var dashboard: SqDashboard
    private val labels = SqPoint.entries.map { point ->
        ui.line(point.name, 17, Color.WHITE, true).apply {
            gravity = Gravity.CENTER
            contentDescription = "${point.name} · ${point.title}"
            setAutoSizeTextTypeUniformWithConfiguration(11, 18, 1, TypedValue.COMPLEX_UNIT_DIP)
            isFocusable = true
            pressFeedback()
            setOnClickListener { select(point) }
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
    private var indicator = 2f
    private var motion: ValueAnimator? = null

    init {
        setWillNotDraw(false)
        background = ui.shape(if (embedded) 0x66000000 else 0xff121318.toInt(), 20)
        clipToOutline = true
    }

    fun setPoint(point: SqPoint?) {
        val index = point?.ordinal ?: -1
        if (index == active) return
        motion?.cancel()
        val previous = active
        active = index
        labels.forEachIndexed { i, v ->
            v.isSelected = i == active
            v.setTextColor(if (i == active) Color.BLACK else Color.WHITE)
        }
        if (index >= 0) {
            if (previous < 0 || !ValueAnimator.areAnimatorsEnabled()) {
                indicator = index.toFloat()
            } else motion = ValueAnimator.ofFloat(indicator, index.toFloat()).apply {
                duration = 190
                addUpdateListener {
                    indicator = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }
        invalidate()
    }

    override fun onDetachedFromWindow() {
        motion?.cancel()
        if (active >= 0) indicator = active.toFloat()
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val width = MeasureSpec.getSize(widthSpec)
        val height = resolveSize((width * 228f / 360f).roundToInt(), heightSpec)
        setMeasuredDimension(width, height)
        dashboard = SqDashboard(width, height, resources.displayMetrics.density)
        val spec = MeasureSpec.makeMeasureSpec(dashboard.touch, MeasureSpec.EXACTLY)
        labels.forEach { it.measure(spec, spec) }
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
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
            c.translate(dashboard.x(indicator), dashboard.y(indicator))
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
        labels.forEachIndexed { i, label ->
            val x = (label.left + label.right) / 2f
            val y = (label.top + label.bottom) / 2f
            paint.style = Paint.Style.FILL
            paint.color = if (active == i) accent else 0xff16181e.toInt()
            c.drawCircle(x,y,radius,paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = resources.displayMetrics.density * 1.5f
            paint.color = if (active == i) accent else 0xff717987.toInt()
            c.drawCircle(x,y,radius,paint)
        }
    }
}
