package music.tune.android

import android.content.SharedPreferences
import kotlin.math.roundToInt

/** Coordinates are local. Only a single supported mood seed is sent to Rotor. */
internal data class WaveBlend(val x: Int, val y: Int) {
    init { require(x in 0..AXIS && y in 0..AXIS) }
    val weights = intArrayOf((AXIS-x)*(AXIS-y), x*(AXIS-y), x*y, (AXIS-x)*y)

    fun percentages(): IntArray {
        val unit = TOTAL / 100
        val parts = IntArray(4) { weights[it] / unit }
        val byRemainder = weights.indices.sortedByDescending { weights[it] % unit }
        repeat(100 - parts.sum()) { parts[byRemainder[it]]++ }
        return parts
    }

    fun encode() = "$x,$y"

    companion object {
        const val AXIS = 10_000
        const val TOTAL = AXIS * AXIS
        const val PREFIX = "settingMoodEnergy:"
        val seeds = AudioMood.entries.map { PREFIX + it.wire }
        val center = WaveBlend(AXIS/2, AXIS/2)
        fun at(x: Float, y: Float) = WaveBlend(
            (x.coerceIn(0f,1f)*AXIS).roundToInt(), (y.coerceIn(0f,1f)*AXIS).roundToInt()
        )
        fun decode(encoded: String?): WaveBlend? {
            val values = encoded?.split(',') ?: return null
            if (values.size != 2) return null
            val x = values[0].toIntOrNull()?.takeIf { it in 0..AXIS } ?: return null
            val y = values[1].toIntOrNull()?.takeIf { it in 0..AXIS } ?: return null
            return WaveBlend(x,y)
        }

        // Old settings remain exact server filters until the user moves or clears the point.
        fun legacy(settings: Set<String>): WaveBlend? = when (seeds.indexOfFirst { it in settings }) {
            0 -> WaveBlend(0,0)
            1 -> WaveBlend(AXIS,0)
            2 -> WaveBlend(AXIS,AXIS)
            3 -> WaveBlend(0,AXIS)
            else -> null
        }
    }
}

/** Smooth weighted rotation, independent cursors for new sessions and local queue positions. */
internal class WaveMoodRotation(private val blend: WaveBlend, state: String? = null) {
    private val credits = IntArray(4)
    init {
        if (state != null && state.substringBefore(':') == blend.encode()) {
            val parts = state.substringAfter(':',"").split(',').map { it.toIntOrNull() }
            if (parts.size == 4 && parts.all { it != null && it in -200_000_000..200_000_000 } &&
                parts.sumOf { it ?: 0 } == 0) {
                for (i in credits.indices) credits[i] = parts[i] ?: 0
            }
        }
    }

    fun encode() = blend.encode() + ":" + credits.joinToString(",")

    fun peek(): Int {
        var best = -1
        for (i in credits.indices) if (blend.weights[i] > 0 &&
            (best < 0 || credits[i]+blend.weights[i] > credits[best]+blend.weights[best])) best = i
        return best
    }

    fun next(): Int {
        val best = peek()
        for (i in credits.indices) credits[i] += blend.weights[i]
        credits[best] -= WaveBlend.TOTAL
        return best
    }
}

internal fun waveSessionSeeds(station: List<String>, settings: Set<String>, rotation: WaveMoodRotation?): List<String> {
    if (station != listOf(HOME_SEED)) return station
    if (rotation == null) return station + settings
    return station + settings.filterNot { it.startsWith(WaveBlend.PREFIX) } + WaveBlend.seeds[rotation.next()]
}

internal object WaveMoodPrefs {
    private const val POINT = "waveBlendXY"
    private const val CURSOR = "waveBlendCursor"
    const val CHIP = "local:waveMood"
    fun get(prefs: SharedPreferences) = WaveBlend.decode(prefs.getString(POINT,null))

    @Synchronized fun save(prefs: SharedPreferences, settings: Set<String>, blend: WaveBlend?) {
        val clean = if (blend == null) settings else settings.filterNot { it.startsWith(WaveBlend.PREFIX) }.toSet()
        val edit = prefs.edit().putStringSet("waveSettings",clean.toSet()).putString(POINT,blend?.encode())
        if (get(prefs) != blend) edit.remove(CURSOR)
        edit.apply()
    }

    // Advance only after successful creation, never on a failed request, more tracks or a cache hit.
    fun start(api: MusicApi, prefs: SharedPreferences, uid: String, station: List<String>, key: WaveReturn.Key?,
              active:()->Boolean): Wave {
        if (station != listOf(HOME_SEED)) return api.startWave(station)
        val settings = key?.seeds ?: prefs.getStringSet("waveSettings",emptySet()).orEmpty()
        val blend = if (key == null) get(prefs) else key.blend
        if (blend == null) return api.startWave(waveSessionSeeds(station,settings,null),active)
        val prefix = digest(uid) + ":"
        val previous = prefs.getString(CURSOR,null)
        val rotation = WaveMoodRotation(blend, previous?.removePrefix(prefix))
        val wave = api.startWave(waveSessionSeeds(station,settings,rotation),active)
        synchronized(this) {
            if (active() && wave.tracks.isNotEmpty() && get(prefs) == blend && prefs.getString(CURSOR,null) == previous)
                prefs.edit().putString(CURSOR,prefix + rotation.encode()).apply()
        }
        return wave
    }
}

internal suspend fun MusicStore.startWaveWithPreferences(uid: String, station: List<String>, key: WaveReturn.Key? = null): Wave {
    val prefs = preferences
    val context=kotlinx.coroutines.currentCoroutineContext()
    return online { WaveMoodPrefs.start(this,prefs,uid,station,key) {
        context[kotlinx.coroutines.Job]?.isActive!=false && this@startWaveWithPreferences.profile.value?.uid==uid
    } }
}

/** Use existing DSP profiles or the weaker energy/tempo hints already included in the response. */
internal class WaveMoodRank(private val blend: WaveBlend, private val profile: (String) -> AudioProfile?) {
    private val cursor = WaveMoodRotation(blend)
    @Synchronized fun peek() = cursor.peek()
    @Synchronized fun next() = cursor.next()

    fun bias(track: Track): DoubleArray? {
        if (track.isPodcastEpisode) return null
        val local = profile(track.id)
        val value = local ?: if (track.waveEnergy != null || track.waveBpm != null)
            AudioProfile(track.waveEnergy ?: .5f,.5f,.5f,track.waveBpm ?: 125f,.5f,AudioMood.CALM)
        else return null
        val confidence = if (local == null) .5 else 1.0
        // Match desktop scoring, keeping tempo and brightness independent.
        val tempo = ((value.tempo - 95f) / 60f).coerceIn(0f,1f)
        val drive = if (local != null) .45 * value.energy + .20 * value.pulse + .10 * value.bass + .25 * tempo
                    else .65 * value.energy + .35 * tempo
        val light = if (local != null) .60 * value.brightness + .20 * value.pulse + .10 * value.energy + .10 * tempo
                    else .5 + .55 * (drive - .5)
        val scores = doubleArrayOf(drive - .5, light - .5, .5 - drive, .5 - light)
        if (scores.any { !it.isFinite() }) return null
        val average = scores.indices.sumOf { scores[it] * blend.weights[it] / WaveBlend.TOTAL }
        return DoubleArray(4) { confidence * (2 * scores[it] + average) }
    }
}

/** The next page continues the local cadence even after the history window fills up. */
internal class WavePageMood {
    private var active: Pair<String,WaveBlend>? = null
    private var rank: WaveMoodRank? = null

    @Synchronized fun forSession(session: String, blend: WaveBlend?, profile: (String) -> AudioProfile?): WaveMoodRank? {
        val key = blend?.let { session to it }
        if (key != active) {
            active = key
            rank = blend?.let { WaveMoodRank(it,profile) }
        }
        return rank
    }
}

internal const val WAVE_GENRE_PREVIEW=6
private val genreOrder = listOf(
    "поп pop попмузыка",
    "рок rock",
    "хипхоп hiphop хипхопирэп hiphoprap",
    "рэп rap",
    "электроника electronic electronics электроннаямузыка",
    "метал металл metal",
    "танцевальная танцевальнаямузыка dance",
    "русскийрок rusrock russianrock",
    "инди indie",
    "альтернатива alternative",
    "фонк phonk",
    "rnb rb рнб",
    "шансон chanson",
    "классика classical classic классическаямузыка",
    "джаз jazz",
    "панк punk",
    "блюз blues",
    "регги reggae",
).flatMapIndexed { index, aliases -> aliases.split(' ').map { it to index } }.toMap()

// Limit the picker only. Never invent IDs for missing stations or erase a saved genre.
internal fun waveFilterGenres(genres: List<Pair<String,String>>, selected: Set<String>, expanded: Boolean): List<Pair<String,String>> {
    fun key(s: String) = s.lowercase().filter(Char::isLetterOrDigit)
    val sorted = genres.sortedBy { (title,seed) ->
        genreOrder[key(title)] ?: genreOrder[key(seed.removePrefix("genre:"))] ?: Int.MAX_VALUE
    }
    val limit = WAVE_GENRE_PREVIEW + if (expanded) 12 else 0
    val index = sorted.indexOfFirst { it.second in selected }
    return if (index>=limit) sorted.take(limit-1) + sorted[index] else sorted.take(limit)
}
