package music.tune.android

import android.content.SharedPreferences

/** One tenth of a percent of slider travel. The gain curve matches desktop ASIS.
 * The preference belongs to this player, not to the SQ output or Android's mixer. */
internal object AsisVolume {
    const val KEY = "player.volume.step"
    const val MAX = 1000
    fun step(prefs: SharedPreferences) = prefs.getInt(KEY, MAX).coerceIn(0, MAX)
    fun gain(step: Int): Float {
        val p = step.coerceIn(0, MAX) / MAX.toFloat()
        return p * p * p
    }
    fun text(step: Int): String {
        val n = step.coerceIn(0, MAX)
        return if (n % 10 == 0) "${n / 10}%" else "${n / 10},${n % 10}%"
    }
}
