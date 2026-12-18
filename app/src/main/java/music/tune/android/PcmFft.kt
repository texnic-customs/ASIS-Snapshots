package music.tune.android

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Shared read-only tables. Each consumer owns its real and imaginary work arrays. */
internal object PcmFft {
    const val SIZE = 1024
    private const val FFT_LOG2 = 10
    private const val FFT_HALF = SIZE / 2
    val hannWindow = FloatArray(SIZE)
    val bitRev = IntArray(SIZE)
    private val cosTable = FloatArray(FFT_HALF)
    private val sinTable = FloatArray(FFT_HALF)

    init {
        for (i in 0 until SIZE) {
            hannWindow[i] = (0.5 * (1.0 - cos(2.0 * PI * i / SIZE))).toFloat()
            var r = 0
            var x = i
            for (b in 0 until FFT_LOG2) {
                r = (r shl 1) or (x and 1)
                x = x ushr 1
            }
            bitRev[i] = r
        }
        for (k in 0 until FFT_HALF) {
            val angle = -2.0 * PI * k / SIZE
            cosTable[k] = cos(angle).toFloat()
            sinTable[k] = sin(angle).toFloat()
        }
    }

    /** In-place radix-2 transform. Input is Hann-windowed in bit-reversed order. */
    fun transform(fftRe: FloatArray, fftIm: FloatArray) = transform(fftRe, fftIm, SIZE)

    // A 512-point SQ transform shares the twiddle table (twice the stride).
    fun transform(fftRe: FloatArray, fftIm: FloatArray, length: Int) {
        require((length == SIZE || length == SIZE / 2) && fftRe.size >= length && fftIm.size >= length)
        var size = 2
        while (size <= length) {
            val half = size ushr 1
            val step = SIZE / size
            var start = 0
            while (start < length) {
                for (k in 0 until half) {
                    val twIdx = k * step
                    val wr = cosTable[twIdx]
                    val wi = sinTable[twIdx]
                    val idx1 = start + k
                    val idx2 = idx1 + half
                    val ur = fftRe[idx1]
                    val ui = fftIm[idx1]
                    val vr = fftRe[idx2]
                    val vi = fftIm[idx2]
                    val tr = wr * vr - wi * vi
                    val ti = wr * vi + wi * vr
                    fftRe[idx1] = ur + tr
                    fftIm[idx1] = ui + ti
                    fftRe[idx2] = ur - tr
                    fftIm[idx2] = ui - ti
                }
                start += size
            }
            size = size shl 1
        }
    }
}
