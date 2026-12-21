package music.tune.android

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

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

    const val SIDE = 48
    private const val WHITE = 24

    private class Bin {
        var count = 0.0
        var mass = 0.0
        var red = 0.0
        var green = 0.0
        var blue = 0.0
        var center = 0.0
        var bright = 0.0
        var vivid = 0.0
        var color = 0xfff2f2f2.toInt()
    }

    private fun quantize(x: Double) = (1000.0 * x + .50000001).toInt()

    private fun score(f: IntArray): Int {
        var total = 0
        var i = 0
        while (i < MODEL.size) {
            val node = i + if (f[MODEL[i]] <= MODEL[i + 1]) 2 else 6
            total += MODEL[node + if (f[MODEL[node]] <= MODEL[node + 1]) 2 else 3]
            i += 10
        }
        return total
    }

    // One small sample per cover. Adjacent dark and light tones of the
    // same hue compete separately so a shadow cannot dilute the highlight.
    fun representative(pixels: IntArray): Int? {
        val bins = Array(25) { Bin() }
        val width = sqrt(pixels.size.toDouble()).toInt().coerceAtLeast(1)
        val height = pixels.size / width
        var total = 0.0
        var chroma = 0.0
        var red = 0.0
        var green = 0.0
        var blue = 0.0
        for (i in pixels.indices) {
            val p = pixels[i]
            val a = p ushr 24
            if (a == 0) continue
            val alpha = a / 255.0
            val r = p ushr 16 and 255
            val g = p ushr 8 and 255
            val b = p and 255
            val high = maxOf(r, g, b)
            val span = high - minOf(r, g, b)
            total += alpha
            chroma += span * alpha
            red += r * alpha
            green += g * alpha
            blue += b * alpha
            val index: Int
            val mass: Double
            if (span >= 14 && span * 7 >= high && high >= 24) {
                val hue = when (high) {
                    r -> g - b
                    g -> b - r + 2 * span
                    else -> r - g + 4 * span
                }
                index = ((12 * hue + 75 * span) / (6 * span)) % 12 + if (high >= 155) 12 else 0
                mass = span * alpha
            } else if (high >= 154) {
                index = WHITE
                mass = alpha
            } else continue
            val bin = bins[index]
            bin.count += alpha
            bin.mass += mass
            bin.red += r * mass
            bin.green += g * mass
            bin.blue += b * mass
            if (high >= 190) bin.bright += alpha
            if (abs(2 * (i % width) + 1 - width) * 5 <= 3 * width &&
                abs(2 * (i / width) + 1 - height) * 5 <= 3 * height) bin.center += alpha
        }
        if (total == 0.0) return null
        val threshold = maxOf(floor(total / 500.0), minOf(total, 1.0))
        var largest = 0.0
        var strongest = 0.0
        var mass = bins[WHITE].mass
        for (i in 0 until WHITE) {
            val bin = bins[i]
            if (bin.mass <= 0.0) continue
            largest = maxOf(largest, bin.count)
            mass += bin.mass
            val r = (bin.red / bin.mass).roundToInt()
            val g = (bin.green / bin.mass).roundToInt()
            val b = (bin.blue / bin.mass).roundToInt()
            bin.color = rgb(r, g, b)
            val span = (maxOf(r, g, b) - minOf(r, g, b)).toDouble()
            bin.vivid = bin.count * span * sqrt(span)
            strongest = maxOf(strongest, bin.vivid)
        }
        if (largest < threshold) {
            // Keep the original shade for the mini-player background only.
            val gray = ((red / total).roundToInt() + (green / total).roundToInt() + (blue / total).roundToInt() + 1) / 3
            return rgb(gray, gray, gray)
        }
        if (quantize(sqrt(bins[WHITE].count / total)) >= 740 && quantize(chroma / total / 100) < 300 &&
            quantize(sqrt(largest / total)) < 260) return bins[WHITE].color
        val meanR = (red / total).roundToInt()
        val meanG = (green / total).roundToInt()
        val meanB = (blue / total).roundToInt()
        val coverage = maxOf(largest, bins[WHITE].count, 1.0)
        val f = IntArray(13)
        var winner = WHITE
        var best = Int.MIN_VALUE
        for (i in bins.indices) {
            val bin = bins[i]
            if (i != WHITE && bin.count < threshold) continue
            val r = bin.color ushr 16 and 255
            val g = bin.color ushr 8 and 255
            val b = bin.color and 255
            val high = maxOf(r, g, b).toDouble()
            val span = high - minOf(r, g, b)
            val base = i / 12 * 12
            val neighbors = if (i == WHITE) 0.0 else
                bins[base + (i + 11) % 12].count + bins[base + (i + 1) % 12].count
            val contrast = abs(r - meanR) + abs(g - meanG) + abs(b - meanB)
            f[0] = quantize(sqrt(bin.count / total))
            f[1] = quantize(bin.mass / maxOf(1.0, mass))
            f[2] = quantize(bin.count / coverage)
            f[3] = quantize(bin.vivid / maxOf(1e-9, strongest))
            f[4] = quantize(span / 255)
            f[5] = quantize(high / 255)
            f[6] = quantize(span / maxOf(1.0, high))
            f[7] = quantize(bin.center / maxOf(1.0, bin.count))
            f[8] = quantize(bin.bright / maxOf(1.0, bin.count))
            f[9] = quantize(contrast / 765.0)
            f[10] = quantize(sqrt(neighbors / total))
            f[11] = if (i == WHITE) quantize(chroma / total / 100) else 0
            f[12] = if (i == 0 || i == 12) 1000 else 0
            val rating = score(f) + f[0] * f[7] / 12
            if (rating > best) {
                best = rating
                winner = i
            }
        }
        val c = bins[winner].color
        val r = c ushr 16 and 255
        val g = c ushr 8 and 255
        val b = c and 255
        val high = maxOf(r, g, b).toDouble()
        // Preserve the depth of a large central pigment, not the darkness of a tiny shadow.
        val bin = bins[winner]
        val coverageRoot = quantize(sqrt(bin.count / total)) / 1000.0
        val center = quantize(bin.center / maxOf(1.0, bin.count))
        val saturation = quantize((high - minOf(r, g, b)) / maxOf(1.0, high))
        val trust = ((coverageRoot * coverageRoot - .06) / .12).coerceIn(0.0, 1.0) *
            ((center - 250) / 210.0).coerceIn(0.0, 1.0) *
            ((saturation - 350) / 250.0).coerceIn(0.0, 1.0) *
            ((high - 42) / 35.0).coerceIn(0.0, 1.0)
        val floor = (277 - 1.2 * high).coerceIn(135.0, 212.0)
        val scale = maxOf(high, floor + trust * (82 - floor)) / maxOf(1.0, high)
        return rgb((r * scale).roundToInt(), (g * scale).roundToInt(), (b * scale).roundToInt())
    }

    private fun linear(v: Double): Double {
        val x = v / 255.0
        return if (x <= .04045) x / 12.92 else ((x + .055) / 1.055).pow(2.4)
    }

    private fun luminance(r: Double, g: Double, b: Double) =
        .2126 * linear(r) + .7152 * linear(g) + .0722 * linear(b)

    fun fill(color: Int): Int {
        val r = color ushr 16 and 255
        return if (r == (color ushr 8 and 255) && r == (color and 255)) 0xfff2f2f2.toInt()
            else color or (255 shl 24)
    }

    fun ink(fill: Int): Int {
        val y = luminance((fill ushr 16 and 255).toDouble(), (fill ushr 8 and 255).toDouble(), (fill and 255).toDouble())
        return if (y > .179) 0xff000000.toInt() else 0xffffffff.toInt()
    }

    // Increase brightness first and add white only when a channel would
    // otherwise clip. The dark-paper ink uses the same hue at lower intensity.
    fun accent(mean: Int, paper: Boolean): Int {
        val r = (mean ushr 16 and 255).toDouble()
        val g = (mean ushr 8 and 255).toDouble()
        val b = (mean and 255).toDouble()
        if (r == g && g == b) return if (paper) 0xff595959.toInt() else 0xfff2f2f2.toInt()
        val lum = luminance(r, g, b)
        if (if (paper) lum <= .17 else lum >= .18) return mean or (255 shl 24)
        val gain = 255.0 / maxOf(r, g, b)
        fun mix(v: Double, t: Double): Double {
            if (paper) return v * t
            val peak = v * gain
            return if (t < 1.0) v + (peak - v) * t else peak + (255 - peak) * (t - 1.0)
        }
        var lo = 0.0
        var hi = if (paper) 1.0 else 2.0
        repeat(10) {
            val mid = (lo + hi) / 2
            val y = luminance(mix(r, mid), mix(g, mid), mix(b, mid))
            if (if (paper) y <= .17 else y < .18) lo = mid else hi = mid
        }
        val t = if (paper) lo else hi
        return rgb(mix(r, t).roundToInt(), mix(g, t).roundToInt(), mix(b, t).roundToInt())
    }

    private fun rgb(r: Int, g: Int, b: Int) = (255 shl 24) or (r shl 16) or (g shl 8) or b
}

// Trained on 400 choices. Each row is a depth-two tree. Add the selected
// leaf score across rows. Same integer cutoffs and weights on Android and PC.
private val MODEL = intArrayOf(
    1, 146, 1, 10, -15115, -1659, 1, 606, 16632, 51458,
    1, 146, 1, 8, -14357, -1843, 1, 610, 14782, 45927,
    1, 191, 1, 27, -10471, 1908, 12, 500, 15214, 43346,
    1, 265, 1, 27, -9916, 2445, 12, 500, 16049, 44913,
    1, 146, 1, 9, -12259, -1720, 1, 717, 12500, 46448,
    1, 84, 10, 356, -8982, 2020, 1, 761, 9941, 45186,
    1, 268, 12, 500, -5735, 9178, 12, 500, 12809, 38822,
    1, 477, 1, 27, -7529, 3418, 9, 158, 20448, 42784,
    1, 146, 1, 3, -11682, -1585, 6, 623, 4939, 24291,
    1, 96, 11, 198, -3394, -15359, 1, 761, 7826, 35462,
    1, 610, 6, 585, -4934, 7311, 9, 122, 19120, 39616,
    1, 601, 12, 500, -3638, 10159, 10, 73, 36559, 18247,
    1, 190, 1, 3, -10217, -1027, 6, 573, 2907, 22517,
    1, 146, 1, 3, -9562, -1287, 6, 580, 2183, 18745,
    1, 88, 10, 333, -5714, 2476, 12, 500, 3332, 19559,
    1, 339, 11, 317, -917, -14036, 12, 500, 8207, 27729,
    1, 703, 6, 574, -3616, 5517, 5, 947, 19663, 40727,
    1, 84, 10, 375, -4899, 3685, 12, 500, 3420, 16723,
    12, 500, 1, 925, -2342, 34447, 6, 547, -1536, 17265,
    12, 500, 1, 601, -2935, 15484, 6, 547, -2059, 17284,
    1, 102, 5, 774, -767, -7324, 4, 543, 3843, 18455,
    1, 265, 10, 484, -2588, 6622, 12, 500, 4917, 20396,
    1, 27, 9, 155, 884, -6081, 1, 610, 2524, 16473,
    1, 27, 10, 686, -4199, 13934, 1, 924, 2779, 26434,
    1, 601, 12, 500, -1791, 5663, 5, 382, -1484, 18519,
    6, 594, 1, 683, -2347, 15596, 12, 500, 1774, 13255,
    1, 45, 5, 767, -631, -7386, 10, 44, 12306, 1663,
    6, 585, 1, 959, -2208, 26395, 3, 444, -101, 12386,
    3, 288, 1, 402, -1642, 23277, 4, 104, -24622, 5978,
    10, 465, 1, 601, -1692, 10069, 8, 548, 11244, -4896,
    5, 241, 0, 279, -7748, -19436, 1, 479, 255, 10325,
    1, 45, 9, 149, 1774, -4640, 5, 261, -12911, 3777,
    12, 500, 5, 265, -8101, -162, 6, 547, -3187, 11933,
    12, 500, 5, 312, -6384, -211, 6, 678, 693, 12490,
    11, 317, 5, 241, -7694, 1085, 7, 969, -10976, 7254,
    10, 485, 1, 340, -1547, 4967, 8, 548, 11192, -6887,
    10, 395, 1, 950, -1757, 17058, 5, 771, 7782, -6802,
    7, 879, 9, 68, 4781, -1664, 5, 433, -5568, 9757,
    4, 574, 11, 417, 59, -8640, 7, 86, -13408, 10899,
    10, 247, 1, 950, -1855, 16470, 5, 774, 5517, -6420,
    1, 2, 2, 5, -74, -7024, 5, 265, -6488, 1511,
    12, 500, 5, 312, -5726, -36, 4, 590, 2609, 19157,
    12, 500, 9, 855, -905, 21437, 6, 853, 3068, 17288,
    10, 484, 1, 454, -1086, 6021, 5, 763, 9589, -6153,
    12, 500, 7, 957, -1541, 6783, 6, 547, -1736, 8235,
    7, 879, 11, 317, 80, -7203, 1, 7, -1432, 10541,
    9, 855, 5, 312, -4341, 249, 0, 0, 24777, 24777,
    10, 484, 11, 317, -16, -6330, 8, 548, 8815, -4690,
    1, 761, 5, 292, -5743, 9, 4, 316, 15012, 4895,
    10, 386, 7, 309, -2992, 553, 8, 712, 5621, -7008,
    3, 289, 2, 78, 356, -3709, 4, 104, -19469, 3819,
    1, 3, 9, 71, 9211, -3741, 7, 879, 417, 8082,
    5, 245, 0, 272, -4668, -12621, 8, 729, 1446, -2802,
    10, 465, 1, 950, -844, 13441, 3, 461, 2342, 16761,
    3, 290, 1, 285, -926, 17850, 9, 397, 1520, 17808,
    5, 739, 10, 248, -900, 4735, 1, 481, -3218, 7196,
    4, 574, 7, 879, -979, 4175, 2, 32, -7935, 9063,
    5, 182, 3, 136, -6884, -23738, 5, 700, 1454, -1585,
    5, 312, 1, 287, -2101, -15289, 5, 739, 2078, -1321,
    10, 247, 5, 469, -4601, 1303, 5, 794, 4421, -6800,
    7, 879, 9, 68, 4063, -1227, 0, 117, 619, 11407,
    11, 417, 6, 204, 3748, -456, 9, 566, -3933, -7219,
    5, 245, 0, 280, -3549, -11878, 6, 623, -117, 3455,
    10, 395, 1, 601, -1112, 5118, 5, 771, 4602, -5137,
)
