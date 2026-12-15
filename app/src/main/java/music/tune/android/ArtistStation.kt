package music.tune.android

import java.util.Locale
import org.json.JSONObject

/** A wheel item ID is for feedback only. The radio needs the artist's
 * catalogue ID, which can live in the agent, nested wave or seeds. */
internal object ArtistStation {
    private val artistNumber = Regex("[1-9][0-9]{0,17}")
    private val artistSeed = Regex("artist:([1-9][0-9]{0,17})", RegexOption.IGNORE_CASE)

    data class Selection(val seeds: List<String>, val lookup: Boolean = false)

    fun artistId(seeds: List<String>): String? = seeds.mapNotNull {
        artistSeed.matchEntire(it.trim())?.groupValues?.get(1)
    }.distinct().singleOrNull()

    private fun seedList(data: JSONObject): List<String> = data.arr("seeds").items().mapNotNull { raw ->
        if (raw is JSONObject) {
            val type = raw.text("type") ?: return@mapNotNull null
            val tag = raw.text("tag") ?: raw.text("id") ?: return@mapNotNull null
            type.lowercase(Locale.ROOT) + ":" + tag
        } else raw.asId()?.trim()?.takeIf(String::isNotEmpty)
    }

    private fun nameKey(title: String) = title.trim().removePrefix("Волна по исполнителю ")
        .removeSurrounding("«", "»").trim().lowercase(Locale.ROOT)

    private fun requestSeeds(artist: String, seeds: List<String>) = listOf("artist:" + artist) +
        seeds.filter { it.startsWith("setting") || it.startsWith("mood:") || it.startsWith("genre:") }.distinct()

    fun selection(data: JSONObject, title: String, artistCard: Boolean = false): Selection {
        val wave = data.obj("wave")
        val agent = data.optJSONObject("agent") ?: wave.obj("agent")
        val outer = seedList(data)
        val inner = seedList(wave)
        val original = outer.ifEmpty { inner }
        val artistType = artistCard || listOf(agent.text("type"), data.text("type"), wave.text("type"),
            agent.text("title"), data.text("subtitle")).any { it.equals("artist", true) || it.equals("Артист", true) }
        val artist = data.optJSONObject("artist") ?: agent.optJSONObject("artist")
            ?: agent.obj("data").optJSONObject("artist") ?: wave.optJSONObject("artist")
        val explicit = listOfNotNull(
            artist?.text("id"), data.text("artistId"), agent.text("artistId"), wave.text("artistId"),
            agent.obj("data").text("artistId"),
            agent.text("id")?.takeIf { artistType || artistSeed.matches(it) },
            agent.obj("data").text("id")?.takeIf { artistType },
            data.text("id")?.takeIf { artistCard },
        ).mapNotNull { it.removePrefix("artist:").takeIf(artistNumber::matches) }.distinct()
        val numericSeeds = (outer + inner).filter(artistSeed::matches).distinct()
        val id = explicit.singleOrNull() ?: artistId(numericSeeds)
        if (isHomeReturn(title)) return Selection(original.ifEmpty { listOf(HOME_SEED) })
        if (explicit.size > 1 || (explicit.size == 1 && numericSeeds.isNotEmpty() &&
                numericSeeds.none { it.equals("artist:" + explicit.first(), true) })) {
            return Selection(emptyList(), lookup = true)
        }
        if (id != null && explicit.size <= 1) {
            // A broad context such as user:onyourwave must not replace the artist seed.
            return Selection(requestSeeds(id, outer + inner))
        }
        val agentName = agent.text("name") ?: agent.obj("data").text("name")
        val nameOnly = original.firstOrNull() == HOME_SEED && agentName?.let(::nameKey) == nameKey(title) &&
            !title.equals(HOME_LABEL, true)
        val artistHint = artistType || artist != null || nameOnly ||
            original.any { it.startsWith("artist:", true) } && numericSeeds.isEmpty()
        // A missing numeric ID is resolved only on tap. Never send a name,
        // an analytical item ID or a guessed first search result to rotor.
        if (artistHint) return Selection(emptyList(), lookup = true)
        return Selection(original)
    }

    fun exactArtist(title: String, cards: List<Card>): String? {
        val key = nameKey(title)
        if (key.isBlank()) return null
        return cards.filter { it.kind == Kind.ARTIST && nameKey(it.title) == key && artistNumber.matches(it.id) }
            .map { it.id }.distinct().singleOrNull()
    }

    data class Ready(val item: String, val wave: Wave)

    /** No state is committed until the source, radio and first recording
     * agree. An older response cannot install a queue after a second tap. */
    suspend fun load(
        seeds: List<String>, title: String, current: () -> Boolean,
        search: suspend (String) -> List<Card>, start: suspend (List<String>) -> Wave,
        tracks: suspend (String) -> List<Track>, allowed: (Track) -> Boolean,
    ): Ready? {
        if (!current()) return null
        val artist = artistId(seeds) ?: exactArtist(title, search(nameKey(title)))
        if (!current()) return null
        if (artist == null) throw MusicError("Не удалось однозначно определить исполнителя")
        val request = requestSeeds(artist, seeds)
        val wave = start(request)
        if (!current()) return null
        val songs = queue(artist, wave.tracks, allowed) { tracks(artist) }
        if (!current()) return null
        return Ready(request.joinToString(","), wave.copy(tracks = songs))
    }

    /** Keep the order and batch IDs of the selected radio, except for moving
     * the first playable artist credit (including a feature) to the front. */
    suspend fun queue(
        artist: String, incoming: List<Track>, allowed: (Track) -> Boolean,
        catalogue: suspend () -> List<Track>,
    ): List<Track> {
        fun eligible(track: Track) = !track.isPodcastEpisode && allowed(track)
        fun credited(track: Track) = track.artists.any { it.id == artist }
        val radio = incoming.filter(::eligible)
        val first = radio.firstOrNull(::credited)
            ?: catalogue().firstOrNull { credited(it) && eligible(it) }
            ?: throw MusicError("В подборке нет доступной записи этого исполнителя")
        return (listOf(first) + radio).distinctBy { it.id }
    }
}

internal fun Card.matchesStation(context: PlayContext): Boolean {
    if (kind != Kind.WAVE || context.kind != "radio") return false
    if (isHomeReturn(title)) return false
    if (lookupArtist) return context.item?.startsWith("artist:") == true && context.name == title
    return context.item == stationSeeds().joinToString(",") &&
        (context.item != HOME_SEED || context.name == title)
}

internal fun PlayContext.isArtistStation() =
    kind == "radio" && item?.startsWith("artist:") == true
