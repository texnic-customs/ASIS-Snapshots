package music.tune.android

import kotlin.math.roundToInt

internal fun isBookWindow(w: Int, h: Int) =
    w >= 416 && h >= 390 && maxOf(w, h) * 10 <= minOf(w, h) * 15

internal fun homeRailRows(heightPx: Int, density: Float): Int =
    (heightPx / (74f * density)).roundToInt().coerceIn(1, (heightPx / (62f * density)).toInt().coerceIn(1, 9))

internal data class HomeGeometry(
    val width: Int, val height: Int, val mixes: Boolean,
    val topInset: Int = 24, val bottomInset: Int = 24,
    val themeId: String = AsisThemes.STANDARD,
) {
    val illustrated = themeId != AsisThemes.STANDARD
    val book = isBookWindow(width, height)
    val split = mixes && width >= 552 && height >= 394 && width * 10 >= height * 11
    val rail = if (split) (width * .37f).toInt().coerceIn(212, 392) else 0
    // Keep room for the mini-player even before playback, so the first tap doesn't move the list.
    val contentBottom = height - bottomInset - (if (book) 56 else 64) - 66 - 9
    val railTop = (topInset + 48).coerceAtLeast(60)
    val rowHeight = 42 + 4 + when {
        width >= 600 -> 101
        width >= 365 -> 97
        else -> 94
    }
    private val preferredStage = when {
        split -> contentBottom.coerceIn(228, 840)
        book -> (contentBottom - if (mixes) rowHeight else 40).coerceIn(228, 720)
        height < 530 -> 264
        width >= 520 -> (height - 324).coerceIn(296, 670)
        height <= 660 -> (height - 314).coerceIn(264, 350)
        else -> (height * .599f).toInt().coerceIn(362, 608)
    }
    val stage = if (mixes && !book && !split && height >= 530)
        minOf(preferredStage, (contentBottom - rowHeight).coerceAtLeast(264)) else preferredStage
    val railHeight = if (split) (stage - railTop).coerceAtLeast(108) else 0
    val compact = stage < 355
    // Both one- and two-line station headings occupy the full 52 dp toolbar.
    // Budget the gap before measuring the square, including the cutout on a cover screen.
    val head = maxOf(topInset + HOME_HEADING_DP + 14,
        if (book) railTop + (if (compact) 18 else 28) else if (compact) 79 else 86)
    val gap = if (compact) 8 else 12
    val artistHeight = if (compact) 34 else 46
    val titleHeight = if (compact) 21 else 26
    val space = minOf(width - rail - 32, 548).coerceAtLeast(92)
    private val maxCover = stage - head - gap * 2 - artistHeight - titleHeight - 2
    val side = minOf(maxCover, (space * .73f).toInt(), if (book) 350 else 388).coerceAtLeast(60)
    val coverTop = head + (maxCover - side).coerceAtLeast(0) / 2

    // Filters may use the spare space above the dock, never the cover's square.
    fun mixTileReduction(filterHeight: Int): Int {
        if (filterHeight <= 0 || !mixes || book || split || height <= width) return 0
        return (stage + rowHeight + filterHeight - contentBottom).coerceIn(0, filterHeight)
    }
}

internal const val HOME_HEADING_DP = 52

// The measured header already includes the top inset. Before its first layout
// (and during a fold), reserve at least the safe area plus the heading.
internal fun homeRefreshOrigin(safeTop: Int, headerBottom: Int, heading: Int, gap: Int): Int =
    maxOf(headerBottom, safeTop + heading) + gap
