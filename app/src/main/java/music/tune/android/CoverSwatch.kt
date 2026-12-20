package music.tune.android

internal object CoverSwatch {
    const val PREFERENCE = "coverAccent"

    fun mean(pixels: IntArray): Int? {
        var r = 0L
        var g = 0L
        var b = 0L
        var weight = 0L
        for (pixel in pixels) {
            val alpha = pixel ushr 24
            r += (pixel ushr 16 and 255) * alpha
            g += (pixel ushr 8 and 255) * alpha
            b += (pixel and 255) * alpha
            weight += alpha
        }
        if (weight == 0L) return null
        fun channel(value: Long) = ((value + weight / 2) / weight).toInt()
        return rgb(channel(r), channel(g), channel(b))
    }

    // Keep dark buttons legible on the accent and tinted text legible on white.
    fun accent(mean: Int, paper: Boolean): Int {
        val r = mean ushr 16 and 255
        val g = mean ushr 8 and 255
        val b = mean and 255
        val luma = (2126 * r + 7152 * g + 722 * b) / 10000
        val target = if (paper) 89 else 170
        val delta = target - luma
        fun adjust(v: Int) = when {
            delta > 0 -> v + (255 - v) * delta / (255 - luma)
            delta < 0 -> v * target / luma
            else -> v
        }
        val ceiling = if (paper) 190 else 255
        return rgb(adjust(r).coerceAtMost(ceiling), adjust(g).coerceAtMost(ceiling), adjust(b).coerceAtMost(ceiling))
    }

    private fun rgb(r: Int, g: Int, b: Int) = (255 shl 24) or (r shl 16) or (g shl 8) or b
}
