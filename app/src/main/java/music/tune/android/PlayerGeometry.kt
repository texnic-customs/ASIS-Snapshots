package music.tune.android

/**
 * Use the current window, not the physical panel. The same Fold may host a
 * portrait player, a landscape player, or just half of a split-screen window.
 */
internal data class PlayerGeometry(val widthDp: Int, val heightDp: Int, val panelHidden: Boolean = false, val car: Boolean = false) {
    companion object {
        const val SIDE_HIDDEN = "player.fold.sideHidden"

        fun coverSize(width: Int, height: Int, inset: Int, density: Float, car: Boolean): Int {
            fun px(dp: Int) = (dp * density + .5f).toInt()
            return minOf(width - inset * 2, height - px(if (car) 12 else 24),
                px(if (car) 180 else 536)).coerceAtLeast(0)
        }

        /** Use measured pixels inside the player pane, including any optional queue button. */
        fun centeredTitleWidth(available: Int, left: Int, right: Int): Int =
            (available - 2 * maxOf(left, right)).coerceAtLeast(0)
    }

    // SQ borrows the full-width radio layout without changing the user's player preferences.
    fun forScene() = if (car) this else copy(car = true)

    val supportsSidePanel = !car && widthDp >= 616 && heightDp >= 500
    val sidePanel = supportsSidePanel && !panelHidden
    val tallPhone = !sidePanel && heightDp >= 730 && 100L * heightDp >= 192L * widthDp
    val sideBySide = !car && !sidePanel && widthDp >= 470 && widthDp * 10 >= heightDp * 11
    val liftArtwork = supportsSidePanel && sideBySide && panelHidden
    val controlsWidth = when {
        sidePanel -> widthDp / 2
        sideBySide -> maxOf(286, widthDp / 2)
        else -> widthDp
    }
    val inset = when {
        controlsWidth < 305 -> 10
        controlsWidth < 354 -> 14
        controlsWidth < 400 -> 20
        else -> 24
    }
    val short = heightDp < 636 || sideBySide
    val compact = short || controlsWidth < 342
    val playDiameter = when {
        controlsWidth < 305 -> 54
        tallPhone && widthDp >= 360 -> 74
        compact -> 60
        else -> 68
    }
    val typeSize = when {
        car && widthDp >= 620 -> 24
        tallPhone && widthDp >= 380 -> 26
        compact -> 21
        controlsWidth < 376 -> 23
        else -> 25
    }
    val layoutMode get() = listOf(supportsSidePanel,sidePanel,sideBySide,tallPhone,short,compact,inset,playDiameter,typeSize,
        car, car && widthDp >= 450, car && widthDp >= 480, car && widthDp >= 526,
        car && heightDp >= 376, car && heightDp >= 420, car && heightDp >= 462)
}
