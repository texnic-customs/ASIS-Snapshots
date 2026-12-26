package music.tune.android

import android.content.SharedPreferences

/** System volume remains independent of the opt-in PCM effect. */
internal object AsisVolume {
    const val KEY = "player.volume.step"
    private const val MAX = 1000

    fun playbackGain(prefs: SharedPreferences, watch: Boolean = BuildConfig.IS_WATCH): Float {
        if (!watch) {
            // A legacy mute must not survive the removal of the slider, even on restore.
            if (prefs.contains(KEY)) prefs.edit().remove(KEY).apply()
            return 1f
        }
        val p = prefs.getInt(KEY, MAX).coerceIn(0, MAX) / MAX.toFloat()
        return p * p * p
    }
}

/** A single gain envelope for all channels. Bypass does not touch the buffer. */
internal class OutputBoost {
    companion object { const val KEY = "player.experimentalBoost" }
    private var wet = 0f

    fun process(pcm: java.nio.ByteBuffer, rate: Int, channels: Int, enabled: Boolean) {
        if (!enabled && wet == 0f) return
        val step = 1f / (rate * .12f).coerceAtLeast(1f)
        var i = pcm.position()
        while (i + 2 * channels <= pcm.limit()) {
            wet = (wet + if (enabled) step else -step).coerceIn(0f,1f)
            if (wet == 0f) return
            repeat(channels) {
                val x = pcm.getShort(i) / 32768f
                val magnitude = kotlin.math.abs(x) * 2f
                val lifted = if (magnitude <= .8f) magnitude else 1f - .04f / (magnitude - .6f)
                val mixed = x + wet * ((if (x < 0f) -lifted else lifted) - x)
                pcm.putShort(i, (mixed * 32768f).toInt().coerceIn(-32768,32767).toShort())
                i += 2
            }
        }
    }
}

internal fun watchWakeMode(local: Boolean) =
    if (local) androidx.media3.common.C.WAKE_MODE_LOCAL else androidx.media3.common.C.WAKE_MODE_NETWORK
