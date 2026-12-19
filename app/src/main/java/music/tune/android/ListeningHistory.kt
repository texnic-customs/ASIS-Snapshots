package music.tune.android

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZonedDateTime

internal data class ListeningSummary(
    val duration: Long,
    val count: Int,
    val songs: List<Pair<Track, Int>>,
    val artists: List<Pair<Card, Int>>,
    val uniqueTracks: Int = songs.size,
    val uniqueArtists: Int = artists.size,
    val waveCount: Int = 0,
    val likedTracks: Int = 0,
    val activeDays: Int = 0,
    val peakHour: Int? = null,
    val bars: List<Long> = List(24) { 0L },
    val hasHistory: Boolean = count > 0,
)

private data class SongBucket(var track: Track? = null, var plays: Int = 0)

private data class ArtistBucket(
    var card: Card,
    var plays: Int = 0,
    var soloCover: String? = null,
    var anyCover: String? = null,
)

internal fun summarizeListening(records: Sequence<Pair<Track?, Long>>): ListeningSummary {
    val stats = ListeningStats(null)
    for ((track, played) in records) {
        stats.add(track?.id, played, timestamp = null, wave = false) { track }
    }
    return stats.summary()
}

/** Snapshot the local zone and date once, including when a query straddles midnight. */
internal class ListeningStats(
    private val days: Int?,
    private val liked: Set<String> = emptySet(),
    now: ZonedDateTime = ZonedDateTime.now(),
) {
    private val zone = now.zone
    private val today = now.toLocalDate()
    private val first = when (days) {
        1 -> today
        7 -> today.minusDays(today.dayOfWeek.value - 1L)
        30 -> today.withDayOfMonth(1)
        365 -> today.withDayOfYear(1)
        null -> null
        else -> throw IllegalArgumentException("Unknown listening period: $days")
    }
    private val next = first?.let {
        when (days) {
            1 -> it.plusDays(1)
            7 -> it.plusWeeks(1)
            30 -> it.plusMonths(1)
            else -> it.plusYears(1)
        }
    }
    val since = first?.atStartOfDay(zone)?.toInstant()?.toEpochMilli() ?: Long.MIN_VALUE
    val until = next?.atStartOfDay(zone)?.toInstant()?.toEpochMilli() ?: Long.MAX_VALUE
    private val hours = LongArray(24)
    private val bars = when (days) {
        7 -> LongArray(7)
        30 -> LongArray(today.lengthOfMonth())
        365 -> LongArray(12)
        else -> hours
    }
    private val dates = mutableSetOf<LocalDate>()
    private val songs = linkedMapOf<String, SongBucket>()
    private var duration = 0L
    private var count = 0
    private var waveCount = 0
    private var hasHistory = false

    fun add(id: String?, played: Long, timestamp: Long?, wave: Boolean, readTrack: () -> Track?) {
        hasHistory = true
        if (timestamp != null) {
            if (timestamp < since || timestamp >= until) return
            // A listen is assigned to its saved timestamp. Both occurrences of
            // a repeated hour on a daylight-saving transition share one bar.
            val local = Instant.ofEpochMilli(timestamp).atZone(zone)
            dates.add(local.toLocalDate())
            hours[local.hour] += played
            when (days) {
                7 -> bars[local.dayOfWeek.value - 1] += played
                30 -> bars[local.dayOfMonth - 1] += played
                365 -> bars[local.monthValue - 1] += played
            }
        }
        duration += played
        count++
        if (wave) waveCount++
        if (id.isNullOrBlank()) return
        val song = songs.getOrPut(id) { SongBucket() }
        song.plays++
        // Rows arrive newest first. Only decode one usable JSON snapshot per ID.
        if (song.track == null) song.track = readTrack()
    }

    fun summary(anyOtherListens: () -> Boolean = { false }): ListeningSummary {
        val ordered = songs.values.mapNotNull { song -> song.track?.let { it to song.plays } }
            .sortedByDescending { it.second }
        val artists = artistTotals(ordered)
        val topArtists = artists.values.sortedByDescending { it.plays }.take(12).map { bucket ->
            bucket.card.copy(cover = bucket.card.cover ?: bucket.soloCover ?: bucket.anyCover) to bucket.plays
        }
        return ListeningSummary(
            duration, count, ordered.take(20), topArtists,
            uniqueTracks = songs.size,
            uniqueArtists = artists.size,
            waveCount = waveCount,
            likedTracks = songs.keys.count { it in liked },
            activeDays = dates.size,
            peakHour = hours.indices.maxByOrNull { hours[it] }?.takeIf { hours[it] > 0L },
            bars = bars.toList(),
            hasHistory = hasHistory || days != null && anyOtherListens(),
        )
    }
}

private fun artistTotals(ordered: List<Pair<Track, Int>>): Map<String, ArtistBucket> {
    val artists = linkedMapOf<String, ArtistBucket>()
    for ((track, plays) in ordered) {
        val unique = track.artists.distinctBy { it.id.ifBlank { it.title } }
        val solo = unique.size == 1
        for (artist in unique) {
            val key = artist.id.ifBlank { artist.title }
            val bucket = artists.getOrPut(key) { ArtistBucket(artist) }
            bucket.plays += plays
            if (bucket.card.cover == null && artist.cover != null) bucket.card = bucket.card.copy(cover = artist.cover)
            if (solo && bucket.soloCover == null && track.cover != null) bucket.soloCover = track.cover
            if (bucket.anyCover == null && track.cover != null) bucket.anyCover = track.cover
        }
    }
    return artists
}

internal class ListeningHistory(context: Context) : SQLiteOpenHelper(context, "listening.db", null, 1) {
    private val playFile = File(context.filesDir, "play-times.json")
    private val playLock = Any()
    private var playLoaded = false
    private val playTimes = mutableMapOf<String, MutableMap<String, Long>>()

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE listens (id INTEGER PRIMARY KEY, account TEXT NOT NULL, track_id TEXT NOT NULL, track TEXT NOT NULL, played INTEGER NOT NULL, timestamp INTEGER NOT NULL, wave INTEGER NOT NULL)")
        db.execSQL("CREATE INDEX listens_by_account ON listens (account, timestamp)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    suspend fun add(uid: String, track: Track, duration: Long, wave: Boolean) = withContext(Dispatchers.IO) {
        if (duration < 20_000) return@withContext
        val db = writableDatabase
        db.beginTransaction()
        try {
            val account = digest(uid)
            db.insertOrThrow("listens", null, ContentValues().apply {
                put("account", account)
                put("track_id", track.id)
                put("track", track.stored().toString())
                put("played", duration)
                put("timestamp", System.currentTimeMillis())
                put("wave", if (wave) 1 else 0)
            })
            db.execSQL("DELETE FROM listens WHERE account = ? AND id < (SELECT id FROM listens WHERE account = ? ORDER BY id DESC LIMIT 1 OFFSET 19999)",
                arrayOf(account, account))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    suspend fun clear(uid: String) = withContext(Dispatchers.IO) {
        writableDatabase.delete("listens", "account = ?", arrayOf(digest(uid)))
    }

    private fun ensurePlayTimesLoadedLocked() {
        if (playLoaded) return
        playLoaded = true
        if (!playFile.isFile) return
        optional {
            val root = JSONObject(playFile.readText(Charsets.UTF_8))
            root.keys().forEach { account ->
                val obj = root.optJSONObject(account) ?: return@forEach
                val map = mutableMapOf<String, Long>()
                obj.keys().forEach { id ->
                    val ts = obj.optLong(id, -1L)
                    if (ts > 0L) map[id] = ts
                }
                if (map.isNotEmpty()) playTimes[account] = map
            }
        }
    }

    fun recordStart(uid: String, trackId: String, nowSec: Long = System.currentTimeMillis() / 1000L): Boolean {
        if (trackId.isBlank()) return false
        val account = digest(uid)
        synchronized(playLock) {
            ensurePlayTimesLoadedLocked()
            val map = playTimes.getOrPut(account, ::mutableMapOf)
            val prev = map[trackId]
            if (prev != null && prev >= nowSec) return false
            map[trackId] = nowSec
            if (map.size > 500) {
                val trimmed = map.entries.sortedByDescending { it.value }.take(500)
                map.clear()
                trimmed.forEach { (k, v) -> map[k] = v }
            }
            return true
        }
    }

    // Include brief starts (even an immediate skip) recorded before this update.
    // The in-memory index avoids running another history query on each radio refill.
    fun startedBetween(uid: String, seconds: LongRange): Set<String> {
        val account = digest(uid)
        return synchronized(playLock) {
            ensurePlayTimesLoadedLocked()
            playTimes[account]?.filterValues { it in seconds }?.keys.orEmpty()
        }
    }

    fun flushPlayTimes() {
        val snapshot = synchronized(playLock) {
            ensurePlayTimesLoadedLocked()
            JSONObject().apply {
                playTimes.forEach { (account, map) ->
                    put(account, JSONObject().apply { map.forEach { (id, ts) -> put(id, ts) } })
                }
            }.toString()
        }
        optional { writeFileAtomically(playFile, snapshot) }
    }

    private fun latestListens(account: String, limit: Int): Map<String, Long> {
        val db = readableDatabase
        val latest = LinkedHashMap<String, Long>()
        // Android fills a CursorWindow on first access, so bound the SQL result too.
        // The account/time index yields each track's maximum timestamp first.
        if (limit in 1..500) {
            val depth = limit * 2
            db.rawQuery(
                "SELECT track_id, timestamp FROM listens WHERE account = ? ORDER BY timestamp DESC, track_id ASC LIMIT ?",
                arrayOf(account, depth.toString()),
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    latest.putIfAbsent(cursor.getString(0), cursor.getLong(1) / 1000L)
                    if (latest.size == limit) return latest
                }
                if (cursor.count < depth) return latest
            }
            // Heavy repeats can exhaust the sample. Retry the full query rather
            // than silently dropping older distinct IDs or using stale rows.
            latest.clear()
        }
        db.rawQuery(
            "SELECT track_id, MAX(timestamp) FROM listens WHERE account = ? GROUP BY track_id ORDER BY MAX(timestamp) DESC, track_id ASC LIMIT ?",
            arrayOf(account, limit.toString()),
        ).use { cursor ->
            while (cursor.moveToNext()) latest[cursor.getString(0)] = cursor.getLong(1) / 1000L
        }
        return latest
    }

    fun recentTrackTimestamps(uid: String, limit: Int = 500): Map<String, Long> {
        val account = digest(uid)
        val out = LinkedHashMap<String, Long>()
        synchronized(playLock) {
            ensurePlayTimesLoadedLocked()
            playTimes[account]?.forEach { (id, ts) -> out[id] = ts }
        }
        optional {
            latestListens(account, limit).forEach { (id, ts) ->
                if (ts > (out[id] ?: 0L)) out[id] = ts
            }
        }
        return out
    }

    suspend fun recentTrackIds(uid: String, limit: Int = 500): Set<String> = withContext(Dispatchers.IO) {
        val out = LinkedHashSet<String>()
        readableDatabase.rawQuery("SELECT track_id FROM listens WHERE account = ? ORDER BY timestamp DESC LIMIT ?",
            arrayOf(digest(uid), limit.toString())).use { cursor ->
            while (cursor.moveToNext()) out.add(cursor.getString(0))
        }
        out
    }

    suspend fun recentTracks(uid: String): List<Track> = withContext(Dispatchers.IO) {
        val out = linkedMapOf<String, Track>()
        readableDatabase.rawQuery("SELECT track FROM listens WHERE account = ? ORDER BY timestamp DESC, id DESC LIMIT 300",
            arrayOf(digest(uid))).use { cursor ->
            while (out.size < 60 && cursor.moveToNext()) {
                val track = optional { Track.parse(JSONObject(cursor.getString(0))) } ?: continue
                if (!OpenAudio.temporary(track.id)) out.putIfAbsent(track.id, track)
            }
        }
        out.values.toList()
    }

    suspend fun recentWave(uid: String, artist: Card, fromCatalog: Set<String>): List<Track> = withContext(Dispatchers.IO) {
        val out = linkedMapOf<String, Track>()
        readableDatabase.rawQuery("SELECT track FROM listens WHERE account = ? AND wave = 1 ORDER BY timestamp DESC",
            arrayOf(digest(uid))).use { cursor ->
            while (out.size < 100 && cursor.moveToNext()) {
                val track = optional { Track.parse(JSONObject(cursor.getString(0))) } ?: continue
                if (track.id in fromCatalog || track.artists.any { it.id == artist.id }) out.putIfAbsent(track.id, track)
            }
        }
        out.values.toList()
    }

    suspend fun summary(uid: String, days: Int?, liked: Set<String> = emptySet()): ListeningSummary = withContext(Dispatchers.IO) {
        val stats = ListeningStats(days, liked)
        val db = readableDatabase
        val account = digest(uid)
        db.rawQuery(
            "SELECT track_id, played, timestamp, wave, track FROM listens " +
                "WHERE account = ? AND timestamp >= ? AND timestamp < ? ORDER BY timestamp DESC, id DESC",
            arrayOf(account, stats.since.toString(), stats.until.toString()),
        ).use { cursor ->
            while (cursor.moveToNext()) {
                stats.add(cursor.getString(0), cursor.getLong(1), cursor.getLong(2), cursor.getInt(3) != 0) {
                    optional { Track.parse(JSONObject(cursor.getString(4))) }
                }
            }
        }
        stats.summary {
            // Only when a selected period is empty. The account index answers this
            // without loading any other track snapshots.
            db.rawQuery("SELECT 1 FROM listens WHERE account = ? LIMIT 1", arrayOf(account)).use { it.moveToFirst() }
        }
    }
}
