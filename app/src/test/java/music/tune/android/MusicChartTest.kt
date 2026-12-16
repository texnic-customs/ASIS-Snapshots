package music.tune.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MusicChartTest {
    @Test fun chartKeepsServerPositionsAcrossMissingTracksAndOfflineCache() {
        val source = JSONObject("""{"result":{"chart":{"tracks":[
          {"chartPosition":{"position":8},"track":{"id":"88","title":"Eight"}},
          {"chart":{"position":1},"track":{"id":11,"title":"One"}},
          {"chartPosition":4,"track":{"id":44,"title":"Four","available":false}},
          {"chart":{"position":2},"id":22},
          {"chart":{"position":3},"id":33}
        ]}}}""")
        val entries = chartEntries(source, hydrate = { ids ->
            assertEquals(listOf("22","33"), ids)
            listOf(Track("33", "Three"))
        })
        assertEquals(listOf(1,3,4,8), entries.map { it.position })
        assertEquals(listOf("11","33","44","88"), entries.map { it.track.id })
        assertTrue(entries[2].track.unavailable)
        assertEquals(entries, cachedChart(JSONArray(entries.map(ChartEntry::stored))))
        assertTrue(HomePage(chart = entries).hasTrends)
        assertTrue(HomePage(chart = entries).hasContent)
    }

    @Test fun unrankedPlaylistIsNeverAChartAndGapsStayInTheRealFeed() {
        val data = JSONObject("""{"tracks":[null,{"track":{"id":2,"title":"Second"}}]}""")
        assertTrue(chartEntries(data).isEmpty())
        assertEquals(2, chartEntries(JSONObject().put("chart", data)).single().position)
        assertTrue(cachedChart(JSONArray()).isEmpty())
    }

    @Test fun previewPlaysFullRankingWithShuffleOff() {
        val entries = (1..100).map { ChartEntry(it, Track("$it", "Track $it")) }
        val queue = ChartQueue(entries.reversed())
        var played = false
        queue.play(4) { tracks, start, shuffle ->
            played = true
            assertFalse(shuffle)
            assertEquals(4, start)
            assertEquals("5", tracks[start].id)
            assertEquals(entries.map { it.track }, tracks)
        }
        assertTrue(played)
        queue.play(-1) { _, _, _ -> fail() }
    }

    @Test fun recentActiveIdOpensPlayerWithoutChangingPlayback() {
        val clicked = Track("42","Song")
        var opens = 0
        var starts = 0
        fun tap(active: Track?) = openRecentTrack(clicked, active, { opens++ }) { starts++ }
        tap(clicked.copy(title="Alternate title", historyDate="Yesterday"))
        assertEquals(1, opens)
        assertEquals(0, starts)
        tap(clicked.copy(id="43"))
        tap(null)
        assertEquals(1, opens)
        assertEquals(2, starts)
    }
}
