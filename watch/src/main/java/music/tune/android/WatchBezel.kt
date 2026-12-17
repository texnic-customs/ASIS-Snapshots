package music.tune.android

import kotlin.math.abs
import kotlin.math.roundToInt

internal enum class WatchSkin(val title: String) {
    RIBBON("Лента"), COMET("Комета"), PULSE("Импульс"),
    ORBITS("Орбиты"), METRONOME("Метроном"), CONTOUR("Контур");

    companion object {
        fun read(key: String?) = entries.firstOrNull { it.name == key } ?: RIBBON
    }
}

/** A burst of detents previews a single absolute position, bound to the player and song. */
internal data class WatchScrub(val phone: Boolean, val trackId: String, val positionMs: Long) {
    fun matches(remote: Boolean, id: String?) = phone == remote && trackId == id

    companion object {
        const val STEP_MS = 3_000L

        fun turn(previous: WatchScrub?, phone: Boolean, id: String?, positionMs: Long,
                 durationMs: Long, delta: Float): WatchScrub? {
            if (id.isNullOrBlank() || durationMs <= 0L || !delta.isFinite() || abs(delta) < .001f) return null
            // Do not complete the media item and accidentally start the next song.
            val last = durationMs - 1
            val base = (previous?.takeIf { it.matches(phone,id) }?.positionMs ?: positionMs)
                .coerceIn(0L,last)
            val step = abs(delta).coerceIn(1f,4f).roundToInt() * STEP_MS
            val next = if (delta > 0f) base + minOf(step,last - base) else (base - step).coerceAtLeast(0L)
            return WatchScrub(phone,id,next)
        }
    }
}

internal enum class BezelRole(val title:String) {
    SEEK("Перемотка"), VOLUME("Громкость");
    companion object {
        const val PLAYER = "watch.bezel.player"
        const val TILE = "watch.bezel.tile"
        fun read(saved:String?, tile:Boolean) = entries.firstOrNull { it.name == saved }
            ?: if(tile) VOLUME else SEEK
    }
}
