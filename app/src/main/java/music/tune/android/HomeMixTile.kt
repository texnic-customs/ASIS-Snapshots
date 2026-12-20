package music.tune.android

import android.annotation.SuppressLint
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Layout
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.core.graphics.ColorUtils

/** Horizontal mixes. The cover is bound by the owner's existing lazy horizontal loader. */
@SuppressLint("ViewConstructor")
internal class HomeMixTile(private val ui: TuneUi, val item: WheelItem, index: Int) : FrameLayout(ui.context) {
    private val shake = item.title.contains("встрях", ignoreCase = true)
    private val card = item.card
    val cover: CoverView? = if (!shake && !card?.cover.isNullOrBlank())
        ui.art(null, 144, corner = 7, backdrop = false) else null
    private val border = ui.shape(Color.TRANSPARENT, 12)
    private val check = IconView(context, Symbol.CHECK, Color.BLACK).apply {
        iconSize = 14
        background = ui.shape(ui.palette.accent, 6)
        visibility = GONE
    }

    private val regularHeight: Int

    init {
        val width = when {
            resources.configuration.screenWidthDp < 365 -> 158
            resources.configuration.screenWidthDp < 600 -> 164
            else -> 172
        }
        regularHeight = width / 2 + 15
        layoutParams = LinearLayout.LayoutParams(ui.dp(width), ui.dp(regularHeight))
        clipToOutline = true
        val preset = inks[Math.floorMod(index, inks.size)]
        val source = parseHexColor(item.color ?: card?.color)
        val ink = if (shake) Color.BLACK else if (source != null &&
            ColorUtils.calculateLuminance(source) in 0.055..0.66) {
            ColorUtils.blendARGB(preset[0], ColorUtils.setAlphaComponent(source, 255), .32f)
        } else preset[0]
        val light = if (shake) ui.palette.accent else preset[1]
        background = if (shake) ui.shape(Color.BLACK, 12) else GradientDrawable(
            GradientDrawable.Orientation.BL_TR,
            intArrayOf(ColorUtils.blendARGB(ink, Color.BLACK, .70f),
                ColorUtils.blendARGB(ink, Color.BLACK, .32f), ink)
        ).apply { cornerRadius = ui.dp(12).toFloat() }

        val art = when {
            shake -> MixArt.BOLT
            item.type == "SETTING" -> MixArt.LEVELS
            else -> Math.floorMod(index, 4)
        }
        val print = MixArt(ui, art, light, ink)
        val picture = cover
        if (picture == null) {
            addView(print, LayoutParams(ui.dp(92), ui.dp(92), Gravity.TOP or Gravity.END).apply {
                topMargin = -ui.dp(10)
                marginEnd = -ui.dp(5)
            })
        } else {
            // Angled record sleeve with a second layer underneath. Its print is visible
            // before a cover arrives or when there is no connection, without another fetch.
            addView(View(context).apply {
                rotation = -8f
                background = ui.shape(ColorUtils.setAlphaComponent(light, 155), 7)
            }, LayoutParams(ui.dp(77), ui.dp(77), Gravity.TOP or Gravity.END).apply {
                marginEnd = -ui.dp(17)
                topMargin = ui.dp(10)
            })
            val sleeve = FrameLayout(context).apply {
                background = ui.shape(ColorUtils.blendARGB(ink, Color.BLACK, .48f), 7)
                clipToOutline = true
                rotation = 13f
                addView(print, LayoutParams(-1, -1))
                addView(picture, LayoutParams(-1, -1))
            }
            addView(sleeve, LayoutParams(ui.dp(77), ui.dp(77), Gravity.TOP or Gravity.END).apply {
                topMargin = ui.dp(5)
                marginEnd = -ui.dp(12)
            })
        }

        // Preserve the artwork's highlights while keeping the lower text line legible.
        addView(View(context).apply {
            background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(0x70000000, 0x22000000, Color.TRANSPARENT))
        }, LayoutParams(-1, ui.dp(57), Gravity.BOTTOM))

        val seed = card?.seeds?.firstOrNull().orEmpty()
        val category = when {
            shake || item.type == "SETTING" -> null
            item.type == "ALBUM" || card?.kind == Kind.ALBUM -> "Альбом"
            seed.startsWith("artist:") || card?.kind == Kind.ARTIST -> "Артист"
            seed.startsWith("track:") -> "Трек"
            seed.startsWith("genre:") -> "Жанр"
            seed.startsWith("mood:") -> "Настроение"
            card?.kind == Kind.PLAYLIST -> "Плейлист"
            else -> null
        }
        val title = item.title.trim().ifBlank { card?.title.orEmpty() }
        val labels = ui.row().apply {
            addView(check, LinearLayout.LayoutParams(ui.dp(21), ui.dp(21)).apply { marginEnd = ui.dp(5) })
            if (category != null) {
                addView(ui.line(category, 11, 0xe6ffffff.toInt(), bold = true).apply {
                    letterSpacing = .015f
                    setShadowLayer(ui.dp(2).toFloat(), 0f, 1f, 0x55000000)
                }, ui.weight())
            }
        }
        addView(labels, LayoutParams(ui.dp(width - 72), ui.dp(23), Gravity.TOP or Gravity.START).apply {
            marginStart = ui.dp(12)
            topMargin = ui.dp(8)
        })
        val caption = ui.text(title, 17, Color.WHITE, bold = true).apply {
            typeface = ui.display
            gravity = Gravity.START or Gravity.BOTTOM
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            letterSpacing = -.032f
            breakStrategy = android.graphics.text.LineBreaker.BREAK_STRATEGY_BALANCED
            hyphenationFrequency = Layout.HYPHENATION_FREQUENCY_NONE
            setShadowLayer(ui.dp(3).toFloat(), 0f, 1f, 0x88000000.toInt())
            val short = title.length < 14 && ' ' !in title
            if (short) maxLines = 1
            setAutoSizeTextTypeUniformWithConfiguration(11, if (short) 19 else 17, 1, TypedValue.COMPLEX_UNIT_SP)
        }
        addView(caption, LayoutParams(-1, -1, Gravity.BOTTOM or Gravity.START).apply {
            topMargin = ui.dp(32)
            marginStart = ui.dp(12)
            marginEnd = ui.dp(if (title.length < 11) 27 else 12)
            bottomMargin = ui.dp(10)
        })
        addView(View(context).apply { background = border }, LayoutParams(-1, -1))
        active(false)
        pressFeedback(.95f)
        isFocusable = true
        contentDescription = listOfNotNull(category, title).joinToString(", ")
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        for (i in 0 until childCount) getChildAt(i).importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    }

    fun fitFilter(reduction: Int) {
        // Keep the category and up to two lines of title even at the smallest size.
        val height = ui.dp((regularHeight - reduction).coerceAtLeast(72))
        if (layoutParams.height != height) {
            layoutParams.height = height
            requestLayout()
        }
    }

    fun active(on: Boolean) {
        isSelected = on
        check.visibility = if (on) VISIBLE else GONE
        border.setStroke(if (on) ui.dp(2) else 1, if (on) ui.palette.accent else 0x24ffffff)
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = "android.widget.Button"
        info.isSelected = isSelected
    }

    private companion object {
        // Saturated ground plus the contrasting highlight on its print.
        val inks = arrayOf(
            intArrayOf(0xff5634d7.toInt(), 0xffc7fb61.toInt()),
            intArrayOf(0xffdf365c.toInt(), 0xffffce62.toInt()),
            intArrayOf(0xff036f98.toInt(), 0xff6affdf.toInt()),
            intArrayOf(0xffbe4a14.toInt(), 0xffffeb6e.toInt()),
            intArrayOf(0xff413699.toInt(), 0xffff60b4.toInt()),
            intArrayOf(0xff007660.toInt(), 0xffb3ff77.toInt()),
            intArrayOf(0xff952b83.toInt(), 0xfff3b4ff.toInt()),
            intArrayOf(0xff254fa5.toInt(), 0xff89e4ff.toInt())
        )
    }

    /** Static vector prints in a 100 × 100 coordinate system. All paths and shaders are made
     * once, so a forced redraw during a fling does not allocate bitmaps or graphics objects. */
    private class MixArt(ui: TuneUi, private val shape: Int, bright: Int, ground: Int) : View(ui.context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val edge = ColorUtils.blendARGB(bright, Color.WHITE, .77f)
        private val shade = ColorUtils.blendARGB(bright, ground, .72f)
        private val metal = LinearGradient(16f, 21f, 79f, 83f,
            intArrayOf(shade, bright, edge, bright, shade, bright),
            floatArrayOf(0f, .24f, .36f, .47f, .68f, 1f), Shader.TileMode.CLAMP)
        private val face = LinearGradient(22f, 6f, 54f, 100f,
            intArrayOf(edge, bright, shade), null, Shader.TileMode.CLAMP)
        private val specular = LinearGradient(23f, 15f, 65f, 88f,
            intArrayOf(edge, ColorUtils.setAlphaComponent(edge, 5), edge), null, Shader.TileMode.CLAMP)
        private val base = ColorUtils.setAlphaComponent(shade, 175)
        private val form = Path().apply {
            when (shape) {
                BOLT -> {
                    moveTo(55f, 12f); lineTo(86f, 12f); lineTo(57f, 43f)
                    lineTo(83f, 43f); lineTo(14f, 93f); lineTo(40f, 58f)
                    lineTo(17f, 58f); close()
                }
                FLOW -> {
                    moveTo(8f, 54f)
                    cubicTo(24f, -23f, 43f, 103f, 54f, 51f)
                    cubicTo(62f, 10f, 80f, 2f, 94f, 40f)
                    cubicTo(95f, 59f, 85f, 61f, 80f, 48f)
                    cubicTo(70f, 25f, 69f, 93f, 47f, 82f)
                    cubicTo(33f, 78f, 26f, 31f, 20f, 64f)
                    cubicTo(16f, 81f, 4f, 74f, 8f, 54f)
                    close()
                }
                STAR -> {
                    moveTo(50f, 50f)
                    cubicTo(46f, 37f, 47f, 24f, 61f, 7f)
                    quadTo(63f, 31f, 79f, 38f)
                    quadTo(62f, 34f, 50f, 50f)
                    close()
                }
                else -> Unit
            }
        }
        private val crest = Path().apply {
            when (shape) {
                BOLT -> {
                    moveTo(55f, 12f); lineTo(86f, 12f); lineTo(45f, 49f); lineTo(17f, 58f); close()
                    moveTo(45f, 49f); lineTo(83f, 43f); lineTo(14f, 93f); close()
                }
                FLOW -> {
                    moveTo(11f, 54f)
                    cubicTo(24f, -15f, 43f, 111f, 57f, 51f)
                    cubicTo(62f, 20f, 80f, 7f, 91f, 40f)
                }
                STAR -> {
                    moveTo(50f, 50f); quadTo(48f, 28f, 61f, 7f)
                    quadTo(59f, 33f, 50f, 50f); close()
                }
                else -> Unit
            }
        }
        private val levels = floatArrayOf(20f, 42f, 63f, 37f, 51f, 25f)

        override fun onDraw(canvas: Canvas) {
            val saved = canvas.save()
            canvas.scale(width / 100f, height / 100f)
            if (shape == LEVELS) {
                canvas.rotate(17f, 50f, 50f)
                for (i in levels.indices) {
                    val x = 14f + i * 12.5f
                    val y = 50f - levels[i] / 2f
                    paint.shader = metal
                    canvas.drawRoundRect(x, y, x + 10f, 100f - y, 4f, 4f, paint)
                    paint.shader = specular
                    canvas.drawRoundRect(x + 1f, y + 2f, x + 3f, 97f - y, 1f, 1f, paint)
                }
            } else {
                canvas.rotate(if (shape == FLOW) -15f else 8f, 50f, 50f)
                val count = if (shape == STAR) 5 else 1
                repeat(count) {
                    paint.style = Paint.Style.FILL
                    paint.shader = null
                    paint.color = base
                    canvas.translate(2f, 5f)
                    canvas.drawPath(form, paint)
                    canvas.translate(-2f, -5f)
                    paint.color = Color.WHITE
                    paint.shader = if (shape == STAR) face else metal
                    canvas.drawPath(form, paint)
                    paint.shader = if (shape == BOLT) face else specular
                    if (shape == FLOW) {
                        paint.style = Paint.Style.STROKE
                        paint.strokeWidth = 2.4f
                        paint.strokeCap = Paint.Cap.ROUND
                    }
                    canvas.drawPath(crest, paint)
                    canvas.rotate(72f, 50f, 50f)
                }
            }
            canvas.restoreToCount(saved)
        }

        companion object {
            const val STAR = 0
            const val BOLT = 1
            const val FLOW = 2
            const val LEVELS = 3
        }
    }
}
