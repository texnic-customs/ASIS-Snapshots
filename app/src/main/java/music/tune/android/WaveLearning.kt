package music.tune.android

import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.pow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

internal enum class WaveSignal { COMPLETED, SKIPPED }

/** Measure only intervals in which the player was actually playing. Seeks
 * cannot increase this clock. Playback speed converts elapsed time to media time. */
internal class WaveProgress(private var durationMs: Long, initialPositionMs: Long = 0) {
    internal val generation = learningGeneration.get()
    private var invalid = initialPositionMs > 1_000L
    private var started: Long? = null
    private var speed = 1.0
    private var heard = 0.0

    fun start(at: Long, rate: Float, actualDurationMs: Long = 0L) {
        pause(at)
        if (actualDurationMs > 0) durationMs = actualDurationMs
        started = at
        speed = rate.takeIf { it.isFinite() && it > 0f }?.toDouble() ?: 1.0
    }

    fun changeSpeed(at: Long, rate: Float) {
        if (started != null) start(at, rate)
    }

    private fun elapsed(at: Long) = heard + (started?.let { (at - it).coerceAtLeast(0L) } ?: 0L) * speed

    fun pause(at: Long) {
        heard = elapsed(at)
        started = null
    }

    fun invalidate() { invalid = true }

    // A delayed extension of the radio queue must use the time at the tap.
    class Next internal constructor(val owner: WaveProgress, val heardMs: Double)
    fun next(at: Long) = Next(this, elapsed(at))

    fun result(automatic: Boolean, next: Next? = null): WaveSignal? {
        if (invalid || durationMs <= 0 || generation != learningGeneration.get()) return null
        val played = if (automatic) heard else next?.takeIf { it.owner === this }?.heardMs ?: return null
        return when {
            played >= durationMs * .85 -> WaveSignal.COMPLETED
            !automatic && played > 0 && played < minOf(30_000.0, durationMs * .25) -> WaveSignal.SKIPPED
            else -> null
        }
    }
}

private const val DAY_MS = 86_400_000L
private const val MAX_EVENTS = 200
private val identifier = Regex("[a-zA-Z0-9._-]{1,96}")
private val genreName = Regex("[\\p{L}\\p{N} ._&+-]{1,48}")

private fun identifiers(values: List<String>, limit: Int): List<String> =
    values.asSequence().filter(identifier::matches).distinct().take(limit).toList()

private fun genres(values: List<String>) = values.asSequence()
    .map { it.trim().lowercase(Locale.ROOT) }.filter(genreName::matches).distinct().take(4).toList()

/** First credited artist is the lead, the other credits are collaborations.
 * Keep only bounded IDs and genre tags, never Track.stored() or player URLs. */
private data class WaveEvent(
    val at: Long, val id: String, val skipped: Boolean, val artists: List<String>,
    val related: List<String>, val tags: List<String>,
) {
    fun encode() = JSONObject().put("at", at).put("id", id).put("skip", skipped)
        .put("a", JSONArray(artists)).put("r", JSONArray(related)).put("g", JSONArray(tags))

    companion object {
        fun read(row: JSONObject): WaveEvent? {
            val id = row.text("id")?.takeIf(identifier::matches) ?: return null
            if (row.opt("skip") !is Boolean) return null
            fun values(key: String) = row.arr(key).items().filterIsInstance<String>()
            return WaveEvent(row.optLong("at"), id, row.optBoolean("skip"), identifiers(values("a"), 8),
                identifiers(values("r"), 12), genres(values("g")))
        }
    }
}

/** Immutable snapshot for one ranking pass. A repeat cannot outweigh an
 * entire artist catalogue. For each recording use only the latest reaction. */
internal class WaveLearning private constructor(private val events: List<WaveEvent>, private val now: Long) {
    constructor() : this(emptyList(), System.currentTimeMillis())

    val count get() = events.size
    private val latest = events.asReversed().distinctBy { it.id }
    val skipped: Set<String> = latest.filter { it.skipped && now - it.at <= 2 * DAY_MS }
        .mapTo(mutableSetOf()) { it.id }
    private val weighted by lazy {
        latest.map { event ->
            val decay = .5.pow((now - event.at).toDouble() / (5 * DAY_MS))
            event to (decay * if (event.skipped) -1.35 else 1.0)
        }
    }

    // A compact snapshot of existing signals for the opt-in acoustic ranker.
    // Reusing the same retention and reset rules avoids a second listening log.
    fun acousticHistory() = weighted.take(32).map { (event, weight) -> event.id to weight }

    fun score(track: Track): Double {
        if (count == 0 || track.isPodcastEpisode) return 0.0
        val artists = identifiers(track.artists.map { it.id }, 8)
        val related = identifiers(track.similarArtists, 12)
        val tags = genres(track.genres)
        var artist = 0.0
        var genre = 0.0
        for ((event, weight) in weighted) {
            artist += weight * when {
                artists.isNotEmpty() && artists.first() == event.artists.firstOrNull() -> 1.8
                artists.any { it in event.artists } -> 1.1
                artists.any { it in event.related } || related.any { it in event.artists } -> .65
                else -> 0.0
            }
            if (tags.any { it in event.tags }) genre += weight * .24
        }
        val total = artist.coerceIn(-4.8, 4.8) + genre.coerceIn(-1.2, 1.2)
        return if (track.id in skipped) minOf(total, -3.0) else total
    }

    fun encode() = JSONArray(events.map { it.encode() }).toString()

    fun append(track: Track, signal: WaveSignal, at: Long): WaveLearning {
        if (track.isPodcastEpisode || !identifier.matches(track.id)) return this
        val event = WaveEvent(at, track.id, signal == WaveSignal.SKIPPED,
            identifiers(track.artists.map { it.id }, 8), identifiers(track.similarArtists, 12), genres(track.genres))
        return snapshot(events + event, maxOf(at, events.lastOrNull()?.at ?: at))
    }

    companion object {
        private fun snapshot(events: List<WaveEvent>, now: Long) = WaveLearning(events
            .filter { it.at in (now - 14 * DAY_MS)..now }.sortedBy { it.at }.takeLast(MAX_EVENTS), now)

        fun read(raw: String, now: Long): WaveLearning {
            val rows = optional { JSONArray(raw).objects() }.orEmpty()
            return snapshot(rows.mapNotNull(WaveEvent::read), now)
        }
    }
}

// Serialize read-modify-write across the service, settings and background
// ranking. Clearing invalidates both current playback and queued writes.
private val learningGeneration = AtomicLong()
private fun learningKey(uid: String) = "wave-learning:" + digest(uid)

internal fun MusicStore.learningEnabled() = wavePrefs().let { it.enabled && it.learn }

internal fun MusicStore.waveLearning(uid: String): WaveLearning = synchronized(learningGeneration) {
    if (profile.value?.uid != uid) return@synchronized WaveLearning()
    val key = learningKey(uid)
    val raw = preferences.getString(key, null) ?: return@synchronized WaveLearning()
    val snapshot = WaveLearning.read(raw, System.currentTimeMillis())
    val kept = snapshot.encode()
    if (kept != raw) {
        val edit = preferences.edit()
        if (snapshot.count == 0) edit.remove(key) else edit.putString(key, kept)
        edit.apply()
    }
    if (learningEnabled()) snapshot else WaveLearning()
}

internal fun MusicStore.recordWaveSignal(uid: String, track: Track, signal: WaveSignal, generation: Long,
                                        djGroup: Int? = null) {
    val at = System.currentTimeMillis()
    // A queued write must never follow the user onto another audio output.
    val sourceRoute = tasteRoute(uid)
    scope.launch(Dispatchers.IO) {
        synchronized(learningGeneration) {
            if (generation != learningGeneration.get() || profile.value?.uid != uid || !learningEnabled()) return@synchronized
            val key = learningKey(uid)
            val raw = preferences.getString(key, null) ?: "[]"
            val updated = WaveLearning.read(raw, System.currentTimeMillis()).append(track, signal, at)
            val editor = preferences.edit().putString(key, updated.encode())
            if (wavePrefs().smart && sourceRoute != null && sourceRoute == tasteRoute(uid)) sourceRoute.let { route ->
                editor.putString(route,routeHistory(route).append(track,signal,at).encode())
            }
            if (djGroup != null && djGroup in 0..3) {
                val bucket = djKey(uid, djGroup)
                val next = DjFeedback.read(preferences.getInt(bucket, 0)).update(signal)
                editor.putInt(bucket, next.packed())
            }
            editor.apply()
        }
    }
}

internal fun MusicStore.clearWaveLearning(onlyRecommendations: Boolean = false) = synchronized(learningGeneration) {
    val uid = profile.value?.uid ?: return@synchronized
    learningGeneration.incrementAndGet()
    val editor = preferences.edit().remove(learningKey(uid))
    if (onlyRecommendations) return@synchronized editor.apply()
    preferences.all.keys.filter { it.startsWith("routeTaste:"+digest(uid)+":") && it.count { c -> c == ':' } == 2 }.forEach { editor.remove(it) }
    for (group in 0..3) editor.remove(djKey(uid, group))
    editor.apply()
}
