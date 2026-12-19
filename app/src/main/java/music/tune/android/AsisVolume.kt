package music.tune.android

import android.content.SharedPreferences

/** Phone and head unit use Android media volume only. Keep watch playback unchanged. */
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
