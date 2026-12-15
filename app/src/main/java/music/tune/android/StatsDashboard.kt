package music.tune.android

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import androidx.core.graphics.ColorUtils
import java.text.NumberFormat
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

private val ruStats = Locale.forLanguageTag("ru-RU")
private fun formatStats(n: Number): String = NumberFormat.getIntegerInstance(ruStats).format(n)
private fun minutes(ms: Long): String = if (ms in 1..59999) "< 1" else formatStats(ms / 60000)
private fun tickLabel(days: Int?, i: Int) = when (days) {
    7 -> listOf("Пн","Вт","Ср","Чт","Пт","Сб","Вс")[i]
    30 -> (i+1).toString()
    365 -> listOf("Янв","Фев","Мар","Апр","Май","Июн","Июл","Авг","Сен","Окт","Ноя","Дек")[i]
    else -> "%02d:00".format(ruStats,i)
}

internal fun TuneUi.statsTabs(days: Int?, choose: (Int?) -> Unit) = row().apply {
    setPadding(dp(12),dp(10),dp(12),dp(8))
    listOf(1 to "День",7 to "Неделя",30 to "Месяц",365 to "Год",null to "Всё время").forEachIndexed { index, (span, name) ->
        val active = days == span
        addView(line(name,13,if(active) Color.BLACK else palette.text, true).apply {
            isSelected = active
            isFocusable = true
            gravity = Gravity.CENTER
            setAutoSizeTextTypeUniformWithConfiguration(9,14,1,TypedValue.COMPLEX_UNIT_SP)
            setPadding(dp(2),0,dp(2),0)
            background = touch(if(active) palette.accent else palette.panel, 11)
            setOnClickListener { if(!active) choose(span) }
            pressFeedback(.95f)
        },LinearLayout.LayoutParams(0,dp(43),listOf(.84f,1.12f,1.06f,.72f,1.33f)[index]).apply {
            if(index>0) marginStart=dp(4)
        })
    }
}

internal fun TuneUi.statsDashboard(days: Int?, data: ListeningSummary, likes: Int, saved: Int): View {
    val now = LocalDate.now()
    val period = when (days) {
        1 -> now.format(DateTimeFormatter.ofPattern("d MMMM",ruStats))
        7 -> "С " + now.minusDays(now.dayOfWeek.value - 1L).format(DateTimeFormatter.ofPattern("d MMMM",ruStats))
        30 -> now.format(DateTimeFormatter.ofPattern("LLLL yyyy",ruStats)).replaceFirstChar { it.uppercase() }
        365 -> now.year.toString() + " год"
        else -> "Вся история"
    }
    fun metric(value: String, description: String) = column().apply {
        setPadding(dp(13),dp(13),dp(10),dp(13))
        background = shape(palette.panel,14)
        addView(line(value,23,bold=true).apply {
            fontFeatureSettings="tnum"
            setAutoSizeTextTypeUniformWithConfiguration(13,23,1,TypedValue.COMPLEX_UNIT_SP)
        },full(30))
        addView(space(4))
        addView(line(description,13,palette.muted).apply {
            setAutoSizeTextTypeUniformWithConfiguration(10,14,1,TypedValue.COMPLEX_UNIT_SP)
        },full(21))
    }
    val pane = column().apply { setPadding(dp(13),dp(6),dp(13),dp(6)) }
    val grid = if (context.resources.configuration.screenWidthDp >= 660) 4 else 2
    fun metrics(entries: List<Pair<String,String>>) {
        entries.chunked(grid).forEach { group ->
            pane.addView(row().apply {
                group.forEachIndexed { index,(v,label) ->
                    addView(metric(v,label),weight().apply { if (index>0) marginStart=dp(7) })
                }
            },full().apply { topMargin=dp(7) })
        }
    }
    val peak = data.bars.indices.maxByOrNull { data.bars[it] } ?: 0
    pane.addView(column().apply {
        background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(
            ColorUtils.blendARGB(palette.panel, palette.accent, if(palette.light) .2f else .14f),palette.panel)).apply {
            cornerRadius=dp(18).toFloat()
        }
        setPadding(dp(16),dp(14),dp(16),dp(14))
        addView(line(period,14,palette.text,true))
        addView(line(minutes(data.duration)+" мин",38,palette.accentText,true).apply {
            fontFeatureSettings="tnum"
            gravity=Gravity.CENTER_VERTICAL
            setAutoSizeTextTypeUniformWithConfiguration(17,39,1,TypedValue.COMPLEX_UNIT_SP)
        },full(55))
        val label = line("",13,palette.text)
        if (data.count>0 && data.bars.isNotEmpty()) {
            addView(StatsBars(this@statsDashboard,days,data.bars,peak) { i ->
                label.text = tickLabel(days,i)+"  ·  "+minutes(data.bars[i])+" мин"
            },full(104))
            label.text = "Пик  ·  "+tickLabel(days,peak)+"  ·  "+minutes(data.bars[peak])+" мин"
        } else label.text = "Здесь появится график прослушиваний"
        addView(label,full().apply { topMargin=dp(6) })
    },full())
    metrics(listOf(
        formatStats(data.count) to "Прослушиваний", formatStats(data.uniqueTracks) to "Разных треков",
        formatStats(data.uniqueArtists) to "Исполнителей", formatStats(data.likedTracks) to "Треков из лайков",
        formatStats(data.waveCount) to "Из волн", formatStats((data.count-data.uniqueTracks).coerceAtLeast(0)) to "Повторов",
        formatStats(data.activeDays) to "Дней с музыкой", (data.peakHour?.let { tickLabel(null,it) } ?: "·") to "Любимое время"
    ))
    pane.addView(text("Коллекция сейчас",19,bold=true),full().apply { topMargin=dp(20);bottomMargin=dp(4) })
    metrics(listOf(formatStats(likes) to "Мне нравится",formatStats(saved) to "Скачано в ASIS"))
    pane.addView(text("Учитываются прослушивания от 20 секунд после окончания или смены трека. История хранится на этом устройстве, до 20 000 записей на аккаунт. Лайки и загрузки в коллекции показаны за всё время.",13,palette.muted).apply {
        setLineSpacing(dp(2).toFloat(),1f)
    },full().apply { topMargin=dp(12) })
    return pane
}

private class StatsBars(private val ui: TuneUi, private val period: Int?, private val values: List<Long>,
    private var selected: Int, private val pick: (Int) -> Unit): View(ui.context) {
    private val ink=Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign=Paint.Align.CENTER
        typeface=ui.strong
        textSize=ui.dp(11).toFloat()
    }
    private val top=values.maxOrNull()?.coerceAtLeast(1L) ?: 1L
    private val ticks = values.indices.filter {
        when(period) {
            7 -> true
            30 -> it in listOf(0,6,13,20,values.lastIndex)
            365 -> it in listOf(0,3,6,9,11)
            else -> it in listOf(0,6,12,18,23)
        }
    }.associateWith { tickLabel(period,it) }
    init {
        isClickable=true
        isFocusable=true
        contentDescription=values.indices.filter { values[it]>0 }.joinToString(", ") {
            tickLabel(period,it)+"  "+minutes(values[it])+" мин"
        }
    }
    private var hit = selected
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN || event.actionMasked == MotionEvent.ACTION_MOVE) {
            hit=(event.x*values.size/width.coerceAtLeast(1)).toInt().coerceIn(values.indices)
        }
        return super.onTouchEvent(event)
    }
    override fun performClick(): Boolean {
        super.performClick()
        selected=hit
        pick(selected)
        invalidate()
        return true
    }
    override fun onDraw(canvas: Canvas) {
        val step=width.toFloat()/values.size
        val half=minOf(step*.35f,ui.dp(16).toFloat())
        val bottom=(height-ui.dp(23)).toFloat()
        for ((i,time) in values.withIndex()) {
            val x=(i+.5f)*step
            val h=maxOf(ui.dp(3).toFloat(),(time.toDouble()/top*bottom).toFloat())
            ink.color=when {
                i==selected -> ui.palette.accent
                time==0L -> ColorUtils.setAlphaComponent(ui.palette.muted,68)
                else -> ColorUtils.setAlphaComponent(ui.palette.accent,138)
            }
            canvas.drawRoundRect(x-half,bottom-h,x+half,bottom,half,half,ink)
            val label=ticks[i] ?: continue
            val pad=ink.measureText(label)*.5f
            ink.color=ui.palette.muted
            canvas.drawText(label,x.coerceIn(pad,maxOf(pad,width-pad)),height-ui.dp(4).toFloat(),ink)
        }
    }
}
