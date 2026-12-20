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

    // Opposite hues cancel in the full-image average. Pick one family for controls.
    // The full-image average remains a useful neutral when no color stands out.
    fun representative(pixels: IntArray): Int? {
        val bins = Array(12) { DoubleArray(4) }
        var opacity = 0.0
        for (pixel in pixels) {
            val a = pixel ushr 24
            if (a == 0) continue
            opacity += a
            val r = pixel ushr 16 and 255
            val g = pixel ushr 8 and 255
            val b = pixel and 255
            val high = maxOf(r, g, b)
            val span = (high - minOf(r, g, b)).toDouble()
            if (span < 8 || high < 15) continue
            val hue = when (high) {
                r -> (g - b) / span
                g -> 2 + (b - r) / span
                else -> 4 + (r - g) / span
            }
            val bin = bins[((hue + 6) * 2 + .5).toInt() % 12]
            val weight = span * kotlin.math.sqrt(span) * a
            bin[0] += r * weight
            bin[1] += g * weight
            bin[2] += b * weight
            bin[3] += weight
        }
        if (opacity == 0.0) return null
        val best = bins.maxBy { it[3] }
        if (best[3] < opacity * .4) {
            val average = mean(pixels) ?: return null
            val gray = ((average ushr 16 and 255) + (average ushr 8 and 255) + (average and 255) + 1) / 3
            return rgb(gray, gray, gray)
        }
        val factor = maxOf(235.0 / maxOf(best[0], best[1], best[2]), 1.0 / best[3])
        fun channel(i: Int) = (best[i] * factor + .5).toInt()
        return rgb(channel(0), channel(1), channel(2))
    }

    // Keep dark buttons legible on the accent and tinted text legible on white.
    fun accent(mean: Int, paper: Boolean): Int {
        val r = mean ushr 16 and 255
        val g = mean ushr 8 and 255
        val b = mean and 255
        // Keep monochrome controls off-white. Paper labels still need dark ink.
        if (!paper && r == g && g == b) return 0xfff2f2f2.toInt()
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
