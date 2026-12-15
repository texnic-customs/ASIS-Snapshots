package music.tune.android

import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ListeningStatsTest {
    private val moscow = ZoneId.of("Europe/Moscow")
    private val now = ZonedDateTime.of(2024, 2, 29, 20, 0, 0, 0, moscow)
    private val song = Track("one", "One", listOf(Card(Kind.ARTIST, "artist", "Artist")))

    private fun ListeningStats.listen(time: Long, ms: Long = 20_000L, wave: Boolean = false, track: Track = song) {
        add(track.id, ms, time, wave) { track }
    }

    @Test fun midnightIsLocalAndTheNextMidnightIsExcluded() {
        val stats = ListeningStats(1, setOf(song.id, "never-played"), now)
        val start = Instant.parse("2024-02-28T21:00:00Z").toEpochMilli()
        assertEquals(start, stats.since)
        assertEquals(start + 86_400_000L, stats.until)
        stats.listen(start - 1, wave = true)
        stats.listen(start)
        stats.listen(start + 120_000, wave = true)
        stats.listen(stats.until - 1, 51_000L, wave = true)
        stats.listen(stats.until, wave = true)
        val data = stats.summary { error("A non-empty result should not need an existence query") }
        assertEquals(91_000L, data.duration)
        assertEquals(3, data.count)
        assertEquals(2, data.waveCount)
        assertEquals(1, data.uniqueTracks)
        assertEquals(1, data.uniqueArtists)
        assertEquals(1, data.likedTracks)
        assertEquals(1, data.activeDays)
        assertEquals(23, data.peakHour)
        assertEquals(24, data.bars.size)
        assertEquals(40_000L, data.bars.first())
        assertEquals(51_000L, data.bars.last())
        assertEquals(data.duration, data.bars.sum())
        assertTrue(data.hasHistory)
    }

    @Test fun weeksRunFromMondayThroughSundayEvenAcrossYears() {
        val sunday = ZonedDateTime.of(2025, 1, 5, 23, 59, 0, 0, moscow)
        val stats = ListeningStats(7, now = sunday)
        assertEquals(Instant.parse("2024-12-29T21:00:00Z").toEpochMilli(), stats.since)
        assertEquals(Instant.parse("2025-01-05T21:00:00Z").toEpochMilli(), stats.until)
        stats.listen(stats.since - 1)
        stats.listen(stats.since)
        stats.listen(sunday.minusDays(4).toInstant().toEpochMilli(), 31_000L)
        stats.listen(stats.until - 1, 24_000L)
        stats.listen(stats.until)
        val data = stats.summary()
        assertEquals(listOf(20_000L, 0L, 31_000L, 0L, 0L, 0L, 24_000L), data.bars)
        assertEquals(3, data.activeDays)
        assertEquals(23, data.peakHour)
        assertEquals(data.duration, data.bars.sum())
        assertEquals(stats.until, ListeningStats(7, now = sunday.plusMinutes(1)).since)
    }

    @Test fun monthUsesItsActualLengthAndLocalDayOfMonth() {
        for ((date, length) in listOf(now to 29, now.minusYears(1) to 28, now.plusMonths(1) to 31, now.plusMonths(2) to 30)) {
            val stats = ListeningStats(30, now = date)
            stats.listen(stats.since - 1)
            stats.listen(stats.since, 44_000L)
            stats.listen(stats.until - 1)
            stats.listen(stats.until)
            val data = stats.summary()
            assertEquals(length, data.bars.size)
            assertEquals(44_000L, data.bars.first())
            assertEquals(20_000L, data.bars.last())
            assertEquals(64_000L, data.duration)
            assertEquals(data.duration, data.bars.sum())
        }
    }

    @Test fun calendarYearGroupsLeapDayAndDecemberAtTheirOwnIndices() {
        val stats = ListeningStats(365, now = now.withMonth(12))
        assertEquals(Instant.parse("2023-12-31T21:00:00Z").toEpochMilli(), stats.since)
        assertEquals(Instant.parse("2024-12-31T21:00:00Z").toEpochMilli(), stats.until)
        stats.listen(stats.since - 1)
        stats.listen(stats.since)
        stats.listen(now.toInstant().toEpochMilli(), 42_000L)
        stats.listen(stats.until - 1, 23_000L)
        stats.listen(stats.until)
        val data = stats.summary()
        assertEquals(12, data.bars.size)
        assertEquals(20_000L, data.bars[0])
        assertEquals(42_000L, data.bars[1])
        assertEquals(23_000L, data.bars[11])
        assertEquals(85_000L, data.bars.sum())
        assertEquals(20, data.peakHour)
    }

    @Test fun daylightSavingKeepsTwentyFourHourColumns() {
        val ny = ZoneId.of("America/New_York")
        val fall = ListeningStats(1, now = ZonedDateTime.of(2024, 11, 3, 18, 0, 0, 0, ny))
        assertEquals(25 * 3_600_000L, fall.until - fall.since)
        fall.listen(Instant.parse("2024-11-03T05:30:00Z").toEpochMilli())
        fall.listen(Instant.parse("2024-11-03T06:30:00Z").toEpochMilli())
        val result = fall.summary()
        assertEquals(24, result.bars.size)
        assertEquals(40_000L, result.bars[1])
        assertEquals(1, result.activeDays)
        val spring = ListeningStats(1, now = ZonedDateTime.of(2024, 3, 10, 18, 0, 0, 0, ny))
        assertEquals(23 * 3_600_000L, spring.until - spring.since)
        spring.listen(Instant.parse("2024-03-10T07:15:00Z").toEpochMilli())
        val bars = spring.summary().bars
        assertEquals(24, bars.size)
        assertEquals(0L, bars[2])
        assertEquals(20_000L, bars[3])
    }

    @Test fun allTimeCountsBeyondTheDisplayedRankingsAndCombinesHours() {
        val stats = ListeningStats(null, setOf("0", "23", "unused"), now)
        val time = now.toInstant().toEpochMilli()
        for (i in 0 until 24) {
            val artist = Card(Kind.ARTIST, "a$i", "Artist $i")
            stats.listen(time, track = Track(i.toString(), "Track $i", listOf(artist, artist)))
        }
        stats.add("0", 30_000L, now.minusYears(3).toInstant().toEpochMilli(), true) {
            error("Existing metadata should not be parsed twice")
        }
        val data = stats.summary()
        assertEquals(24, data.uniqueTracks)
        assertEquals(24, data.uniqueArtists)
        assertEquals(2, data.likedTracks)
        assertEquals(20, data.songs.size)
        assertEquals(12, data.artists.size)
        assertEquals(2, data.artists.first().second)
        assertEquals(2, data.activeDays)
        assertEquals(24, data.bars.size)
        assertEquals(510_000L, data.bars[20])
        assertEquals(data.duration, data.bars.sum())
        assertEquals(1, data.waveCount)
    }

    @Test fun missingMetadataStillCountsTimeAndTheTrackId() {
        val stats = ListeningStats(1, setOf(song.id), now)
        stats.add(song.id, 52_000L, stats.since + 60_000L, true) { null }
        stats.listen(stats.since)
        val data = stats.summary()
        assertEquals(72_000L, data.duration)
        assertEquals(1, data.uniqueTracks)
        assertEquals(1, data.likedTracks)
        assertEquals(song to 2, data.songs.single())
    }

    @Test fun emptyPeriodCanStillHaveClearableAccountHistory() {
        val empty = ListeningStats(null, now = now).summary { error("All rows were already considered") }
        assertFalse(empty.hasHistory)
        assertNull(empty.peakHour)
        assertEquals(0, empty.activeDays)
        assertEquals(List(24) { 0L }, empty.bars)
        val today = ListeningStats(1, now = now)
        assertFalse(today.summary { false }.hasHistory)
        val older = today.summary { true }
        assertTrue(older.hasHistory)
        assertEquals(0, older.count)
        assertEquals(0L, older.duration)
        assertNull(older.peakHour)
        today.add("old", 90_000L, today.since - 1, true) { error("Out-of-range metadata") }
        assertTrue(today.summary().hasHistory)
        assertEquals(0, today.summary().waveCount)
    }
}
