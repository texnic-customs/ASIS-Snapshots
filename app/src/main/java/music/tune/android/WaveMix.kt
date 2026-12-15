package music.tune.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import kotlin.random.Random

/** Local additions use the already returned queue. Never add a local ID to rotor requests. */
internal object PersonalWave {
    fun accepts(source: PlayContext): Boolean =
        source.kind == "radio" && source.item == "user:onyourwave" && !source.wave.isNullOrBlank()

    fun mix(
        source: PlayContext,
        incoming: List<Track>,
        recent: List<Track>,
        tracks: List<Track>,
        dislikes: Set<String>,
    ): List<Track> {
        if (!accepts(source) || incoming.isEmpty() || tracks.isEmpty()) return incoming
        val ids = tracks.mapTo(mutableSetOf()) { it.id }
        if (incoming.any { it.id in ids }) return incoming
        val pool = tracks.distinctBy { it.id }.filter {
            AlternateVersions.isSyntheticTrackId(it.id) && it.id !in dislikes && !it.unavailable
        }
        if (pool.isEmpty()) return incoming

        // Reconstruct the spacing from the actual queue, even across app restarts.
        // The player retains at least the previous 30 entries when trimming its history.
        val random = Random(source.wave.hashCode())
        val first = random.nextInt(6, 12)
        val gap = random.nextInt(30, 45)
        val selection = Random(source.wave.hashCode() xor incoming.first().id.hashCode())
        val last = recent.indexOfLast { it.id in ids }
        var previous = recent.getOrNull(last)?.id
        var offset = if (last < 0) {
            val available = recent.size + incoming.size
            if (available < 6) return incoming
            minOf(first, available) - recent.size
        } else gap - (recent.lastIndex - last)
        offset = offset.coerceAtLeast(0)
        if (offset > incoming.size) return incoming

        val result = ArrayList<Track>(incoming.size + 1)
        var start = 0
        while (offset <= incoming.size) {
            result.addAll(incoming.subList(start, offset))
            val candidates = if (pool.size == 1) pool else pool.filterNot { it.id == previous }
            val chosen = candidates.random(selection)
            result.add(chosen)
            previous = chosen.id
            start = offset
            offset += gap
        }
        result.addAll(incoming.subList(start, incoming.size))
        return result
    }

    fun remoteQueue(queue: List<Track>): List<String> = queue
        .filterNot { AlternateVersions.isSyntheticTrackId(it.id) }
        .takeLast(30)
        .map { if (AlternateVersions.isSyntheticAlbumId(it.album?.id)) it.id else it.fullId }

    fun remoteContext(item: String?): String? = item?.takeUnless { text ->
        text.split(',').any { seed ->
            val key = seed.trim()
            val id = key.substringAfter(':').substringBefore(':')
            when (key.substringBefore(':')) {
                "artist" -> AlternateVersions.isSyntheticArtistId(id)
                "album" -> AlternateVersions.isSyntheticAlbumId(id)
                "track" -> AlternateVersions.isSyntheticTrackId(id)
                else -> AlternateVersions.isSyntheticTrackId(key) || PersonalSongs.privateAlbum(key) || PersonalSongs.privateArtist(key)
            }
        }
    }
}

internal suspend fun MusicStore.withPersonalWave(
    source: PlayContext,
    incoming: List<Track>,
    recent: List<Track> = emptyList(),
): List<Track> {
    if (!PersonalWave.accepts(source) || incoming.isEmpty()) return incoming
    val uid = profile.value?.uid ?: return incoming
    val learning = withContext(Dispatchers.IO) { waveLearning(uid) }
    if (uid != profile.value?.uid) throw MusicError("Аккаунт сменился")
    val ranked = tuneWave(incoming, recent, learning)
    if (!preferences.getBoolean("personalWave", true)) return ranked
    val tracks = withContext(Dispatchers.IO) { optional { personal.waveTracks() }.orEmpty() }
    if (uid != profile.value?.uid || !preferences.getBoolean("personalWave", true)) return ranked
    return PersonalWave.mix(source, ranked, recent, tracks, dislikes.value + learning.skipped)
}

internal class WaveMix(private val store: MusicStore) {
    private var session: String? = null
    private var untilInsert = 12

    suspend fun incorporate(uid: String, source: PlayContext, incoming: List<Track>, recent: List<Track>): List<Track> {
        val result = withExtras(uid, source, incoming, recent)
        return store.withPersonalWave(source, result, recent)
    }

    private suspend fun withExtras(uid: String, source: PlayContext, incoming: List<Track>, recent: List<Track>): List<Track> {
        if (source.kind != "radio" || source.wave == null || source.isArtistStation() || incoming.isEmpty()) return incoming
        val preferences = store.preferences
        val restored = preferences.getBoolean("restoredInWave", true) &&
            (store.alternateEnabled || store.catalogEnabled) &&
            (PersonalWave.accepts(source) || preferences.contains("restoredInWave"))
        val uploads = preferences.getBoolean("uploadsInWave", false)
        if (!restored && !uploads) return incoming
        if (session != source.wave) {
            session = source.wave
            untilInsert = Random.nextInt(10, 16)
            store.waveTaste.resetWaveSession()
        }
        if (incoming.size < untilInsert) {
            untilInsert -= incoming.size
            return incoming
        }
        val offset = (untilInsert - 1).coerceIn(0, incoming.size)
        val key = "waveExtrasPlayed:${digest(uid)}"
        val seen = optional { JSONObject(preferences.getString(key, "{}").orEmpty()) } ?: JSONObject()
        val now = System.currentTimeMillis()
        val week = 7 * 86_400_000L
        val excluded = (recent + incoming).map { it.id }.toSet() + store.dislikes.value
        val likes = store.likes.value
        val recentTracks = recent.takeLast(25) + incoming
        val recentArtistIds = recentTracks.flatMap { it.artists }.map { it.id }.filter(String::isNotBlank).toSet()
        val recentArtistNames = recentTracks.flatMap { it.artists }.map { WaveTaste.normName(it.title) }.filter(String::isNotEmpty).toSet()
        val likedArtists = (
            store.savedCards.value.filter { it.startsWith("ARTIST::") }.map { it.removePrefix("ARTIST::") } +
                store.waveTaste.likedArtists()
            ).distinct()

        val baseSeeds = source.item.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }
        val settings = if (baseSeeds == listOf("user:onyourwave")) {
            preferences.getStringSet("waveSettings", emptySet()).orEmpty()
        } else emptySet()
        val recentProfiles = recent.takeLast(12).mapNotNull { store.audioProfiles.get(it.id) }
        val (repelledArtists, repelledGenres) = store.waveTaste.sessionRepelled()
        val ctx = WaveContext.fromSeeds(
            baseSeeds + settings,
            recentProfiles,
            recent.takeLast(8),
            repelledArtists,
            repelledGenres,
        )
        if (ctx.blockedWave) return incoming

        val simSeeds = (listOfNotNull(ctx.focusArtist) + likedArtists.take(4)).distinct()
            .filterNot { store.versions.isSyntheticArtistId(it) || store.versions.isSyntheticTrackId(it) }
        store.waveTaste.loadSimilar(simSeeds, store.scope) { id -> store.api().similarArtistIds(id) }

        val (candidates, historySet) = withContext(Dispatchers.IO) {
            val catalogHistory = if (store.catalogEnabled) store.catalogLibrary.historyEntries(uid).map { it.first } else emptyList()
            val listenHistory = store.listening.recentTrackIds(uid)
            val allHistory = (catalogHistory + listenHistory).toSet()

            val own = if (uploads) {
                (likes + allHistory).asSequence().distinct()
                    .filter { !it.all(Char::isDigit) && !store.versions.isSyntheticTrackId(it) && it !in excluded && now - seen.optLong(it) > week }
                    .take(100).toList()
                    .let { ids -> if (ids.isEmpty()) emptyList() else optional { store.api().tracks(ids) }.orEmpty().filter { it.uploaded } }
            } else emptyList()

            val catalog = if (restored) {
                val ids = (recentArtistIds + likedArtists).flatMap { store.versions.artistInsertions(it).first } +
                    likes.filter { store.versions.hasAudio(it) } +
                    allHistory.filter { store.versions.hasAudio(it) } +
                    (if (store.catalogEnabled) store.versions.catalogWaveTrackIds() else emptyList())
                ids.asSequence().distinct()
                    .filter {
                        it !in excluded && now - seen.optLong(it) > week &&
                            (store.versions.hasFckAudio(it) || store.versions.isCatalogTrack(it)) &&
                            store.allowsPluginAudio(uid, it)
                    }
                    .mapNotNull { store.versions.synthetic(it) }
                    .filter { tr ->
                        store.versions.isSyntheticTrackId(tr.id) || tr.originalAvailable == false
                    }
                    .take(150).toList()
            } else emptyList()

            (own.map { it to true } + catalog.map { it to false }) to allHistory
        }
        if (store.profile.value?.uid != uid || candidates.isEmpty()) return incoming

        // Use profiles already captured by the player. Resolving all candidates here
        // would fetch unselected audio from remote repositories in the background.
        val scored = candidates.mapNotNull { (track, isUgc) ->
            val score = store.waveTaste.scoreWaveCandidate(
                track = track,
                likedTrack = track.id in likes,
                inHistory = track.id in historySet,
                isUgc = isUgc,
                profile = store.audioProfiles.get(track.id),
                ctx = ctx,
                recentArtistIds = recentArtistIds,
                recentArtistNames = recentArtistNames,
                likedArtistIds = likedArtists,
            ) ?: return@mapNotNull null
            if (score < WaveTaste.WAVE_PASS) return@mapNotNull null
            track to score.coerceAtLeast(0.1)
        }
        if (scored.isEmpty()) return incoming
        val chosenIdx = WaveTaste.pickWeighted(scored.map { it.second }, Random.nextDouble()) ?: return incoming
        val chosen = scored[chosenIdx].first

        untilInsert = Random.nextInt(10, 16) - (incoming.size - offset).coerceAtMost(8)
        seen.put(chosen.id, now)
        val iterator = seen.keys()
        while (iterator.hasNext()) {
            val id = iterator.next()
            if (now - seen.optLong(id) > week) iterator.remove()
        }
        preferences.edit().putString(key, seen.toString()).apply()
        return incoming.take(offset) + chosen + incoming.drop(offset)
    }
}

