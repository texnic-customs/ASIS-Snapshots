package music.tune.android

import android.content.SharedPreferences
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlin.math.roundToInt

// Four anonymous counters per account. No song IDs or audio are stored by the DJ.
internal fun djKey(uid: String, group: Int) = "dj.v1." + digest(uid) + "." + group

internal data class DjFeedback(val completed: Int = 0, val skipped: Int = 0) {
    companion object {
        fun read(value: Int) = DjFeedback((value ushr 8).coerceAtMost(32), (value and 255).coerceAtMost(32))
    }

    fun packed() = completed * 256 + skipped
    fun update(signal: WaveSignal): DjFeedback {
        val decay = if (completed + skipped >= 32) 2 else 1
        return DjFeedback(completed / decay + if (signal == WaveSignal.COMPLETED) 1 else 0,
            skipped / decay + if (signal == WaveSignal.SKIPPED) 1 else 0)
    }

    // Beta(1,4) prior. One bad handoff never changes the next transition.
    fun shorten(window: FadeWindow, tempo: Float): FadeWindow {
        if (completed + skipped < 3 || tempo !in 35f..240f) return window
        val risk = (skipped + 1.0) / (completed + skipped + 5.0)
        val fraction = (risk - .25).coerceIn(0.0, .4)
        val span = window.end - window.start
        val beat = 60_000.0 / tempo
        val cut = minOf((span * fraction / beat).roundToInt(), (span * .4 / beat).toInt())
        val ms = (cut * beat).roundToLong()
        if (ms <= 0L || span - ms < 600L) return window
        return window.copy(start = window.start + ms, incomingEnd = window.incomingEnd - ms)
    }
}

internal fun MusicStore.adaptiveFade(a: Track, b: Track, base: FadeWindow): FadeWindow {
    val from = audioProfiles.get(a.id)
    val to = audioProfiles.get(b.id)
    val planned = smartDjWindow(a, b, base, from, to)
    val uid = profile.value?.uid ?: return planned
    if (!learningEnabled()) return planned
    val tempo = a.waveBpm ?: from?.tempo ?: return planned
    val distance = tempoDistance(tempo, b.waveBpm ?: to?.tempo) ?: return planned
    val voices = (from?.vocal ?: 0f) > .6f && (to?.vocal ?: 0f) > .6f
    val group = (if (distance > .055f) 2 else 0) + (if (voices) 1 else 0)
    val memory = DjFeedback.read(preferences.getInt(djKey(uid, group), 0))
    return memory.shorten(planned, tempo).copy(djGroup = group)
}

/** Never move a cue outside the selected fade or stretch either recording. */
internal fun smartDjWindow(a: Track, b: Track, base: FadeWindow, from: AudioProfile?, to: AudioProfile?): FadeWindow {
    val limit = minOf(base.end - base.start, base.incomingEnd - base.incomingStart)
    if (limit < 800L) return base
    val tempo = a.waveBpm ?: from?.tempo
    val distance = tempoDistance(tempo, b.waveBpm ?: to?.tempo)
    val first = a.waveEnergy ?: from?.energy
    val second = b.waveEnergy ?: to?.energy
    val energy = if (first != null && second != null) abs(first - second) else null
    val difference = if (a.loudness != null && b.loudness != null) abs(a.loudness - b.loudness) else null
    val voices = (from?.vocal ?: 0f) > .6f && (to?.vocal ?: 0f) > .6f
    if (distance == null && energy == null && difference == null && !voices) return base
    var span = limit
    // Keep overlapping lead vocals short and avoid long blends of incompatible beats.
    if (voices) span = minOf(span, 1_800L)
    if ((energy ?: 0f) > .35f || (difference ?: 0.0) > 6.0) span = minOf(span, 2_500L)
    if (distance != null && tempo != null) {
        span = when {
            distance > .12f -> minOf(span, 1_400L)
            distance > .055f -> minOf(span, 2_400L)
            else -> span
        }
        val beat = 60_000.0 / tempo
        val count = (span / beat).toInt()
        if (count >= 2) {
            val beats = if (count >= 4) count / 4 * 4 else count
            span = minOf(span, (beats * beat).roundToLong())
        }
    }
    return base.copy(start = base.end - span, incomingEnd = base.incomingStart + span)
}

internal fun SettingsGroup.mixOptions(prefs: SharedPreferences) {
    toggle("Умный DJ", prefs.getBoolean("smartDj", false),
        "Учитывает темп, энергию и вокал. При включённом обучении волны подстраивает длину сведения по пропускам и дослушиваниям.") {
        prefs.edit().putBoolean("smartDj", it).apply()
    }
    toggle("Альбомы без пауз", prefs.getBoolean("gaplessAlbums", false),
        "Внутри одного альбома доигрывает треки полностью и соединяет без наложения.") {
        prefs.edit().putBoolean("gaplessAlbums", it).apply()
    }
}
