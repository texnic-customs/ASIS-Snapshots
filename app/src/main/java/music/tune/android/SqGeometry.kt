package music.tune.android

import kotlin.math.roundToInt

/** Coordinates are measured pixels inside the host, after its system insets. */
internal class SqDashboard(val width: Int, val height: Int, density: Float) {
    // At 240 dp each of the five targets occupies exactly one fifth of the width.
    // Keep the outside targets centred on the mirrors even at this lower bound.
    val touch = minOf(width / 5, height, (84 * density).roundToInt(),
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
    fun targetTop(index: Int) = (top + y(index.toFloat()) * scale - touch / 2f).roundToInt()
        .coerceIn(0, height - touch)
}

/** Split the remaining viewport between the fixed stage and its secondary controls. */
internal class SqLayout(width: Int, height: Int, private val density: Float, quick: Boolean) {
    private fun dp(value: Int) = (value * density).roundToInt()
    val side = if (quick) width >= dp(432)
        else width >= dp(464) && width >= height
    val twoRows = quick && side && height >= dp(102)
    val gap = minOf(dp(if (quick) 6 else 10), if (side) width else height)
    val controlsWidth = when {
        !side -> width
        twoRows -> minOf(dp(180), width / 3)
        quick -> minOf(dp(222), width - dp(240) - gap)
        else -> (width * .36f).roundToInt().coerceIn(dp(212), dp(400))
    }
    val stageWidth = if (side) (width - controlsWidth - gap).coerceAtLeast(0) else width
    val stageHeight = when {
        side -> height
        quick -> (height - gap - dp(50)).coerceAtLeast(0)
        else -> minOf((height * .60f).roundToInt(), (width * 228f / 360).roundToInt() + dp(86))
    }
    val controlsHeight = if (side) height else (height - stageHeight - gap).coerceAtLeast(0)
}
