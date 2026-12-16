package music.tune.android

import org.json.JSONArray
import org.json.JSONObject

internal data class ChartEntry(val position: Int, val track: Track) {
    fun stored() = JSONObject().put("position", position).put("track", track.stored())
}

internal fun cachedChart(entries: JSONArray) = entries.objects().mapNotNull { item ->
    val position = item.optInt("position").takeIf { it > 0 } ?: return@mapNotNull null
    Track.parse(item.obj("track"))?.let { ChartEntry(position, it) }
}.sortedBy { it.position }

/** Read the chart feed itself. Never use a playlist's kind or the order after filtering as rank. */
internal fun chartEntries(
    payload: JSONObject,
    parse: (JSONObject) -> Track? = { Track.parse(it) },
    hydrate: (List<String>) -> List<Track> = { emptyList() },
): List<ChartEntry> {
    val root = payload.optJSONObject("result") ?: payload
    val chart = root.optJSONObject("chart")
    val entries = (chart?.optJSONArray("tracks") ?: root.optJSONArray("tracks")) ?: return emptyList()
    val ranked = entries.items().mapIndexedNotNull { index, value ->
        val item = value as? JSONObject ?: return@mapIndexedNotNull null
        val data = item.optJSONObject("track") ?: item
        val id = data.text("id") ?: item.text("id") ?: return@mapIndexedNotNull null
        val rank = sequenceOf(item, data).mapNotNull { row ->
            row.optJSONObject("chart")?.optInt("position")?.takeIf { it > 0 }
                ?: row.optJSONObject("chartPosition")?.optInt("position")?.takeIf { it > 0 }
                ?: row.optInt("chartPosition").takeIf { it > 0 }
        }.firstOrNull() ?: (index + 1).takeIf { chart != null || root.text("type").equals("chart", true) }
            ?: return@mapIndexedNotNull null
        Triple(rank, id, parse(data))
    }
    val missing = ranked.mapNotNull { (_, id, track) -> id.takeIf { track == null && id.all(Char::isDigit) } }.distinct()
    val fetched = if (missing.isEmpty()) emptyMap() else hydrate(missing).associateBy { it.id }
    return ranked.mapNotNull { (rank, id, parsed) ->
        (parsed ?: fetched[id])?.let { ChartEntry(rank, it) }
    }.sortedBy { it.position }.distinctBy { it.track.id }
}

/** The same queue backs the short preview and the complete chart. */
internal class ChartQueue(entries: List<ChartEntry>) {
    val ranked = entries.sortedBy { it.position }
    val tracks = ranked.map { it.track }
    fun play(index: Int, start: (List<Track>, Int, Boolean) -> Unit) {
        if (index in tracks.indices) start(tracks, index, false)
    }
}

internal fun openRecentTrack(track: Track, active: Track?, openPlayer: () -> Unit, start: () -> Unit) {
    if (active != null && active.id == track.id) openPlayer() else start()
}
