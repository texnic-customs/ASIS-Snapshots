package music.tune.android

import kotlin.math.roundToInt

/** Coordinates are measured pixels inside the host, after its system insets. */
internal class SqDashboard(val width: Int, val height: Int, density: Float) {
    // At 240 dp each of the five targets occupies exactly one fifth of the width.
    // Keep the outside targets centred on the mirrors even at this lower bound.
    val speakerHeight = minOf((48 * density).roundToInt(), (height - (48 * density).roundToInt()).coerceAtLeast(0))
    val touch = minOf(width / 5, height - speakerHeight, (84 * density).roundToInt(),
        maxOf((54 * density).roundToInt(), width / 7))
    val scale = minOf(width / 360f, (width - touch) / 310f)
    val left = (width - scale * 360f) / 2f
    // Crop around the dashboard on short displays. Never stretch the artwork.
    val top = if (height >= scale * 228f) (height - scale * 228f) / 2f
        else (height * .5f - 79 * scale).coerceIn(height - scale * 228f, 0f)

    fun x(index: Float) = 25f + 77.5f * index
    fun y(index: Float) = 70f + 4.5f * (index - 2) * (index - 2)
    fun targetLeft(index: Int) = (left + x(index.toFloat()) * scale - touch / 2f).roundToInt()
        .coerceIn(0, width - touch)
    private val lift = (top + y(0f) * scale + touch / 2f + speakerHeight - height).coerceAtLeast(0f)
    fun projectedY(index: Float) = (top + y(index) * scale - lift)
        .coerceIn(touch / 2f, height - speakerHeight - touch / 2f)
    fun targetTop(index: Int) = (projectedY(index.toFloat()) - touch / 2f).roundToInt()
        .coerceIn(0, height - touch - speakerHeight)
    val speakerTop get() = minOf(height - speakerHeight, targetTop(0) + touch + (speakerHeight / 9))
    val speakerStart get() = targetLeft(0) + touch / 2
    val speakerEnd get() = targetLeft(4) + touch / 2
    fun positionAt(x: Float) = ((x - speakerStart) * 2000f / (speakerEnd - speakerStart).coerceAtLeast(1))
        .roundToInt().coerceIn(0, 2000)
    fun speakerX(position: Int) = speakerStart + (speakerEnd - speakerStart) * (position.coerceIn(0, 2000) / 2000f)
}

/** Split the remaining viewport between the fixed stage and its secondary controls. */
internal class SqLayout(width: Int, height: Int, private val density: Float, quick: Boolean) {
    private fun dp(value: Int) = (value * density).roundToInt()
    val side = if (quick) width >= dp(432)
        else width >= dp(464) && width >= height
    val twoRows = quick && side && height >= dp(102)
    val gap = minOf(dp(if (quick && twoRows && height < dp(112)) 6 else 10), if (side) width else height)
    val controlsWidth = when {
        !side -> width
        twoRows -> minOf(dp(246), width / 3)
        quick -> minOf(dp(222), width - dp(240) - gap)
        else -> (width * .36f).roundToInt().coerceIn(dp(212), dp(400))
    }
    val stageWidth = if (side) (width - controlsWidth - gap).coerceAtLeast(0) else width
    val stageHeight = when {
        side -> height
        quick -> (height - gap - dp(48)).coerceAtLeast(0)
        else -> minOf((height * .60f).roundToInt(), (width * 228f / 360).roundToInt() + dp(86))
            .coerceAtLeast(minOf(dp(184), (height - dp(90)).coerceAtLeast(0)))
    }
    val controlsHeight = if (side) height else (height - stageHeight - gap).coerceAtLeast(0)
}

internal data class SqBox(val x: Int, val y: Int, val width: Int, val height: Int)

/** Same panel for the radio, phone and Fold. Width and height exclude system bars and the transport. */
internal class SqQuickLayout(width: Int, height: Int, density: Float) {
    val car: SqBox
    val leftStep: SqBox
    val rightStep: SqBox
    val caption: SqBox
    val stereo: SqBox
    val studio: SqBox
    val close: SqBox

    init {
        fun dp(n: Int) = (n * density).roundToInt()
        val spec = SqLayout(width, height, density, quick = true)
        val gap = spec.gap
        val side = spec.side
        val compact = side && height < dp(156)
        val controls = if (compact) minOf(dp(296), width - dp(240) - gap) else spec.controlsWidth
        val button = minOf(dp(54), controls / 3,
            if (side) (height - gap) / 2 else spec.controlsHeight).coerceAtLeast(0)
        val statusHeight = when {
            !side && spec.stageHeight >= dp(202) -> dp(30)
            !compact && spec.stageHeight >= dp(152) -> dp(8)
            else -> 0
        }
        val stepsH = if (compact) 0 else dp(48)
        val available = (spec.stageHeight - stepsH - statusHeight).coerceAtLeast(0)
        // Keep the mirrors and dashboard large on a short screen. Limit cropping on tall screens.
        val maxWidth = maxOf(available * 360f / 228f, minOf(available * 2f, dp(410).toFloat()))
        val room = if (side) width - controls - gap else width
        val carW = minOf(room, maxOf(dp(324), maxWidth.roundToInt()), dp(720))
        val carH = minOf(available, (carW * 228f / 360f).roundToInt())
        val x = (room - carW) / 2
        val y = (available - carH) / 2
        car = SqBox(x, y, carW, carH)
        val left = if (side) x + carW + gap else 0
        val stepW = if (compact) (controls - gap) / 2 else minOf((carW - gap) / 2, dp(164))
        val stepX = if (compact) left else x + (carW - 2 * stepW - gap) / 2
        val stepY = if (compact) (height - button * 2 - gap) / 2 else y + carH + statusHeight
        leftStep = SqBox(stepX, stepY, stepW, if (compact) button else stepsH)
        rightStep = SqBox(stepX + stepW + gap, stepY, stepW, leftStep.height)
        if (side && height >= button * 3 + gap * 2) {
            val top = (height - 3 * button - 2 * gap) / 2
            caption = SqBox(left, top, controls - button - gap, button)
            close = SqBox(left + controls - button, top, button, button)
            stereo = SqBox(left, top + button + gap, controls, button)
            studio = SqBox(left, top + 2 * (button + gap), controls, button)
        } else {
            val stacked = side && !compact
            val top = if (stacked) (height - button * 2 - gap) / 2 else stepY + leftStep.height + gap
            val free = (controls - button - gap).coerceAtLeast(0)
            val sw = if (stacked) free else (free - gap - button).coerceAtLeast(0)
            caption = SqBox(x, y + carH, carW, if (statusHeight >= dp(30)) statusHeight else 0)
            close = SqBox(left + controls - button, top, button, button)
            stereo = SqBox(left, top, sw, button)
            studio = if (stacked) SqBox(left, top + button + gap, controls, button)
                else SqBox(left + sw + gap, top, (free - sw - gap).coerceAtLeast(0), button)
        }
    }
}
