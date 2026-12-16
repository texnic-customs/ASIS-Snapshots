package music.tune.android

import kotlin.math.abs

/** Half-time and double-time are musically close. Unknown tempo is not zero BPM. */
internal fun tempoDistance(a: Float?, b: Float?): Float? {
    if (a == null || b == null || a !in 35f..240f || b !in 35f..240f) return null
    val ratio = maxOf(a,b) / minOf(a,b)
    return minOf(ratio - 1f, abs(ratio * .5f - 1f))
}

/** A session-only, bounded adjustment to the existing Wave score. Missing features are neutral. */
internal class SmartWave(
    examples: List<Track>, recent: List<Track>, likes: Set<String>, dislikes: Set<String>,
    history: List<Pair<String, Double>>, private val profile: (String) -> AudioProfile?,
) {
    private data class Reference(val id: String, val track: Track?, val sound: AudioProfile?, val weight: Double)
    private val references = buildList {
        val added = HashSet<String>()
        val reactions = history.toMap()
        fun include(id: String, track: Track?, intensity: Double) {
            if (id.isBlank() || !added.add(id) || track?.isPodcastEpisode == true) return
            val sound = profile(id)
            if (track != null || sound != null) add(Reference(id, track, sound, intensity))
        }
        examples.take(WAVE_HINTS).forEach { include(it.id, it, 1.65) }
        recent.takeLast(8).asReversed().forEachIndexed { index, t ->
            val weight = when {
                t.id in dislikes -> -1.6
                t.id in likes -> 1.4
                else -> reactions[t.id] ?: (.35 / (index + 1))
            }
            include(t.id, t, weight)
        }
        history.take(32).forEach { (id, w) -> include(id, null, w) }
    }

    fun score(track: Track): Double {
        if (references.isEmpty() || track.isPodcastEpisode) return 0.0
        val p = profile(track.id)
        var score = 0.0
        var strength = 0.0
        for (ref in references) {
            if (track.id == ref.id) continue
            val q = ref.sound
            val t = ref.track
            var evidence = 0.0
            var total = 0.0
            fun vote(v: Double, scale: Double) {
                if (!v.isFinite()) return
                evidence += v.coerceIn(-1.0, 1.0) * scale
                total += scale
            }
            tempoDistance(track.waveBpm ?: p?.tempo, t?.waveBpm ?: q?.tempo)?.let { vote(1 - it / .17, 1.2) }
            val energy = track.waveEnergy ?: p?.energy
            val reference = t?.waveEnergy ?: q?.energy
            if (energy != null && reference != null) vote(1 - abs(energy - reference) / .4, 1.1)
            if (p != null && q != null) {
                p.timbreSimilarity(q)?.let { vote(it.toDouble(), 1.3) }
                vote(1 - abs(p.bass - q.bass) / .35, .65)
                vote(1 - abs(p.brightness - q.brightness) / .4, .45)
                vote(1 - abs(p.pulse - q.pulse) / .4, .5)
                if (p.vocal != null && q.vocal != null) vote(1 - abs(p.vocal - q.vocal) / .5, .5)
            }
            if (t != null) {
                if (!track.language.isNullOrBlank() && track.language == t.language) vote(1.0, .4)
                if (track.year != null && t.year != null) vote(1 - abs(track.year - t.year) / 8.0, .35)
                if (track.duration > 0 && t.duration > 0) vote(1 - abs(track.duration-t.duration)/100_000.0, .2)
            }
            if (total == 0.0) continue
            // A skip discourages close matches. It does not positively train the opposite style.
            val similarity = evidence / maxOf(total, 2.4)
            score += ref.weight * if (ref.weight < 0) maxOf(0.0, similarity) else similarity
            strength += abs(ref.weight)
        }
        return (3.4 * score / maxOf(1.0, strength)).coerceIn(-3.5, 3.5)
    }
}
