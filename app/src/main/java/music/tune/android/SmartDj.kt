package music.tune.android

import android.content.SharedPreferences
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlin.math.roundToInt

// DJ and the ordinary fader retain separate preferences. Keep earlier explicit
// choices (including users who previously turned off every fade) on upgrade.
internal fun djEnabled(prefs: SharedPreferences) = !BuildConfig.IS_WATCH &&
    prefs.getBoolean("smartDj", !prefs.contains("crossfade") && !prefs.getBoolean("gaplessAlbums", false))

internal const val MANUAL_BLEND = "manualBlend"

internal fun manualBlendEnabled(prefs: SharedPreferences) = !BuildConfig.IS_WATCH &&
    prefs.getBoolean(MANUAL_BLEND, djEnabled(prefs))

internal fun ordinaryBlendSeconds(prefs: SharedPreferences): Int {
    val seconds = prefs.getInt("crossfade", -1)
    if (!prefs.getBoolean("autoBlend", seconds != 0)) return 0
    return seconds.takeIf { it in 1..15 } ?: -1
}

internal fun djFadeSetting(setting: Int, dj: Boolean, pure: Boolean): Int = when {
    pure -> 0
    dj -> DJ_AUTO_SECONDS
    else -> setting
}

internal fun skipAlbumBlend(a: Track, b: Track, gapless: Boolean) =
    gapless && !a.album?.id.isNullOrBlank() && a.album?.id == b.album?.id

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

internal fun MusicStore.adaptiveFade(a: Track, b: Track, base: FadeWindow, albumDuration: Long? = null): FadeWindow? {
    val tail = djEdge(a.id,false)
    val head = djEdge(b.id,true)
    if (albumDuration != null) {
        when (val join = albumJoin(tail, head, albumDuration)) {
            AlbumJoin.Native -> {
                // Only a positively identified continuous master should use the
                // in-place bridge. Missing scan data (metered link, late seek)
                // gets a gentle unwarped crossfade instead.
                if (tail?.signature != null && head?.signature != null &&
                    abs(tail.durationMs-albumDuration) <= 40L) {
                    return FadeWindow(albumDuration-500, albumDuration, 0,160, join=true)
                }
                return ordinaryWindow(base, albumDuration, b.duration, 2)
            }
            AlbumJoin.Regular -> Unit
            is AlbumOverlap -> return FadeWindow(albumDuration - join.spanMs, albumDuration, 0,
                join.spanMs, albumOverlap = join)
        }
    }
    val cues = djCues(base,tail,head) ?: return null
    val from = tail?.profile ?: audioProfiles.get(a.id)
    val to = head?.profile ?: audioProfiles.get(b.id)
    val raw = smartDjWindow(a,b,cues,from,to)
    val automatic = albumDuration != null || base.end - base.start > 15_000L
    val planned = phraseMix(raw,tail,head,automatic)
    val uid = profile.value?.uid ?: return planned
    if (!learningEnabled()) return planned
    val tempo = from?.tempo?.takeIf { from.pulse >= .15f } ?: a.waveBpm ?: return planned
    val distance = tempoDistance(tempo, to?.tempo?.takeIf { to.pulse >= .15f } ?: b.waveBpm) ?: return planned
    val voices = (from?.vocal ?: 0f) > .6f && (to?.vocal ?: 0f) > .6f
    val group = (if (distance > .055f) 2 else 0) + (if (voices) 1 else 0)
    val memory = DjFeedback.read(preferences.getInt(djKey(uid, group), 0))
    val learned = memory.shorten(raw, tempo)
    return (if (learned == raw) planned else phraseMix(learned,tail,head,automatic)).copy(djGroup = group)
}

/** Bound the cue points before the DJ plans its transient and tempo alignment. */
internal fun smartDjWindow(a: Track, b: Track, base: FadeWindow, from: AudioProfile?, to: AudioProfile?): FadeWindow {
    val limit = minOf(base.end - base.start, base.incomingEnd - base.incomingStart)
    if (limit < 800L) return base
    val tempo = from?.tempo?.takeIf { from.pulse >= .15f } ?: a.waveBpm
    val distance = tempoDistance(tempo, to?.tempo?.takeIf { to.pulse >= .15f } ?: b.waveBpm)
    val first = from?.energy ?: a.waveEnergy
    val second = to?.energy ?: b.waveEnergy
    val energy = if (first != null && second != null) abs(first - second) else null
    val difference = if (a.loudness != null && b.loudness != null) abs(a.loudness - b.loudness) else null
    val voices = (from?.vocal ?: 0f) > .6f && (to?.vocal ?: 0f) > .6f
    if (distance == null && energy == null && difference == null && !voices) return base
    var span = limit
    // Keep overlapping lead vocals short and avoid long blends of incompatible beats.
    val longMix = limit > 5_000L
    if (voices) span = minOf(span, if (longMix) 7_500L else 3_200L)
    if ((energy ?: 0f) > .42f || (difference ?: 0.0) > 7.0) span = minOf(span, if (longMix) 9_000L else 3_800L)
    if (distance != null && tempo != null) {
        span = when {
            distance > .15f -> minOf(span, if (longMix) 6_000L else 3_000L)
            distance > .085f -> minOf(span, if (longMix) 10_000L else 4_500L)
            else -> span
        }
        val beat = 60_000.0 / tempo
        val count = (span / beat).toInt()
        if (count >= 2) {
            val beats = if (longMix) count else if (count >= 8) count / 4 * 4 else count
            span = minOf(span, (beats * beat).roundToLong())
        }
    }
    return base.copy(start = base.end - span, incomingEnd = base.incomingStart + span)
}

internal fun SettingsGroup.mixOptions(prefs: SharedPreferences, activity: MainActivity,
                                      dark: Boolean = false, refresh: () -> Unit) {
    val smart = djEnabled(prefs)
    val pure = prefs.getBoolean("pureAudio",false)
    val manual = manualBlendEnabled(prefs)
    toggle("Умный DJ", smart && !pure,
        if (pure) "Недоступен в Pure Audio" else "Ритм, темп и фильтры. Возможен дополнительный трафик",
        enabled = !pure, keywords = "диджей диджэй сведение микс ритм плавный переход автосведение") {
        prefs.edit().putBoolean(MANUAL_BLEND, manual).putBoolean("smartDj", it).apply()
        refresh()
    }
    if (!BuildConfig.IS_WATCH) toggle("Плавно при переходе вперёд", manual && !pure,
        when {
            pure -> "Недоступно в Pure Audio"
            !manual -> "Обе кнопки переключают сразу"
            smart -> "Вперёд с коротким DJ-переходом. Назад сразу"
            else -> "Вперёд с плавной сменой громкости. Назад сразу"
        }, enabled = !pure, keywords = "плавный переход вручную далее назад вперед вперёд переключение трека") {
        prefs.edit().putBoolean(MANUAL_BLEND, it).apply()
        refresh()
    }
    if (!BuildConfig.IS_WATCH) toggle("«Назад» начинает трек заново", prefs.getBoolean(PreviousPress.KEY, false),
        "Одно нажатие вернёт к началу песни. Два быстрых включат предыдущую.",
        keywords = "назад повтор с начала предыдущий трек двойное нажатие") {
        prefs.edit().putBoolean(PreviousPress.KEY, it).apply()
        refresh()
    }
    if (smart || pure) return
    val seconds = ordinaryBlendSeconds(prefs)
    toggle("Автосведение", seconds != 0,
        if (seconds == 0) "Слушать треки целиком" else "Плавный переход без эффектов и перемотки",
        keywords = "кроссфейд crossfade длительность секунды плавный переход") {
        prefs.edit().putBoolean("autoBlend", it).apply()
        refresh()
    }
    if (seconds == 0) return
    val choices = listOf(-1) + (1..15)
    val labels = choices.map { if (it == -1) "Авто" else "$it с" }
    val index = choices.indexOf(seconds)
    line("Длительность", labels[index], chevron = true, keywords = "плавный переход секунды автосведение") {
        activity.tuneChoices("Плавный переход", labels, index, dark) { selected ->
            prefs.edit().putInt("crossfade", choices[selected]).apply()
            refresh()
        }
    }
}
