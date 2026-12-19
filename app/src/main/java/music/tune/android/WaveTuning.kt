package music.tune.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

internal const val WAVE_HINTS = 10

/** This profile never leaves the device and never changes remote likes. */
internal data class WavePreferences(
    val examples: List<Track> = emptyList(),
    val spacing: Boolean = true,
    val skipAi: Boolean = true,
    val enabled: Boolean = true,
    val learn: Boolean = true,
    val freshReleases: Boolean = false,
    val smart: Boolean = false,
) {
    fun withExamples(tracks: Collection<Track>) =
        copy(examples = tracks.distinctBy { it.id }.take(WAVE_HINTS))

    fun withSmart(on: Boolean) = copy(enabled = enabled || on, smart = on)

    fun encode(): String = JSONObject().put("spacing",spacing).put("skipAi",skipAi).put("enabled",enabled)
        .put("learn",learn).put("freshReleases",freshReleases).put("smart",smart)
        .put("songs",JSONArray(examples.take(WAVE_HINTS).map(Track::stored))).toString()
    companion object {
        fun read(json: String): WavePreferences {
            val data = JSONObject(json)
            return WavePreferences(data.arr("songs").objects().mapNotNull { Track.parse(it) }
                .distinctBy { it.id }.take(WAVE_HINTS),data.optBoolean("spacing",true),data.optBoolean("skipAi",true),
                data.optBoolean("enabled",true),data.optBoolean("learn",true), data.optBoolean("freshReleases",false),
                data.optBoolean("smart",false))
        }
    }
}

internal fun MusicStore.wavePrefs(): WavePreferences {
    val uid = profile.value?.uid ?: return WavePreferences()
    return optional { WavePreferences.read(preferences.getString("tuning:${digest(uid)}", "{}") ?: "{}") } ?: WavePreferences()
}

internal fun MusicStore.saveWavePrefs(settings: WavePreferences) {
    val uid = profile.value?.uid ?: return
    preferences.edit().putString("tuning:${digest(uid)}",settings.encode()).apply()
}

internal suspend fun MusicStore.tuneWave(batch: List<Track>, recent: List<Track>, learning: WaveLearning, session: String): List<Track> {
    val uid = profile.value?.uid ?: return batch
    val settings = wavePrefs()
    val diversity = preferences.getStringSet("waveSettings",emptySet()).orEmpty()
    val filters=WaveFilterBias(diversity)
    val tuned = withContext(Dispatchers.IO) {
        val mood = wavePageMood.forSession(session, WaveMoodPrefs.get(preferences),audioProfiles::get)
        if (!settings.enabled) return@withContext WaveTuning.rank(batch,recent,settings,likes.value,dislikes.value,
            discover=filters.discover, familiar=filters.favorite, mood=mood, filters=filters)
        val played = if (settings.spacing) {
            val twoDays = System.currentTimeMillis()/1000L - 48*3600
            optional { listening.recentTrackTimestamps(uid,120).filterValues { it >= twoDays }.keys }.orEmpty()
        } else emptySet()
        val (avoid,avoidGenres) = waveTaste.sessionRepelled()
        val favorites = (waveTaste.likedArtists().take(32) + savedCards.value.filter { it.startsWith("ARTIST::") }
            .map { it.removePrefix("ARTIST::") }).toSet()
        val adaptive = if (settings.smart) SmartWave(
            settings.examples, recent.takeLast(8), likes.value, dislikes.value,
            if (settings.learn) learning.acousticHistory() else emptyList(), audioProfiles::get
        ) else null
        val deviceScore = routeScore(settings,uid)
        val dj = djEnabled(preferences) && !preferences.getBoolean("pureAudio", false)
        val mix: ((Track, Track) -> Double?)? = if (!dj) null else { a,b ->
            if (a.isPodcastEpisode || b.isPodcastEpisode) null
            else djCompatibility(a,b)
        }
        WaveTuning.rank(batch,recent,settings,likes.value,dislikes.value,played,favorites,avoid,avoidGenres,
            diversity.contains("settingDiversity:discover"),diversity.contains("settingDiversity:favorite"),learning.skipped,learning::score,
            acoustic = { (adaptive?.score(it) ?: 0.0) + deviceScore(it) }, transition = mix, mood = mood,filters=filters)
    }
    if (uid != profile.value?.uid) throw MusicError("Аккаунт сменился")
    return tuned
}

internal object WaveTuning {
    // Only explicit positive metadata counts. Never classify by name, lyrics or audio style.
    fun isMarked(item: JSONObject): Boolean {
        if (listOf("markedAi","isAiGenerated","isAIGenerated","aiGenerated","generatedByAi","isGeneratedByAi")
                .any { item.optBoolean(it,false) }) return true
        val types = listOf("aiContentType","aiContent","aiGenerationType").mapNotNull { item.text(it) } +
            listOfNotNull(item.optJSONObject("aiContent")?.text("type"))
        return types.any { it.uppercase(Locale.ROOT) in setOf("AI_GENERATED","GENERATED","PARTIALLY_GENERATED",
            "POSSIBLY_GENERATED","AI_ASSISTED","FULLY_GENERATED","PARTIAL_AI","FULL_AI") }
    }

    private fun artistKeys(track: Track) = buildSet {
        for (artist in track.artists) {
            if (artist.id.isNotBlank()) add(artist.id)
            val name = artist.title.trim().lowercase(Locale.ROOT)
            if (name.isNotBlank()) add("name:$name")
        }
    }

    fun rank(
        batch: List<Track>, recent: List<Track>, prefs: WavePreferences,
        likes: Set<String> = emptySet(), dislikes: Set<String> = emptySet(), played: Set<String> = emptySet(),
        favorites: Set<String> = emptySet(), avoid: Set<String> = emptySet(), avoidGenres: Set<String> = emptySet(),
        discover: Boolean = false, familiar: Boolean = false,
        skipped: Set<String> = emptySet(), affinity: (Track) -> Double = { 0.0 },
        transition: ((Track, Track) -> Double?)? = null,
        year: Int = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR),
        mood: WaveMoodRank? = null,
        filters: WaveFilterBias? = null,
        acoustic: (Track) -> Double = { 0.0 },
    ): List<Track> {
        val eligible = batch.filterNot {
            it.unavailable || it.id in dislikes || (it.markedAi && prefs.skipAi) ||
                (prefs.enabled && prefs.learn && it.id in skipped)
        }
        if (eligible.size <= 1) {
            if (eligible.size == 1 && mood != null && mood.bias(eligible.first()) != null) mood.next()
            return eligible
        }
        if (!prefs.enabled) {
            if (mood == null && filters?.active!=true) return eligible
            // The explicit mood control also works when personalization is turned off.
            return rank(eligible,recent,WavePreferences(spacing=false,learn=false,skipAi=prefs.skipAi),
                likes=likes,discover=discover,familiar=familiar,mood=mood,filters=filters)
        }
        val choices = eligible.distinctBy { it.id }
        val focus = prefs.examples.flatMap(::artistKeys).toSet()
        val related = prefs.examples.flatMap { it.similarArtists }.toSet()
        val genres = prefs.examples.flatMap { it.genres }.toSet()
        val seen = if (prefs.spacing) recent.takeLast(32).mapTo(hashSetOf()) { it.id } else emptySet()
        val fresh = if (seen.isEmpty()) choices else choices.filterNot { it.id in seen }
        // Keep the station alive if all candidates are repeats. Limit greedy passes to the first 48.
        val pool = if (fresh.size >= 2) fresh else choices
        val headSize = minOf(48, pool.size)
        class Pick(val track: Track, val artists: Set<String>, var base: Double, var lastMatch: Int = -4) {
            val moodBias = mood?.bias(track)
        }
        val remaining = pool.subList(0, headSize).mapIndexedTo(ArrayList(headSize)) { index,t ->
            val artists = artistKeys(t)
            var score = -index * .42
            if(filters?.active==true)score+=filters.score(t)
            if (prefs.learn) score += affinity(t).coerceIn(-6.0, 6.0)
            if (prefs.smart) score += acoustic(t).takeIf(Double::isFinite)?.coerceIn(-3.5, 3.5) ?: 0.0
            if (prefs.freshReleases && t.year != null && t.year in 1900..year) {
                score += when (year - t.year) {
                    0, 1 -> 3.0
                    2, 3 -> 1.5
                    in 4..6 -> 0.0
                    else -> -1.5
                }
            }
            if (artists.any { it in focus }) score += 5.5
            else if (artists.any { it in related } || t.similarArtists.any { it in focus }) score += 2.7
            if (t.genres.any { it in genres }) score += 1.8
            if (artists.any { it in favorites }) score += if (discover) .25 else 1.25
            if (t.id in likes) score += when { discover -> -2.0; familiar -> 3.0; else -> 1.0 }
            if (prefs.spacing && (t.id in played || t.id in seen)) score -= if (familiar) 3.0 else 8.0
            if (artists.any { it in avoid }) score -= 7.0
            if (t.genres.any { it in avoidGenres }) score -= 2.5
            Pick(t, artists, score)
        }
        val cadence = mood?.takeIf { remaining.any { it.moodBias != null } }
        // With explicit moods, the original rank breaks ties but must not
        // overwhelm moderate tempo/energy evidence. Same spacing as desktop.
        if (cadence != null) remaining.forEachIndexed { i, candidate ->
            candidate.base += i * (.42 - .15)
        }
        // Mood alone should never outweigh the existing like bonus.
        val moodLimit = if (cadence != null && remaining.any { it.track.id in likes }) .49 else 1.5
        return buildList(pool.size) {
            if (!prefs.spacing && transition == null && cadence == null) {
                remaining.sortByDescending { it.base }
                remaining.mapTo(this) { it.track }
            } else {
                // Update only candidates sharing a credit with the last pick. Keep the
                // exact age of each match, including collaborations and local aliases.
                val byArtist = hashMapOf<String, MutableList<Pick>>()
                if (prefs.spacing) for (pick in remaining) for (key in pick.artists)
                    byArtist.getOrPut(key) { mutableListOf() }.add(pick)
                fun mark(keys: Set<String>, position: Int) {
                    for (key in keys) byArtist[key]?.forEach { it.lastMatch = position }
                }
                val history = recent.takeLast(3)
                history.forEachIndexed { index, track -> mark(artistKeys(track), index - history.size) }
                // Only compare transitions for close contenders. Profiles are local,
                // and a match must never undo a block or override a strong preference.
                val top = IntArray(3)
                val values = DoubleArray(3)
                while (remaining.isNotEmpty()) {
                    values.fill(Double.NEGATIVE_INFINITY)
                    val target = cadence?.peek() ?: 0
                    val previous = lastOrNull() ?: recent.lastOrNull()
                    val limit = if (transition != null && previous != null) minOf(3, remaining.size) else 1
                    for (i in remaining.indices) {
                        val pick = remaining[i]
                        val bonus = pick.moodBias?.get(target)?.coerceIn(-moodLimit,moodLimit) ?: 0.0
                        val value = pick.base + bonus - when (size - pick.lastMatch) {
                            1 -> 12.0; 2 -> 6.0; 3 -> 3.0; else -> 0.0
                        }
                        var j = limit - 1
                        if (value <= values[j]) continue
                        while (j > 0 && value > values[j - 1]) {
                            top[j] = top[j - 1]
                            values[j] = values[j - 1]
                            j--
                        }
                        top[j] = i
                        values[j] = value
                    }
                    var best = top[0]
                    if (limit > 1 && transition != null && previous != null) {
                        var winner = Double.NEGATIVE_INFINITY
                        for (i in 0 until limit) {
                            if (values[0] - values[i] > 1.2) break
                            val match = transition(previous,remaining[top[i]].track)
                                ?.takeIf(Double::isFinite)?.coerceIn(0.0,1.0) ?: .5
                            val score = values[i] + 1.2 * (match - .5)
                            if (score > winner) { best = top[i]; winner = score }
                        }
                    }
                    val chosen = remaining.removeAt(best)
                    if (chosen.moodBias != null) cadence?.next()
                    mark(chosen.artists, size)
                    add(chosen.track)
                }
            }
            if (pool.size > headSize) addAll(pool.subList(headSize, pool.size))
        }
    }
}

internal fun albumShelves(personal: List<Shelf>, trends: List<Shelf>, releases: List<Card>): List<Shelf> {
    fun group(title: String): Int = when {
        title.contains("альбом",true) && title.contains("месяц",true) -> 1
        title.contains("новые альбом",true) -> 2
        else -> 0
    }
    val all = personal + trends
    val month = all.firstOrNull { group(it.title) == 1 && it.cards.isNotEmpty() }
    val fresh = (all.filter { group(it.title) == 2 }.flatMap { it.cards } + releases)
        .filter { it.kind == Kind.ALBUM && !it.isPodcast && it.releaseType != "single" }.distinctBy { it.key }
    return buildList {
        if (fresh.isNotEmpty()) add(Shelf("Новые альбомы",fresh))
        if (month != null) add(month)
        addAll(personal.filterNot { (group(it.title)==1 && month!=null) || (group(it.title)==2 && fresh.isNotEmpty()) })
    }
}
