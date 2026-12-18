package music.tune.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Base64
import kotlin.random.Random

/** Local, account-specific reservations survive queue replacement and process death.
 * Store only the time and a fingerprint, never a file path or a full Track. */
internal class PersonalRotation(raw: String = "{}", private val now: Long = System.currentTimeMillis() / 1000L) {
    val window = (now - 7 * 86_400L + 1)..now
    private val seen = (optional { JSONObject(raw) } ?: JSONObject()).apply {
        val entries = keys()
        while (entries.hasNext()) {
            if (optLong(entries.next(), -1) !in window) entries.remove()
        }
    }
    private fun identity(track: Track): String {
        val (artist, title) = track.personalKey()
        return if (artist.isBlank() || title.isBlank()) "id:${track.id}" else "$artist\n$title"
    }

    // Reuse a digest for the batch. Format only the keys that need persistence.
    private val sha by lazy(LazyThreadSafetyMode.NONE) { MessageDigest.getInstance("SHA-256") }
    private fun fingerprint(name: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(sha.digest(name.toByteArray()))

    fun eligible(tracks: List<Track>, blocked: Set<String>, queue: List<Track> = emptyList()): List<Track> {
        val excluded = queue.mapTo(hashSetOf()) { it.id }
        val names = queue.mapTo(hashSetOf(), ::identity)
        tracks.filter { it.id in blocked }.mapTo(names, ::identity)
        return tracks.filter { track ->
            if (track.id in blocked || !excluded.add(track.id)) return@filter false
            val name = identity(track)
            names.add(name) && (seen.length() == 0 || !seen.has(fingerprint(name)))
        }
    }

    // A shuffled offline library is not a reservation for every song on the device.
    // Exclude recent personal starts, unless that would leave no playable music.
    fun offline(ranked: List<Track>, enabled: Boolean, started: Set<String>): List<Track> {
        val (local, other) = ranked.partition { PersonalSongs.personalId(it.id) }
        if (!enabled || local.isEmpty()) return other
        val allowed = eligible(local, started, other).mapTo(hashSetOf()) { it.id }
        if (allowed.isEmpty() && other.isEmpty()) return listOf(local.first())
        return ranked.filter { !PersonalSongs.personalId(it.id) || it.id in allowed }
    }

    fun reserve(track: Track) { seen.put(fingerprint(identity(track)), now) }
    fun encode(): String = seen.toString()
}

private fun rotationKey(uid: String) = "personal-wave-week:" + digest(uid)

internal fun MusicStore.personalRotation(uid: String) =
    PersonalRotation(preferences.getString(rotationKey(uid), null) ?: "{}")

internal fun MusicStore.limitOfflinePersonal(uid: String, ranked: List<Track>): List<Track> {
    if (ranked.none { PersonalSongs.personalId(it.id) }) return ranked
    val rotation = personalRotation(uid)
    return rotation.offline(ranked, preferences.getBoolean("personalWave", true),
        listening.startedBetween(uid, rotation.window))
}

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
        rotation: PersonalRotation = PersonalRotation(),
    ): List<Track> {
        if (!accepts(source) || incoming.isEmpty() || tracks.isEmpty()) return incoming
        val ids = tracks.mapTo(mutableSetOf()) { it.id }
        if (incoming.any { it.id in ids }) return incoming
        // Wait for the full initial interval even if the server sends tiny batches.
        // The player retains at least 30 entries when trimming its history.
        val random = Random(source.wave.hashCode())
        val first = random.nextInt(20, 31)
        val gap = random.nextInt(30, 45)
        val last = recent.indexOfLast { it.id in ids }
        var offset = (if (last < 0) first - recent.size else gap - (recent.lastIndex - last)).coerceAtLeast(0)
        if (offset > incoming.size) return incoming

        val candidates = tracks.filter { AlternateVersions.isSyntheticTrackId(it.id) && !it.unavailable }
        val pool = rotation.eligible(candidates, dislikes, recent + incoming)
        if (pool.isEmpty()) return incoming
        val selection = Random(source.wave.hashCode() xor incoming.first().id.hashCode())
        val result = ArrayList<Track>(incoming.size + 1)
        var start = 0
        for (chosen in pool.shuffled(selection)) {
            if (offset > incoming.size) break
            result.addAll(incoming.subList(start, offset))
            result.add(chosen)
            rotation.reserve(chosen)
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
    val ranked = tuneWave(incoming, recent, learning, source.wave.orEmpty())
    if (!preferences.getBoolean("personalWave", true)) return ranked
    return withContext(Dispatchers.IO) {
        val tracks = optional { personal.waveTracks() }.orEmpty()
        if (tracks.isEmpty()) return@withContext ranked
        // UI and service can start two waves concurrently. Reserve before handing off the queue.
        synchronized(PersonalWave) {
            if (uid != profile.value?.uid) throw MusicError("Аккаунт сменился")
            if (!preferences.getBoolean("personalWave", true)) return@synchronized ranked
            val rotation = personalRotation(uid)
            val excluded = dislikes.value + learning.skipped + listening.startedBetween(uid, rotation.window)
            val result = PersonalWave.mix(source, ranked, recent, tracks, excluded, rotation)
            if (result !== ranked) preferences.edit().putString(rotationKey(uid), rotation.encode()).apply()
            result
        }
    }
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

