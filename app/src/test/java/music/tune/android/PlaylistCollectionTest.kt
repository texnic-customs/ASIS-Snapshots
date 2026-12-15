package music.tune.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaylistCollectionTest {
    private fun list(owner: String, kind: String = "12", title: String = "Мой плейлист") =
        Card(Kind.PLAYLIST, kind, title, owner = owner)

    @Test fun ownAndLikedUseOwnerAndKindNotTitleOrNumber() {
        val mine = list("17")
        val foreign = list("42", title = "SQ сложные треки")
        val sameTitle = list("55", title = foreign.title)
        val split = PlaylistCollection.split(
            "17", listOf(mine, foreign, mine), listOf(mine, foreign, sameTitle, foreign, list("17", "44"))
        )
        assertEquals(listOf(mine), split.mine)
        assertEquals(listOf(foreign, sameTitle), split.liked)
    }

    @Test fun mixedOfflineCachePreservesForeignCardsAndHidesInternalOnes() {
        val liked = list("55", "3")
        val old = listOf(liked, list("17"), list("55", "22", "Tune Sync 2"),
            list(AlternateVersions.CATALOG_OWNER), liked.copy(owner = null))
        val split = PlaylistCollection.split("17", old.mapNotNull { Card.fromCache(it.cached()) }, emptyList())
        assertEquals(listOf("17"), split.mine.map { it.owner })
        assertEquals(listOf(liked.key), split.liked.map { it.key })
        assertTrue(PlaylistCollection.split("55", emptyList(), listOf(liked)).liked.isEmpty())
    }

    @Test fun nestedOwnerWinsOverReactionUidWithoutExtraFetch() {
        val items = JSONObject("""{"playlists":[
            {"uid":17,"playlist":{"uid":17,"owner":{"uid":42,"name":"SQ"},"kind":"12","title":"SQ сложные треки"}},
            {"ownerUid":"25","playlist":{"kind":12,"title":"А"}},
            {"uid":17,"playlist":{"kind":12,"title":"Без владельца"}},
            {"uid":"17","kind":7,"title":"Свой"},
            {"uid":42,"kind":9,"title":"Tune Sync"}
        ]}""").playlistItems()
        val cards = likedPlaylistCards("17", items) { error("Full cards do not require a second request") }
        assertEquals(listOf("42", "25"), cards.map { it.owner })
        assertEquals("SQ", cards.first().subtitle)
    }

    @Test fun compactCardsResolveInLikeOrderWithoutAcceptingUnrequestedLists() {
        val items = JSONArray("""[{"id":"42:12"},{"uid":25,"kind":"5"},{"id":"42:12"},
            {"uid":77,"kind":11,"title":"Последний"},{"uid":17,"kind":6}]""").playlistItems()
        val cards = likedPlaylistCards("17", items) { keys ->
            assertEquals(listOf("42:12", "25:5"), keys)
            JSONArray("""[{"uid":25,"kind":5,"title":"Второй"},{"uid":91,"kind":6,"title":"Чужой ответ"},
                {"uid":"42","kind":12,"title":"Первый"}]""").playlistItems()
        }
        assertEquals(listOf("Первый", "Второй", "Последний"), cards.map { it.title })
    }
}
