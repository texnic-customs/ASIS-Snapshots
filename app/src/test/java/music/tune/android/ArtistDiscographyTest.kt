package music.tune.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ArtistDiscographyTest {
    private val artist = Card(Kind.ARTIST,"3879764","kizaru")
    private fun album(id: Int, count: Int = 0, type: String? = null, title: String = "Record $id"): JSONObject =
        JSONObject().put("id",id).put("title",title).put("type",type).put("trackCount",count)
    private fun read(raw: JSONObject) = requireNotNull(Card.album(raw))
    private fun page(page: Int, total: Int, vararg items: JSONObject): DirectAlbumsPage =
        DirectAlbumsPage.parse(JSONObject().put("albums",JSONArray(items.toList()))
            .put("pager",JSONObject().put("page",page).put("total",total).put("perPage",2)),page) { Card.album(it) }

    @Test fun directPagesRestoreAlbumsMissingFromBriefAndKeepLocalAndCredits() {
        val disc = ArtistDiscography(artist.id,"listener")
        val own = Card(Kind.ALBUM,"8000000001","Личный альбом")
        val prior = read(album(4,1,"single"))
        val related = Shelf("Похожие исполнители",listOf(artist))
        val data = MusicPage(artist,emptyList(),listOf(
            Shelf("Альбомы",listOf(own)),
            Shelf("Синглы и EP",listOf(prior)),
            Shelf("Сборники и участие",listOf(read(album(8)),read(album(9)))),related))
        val fast = disc.seed(data)
        assertEquals(listOf(own),fast.shelves.first { it.title == "Альбомы" }.cards)
        assertEquals(0,disc.next)
        disc.accept(page(0,5,album(4,1,"single"),album(5,5)))
        assertEquals(1,disc.next)
        disc.accept(page(1,5,album(5,5),album(32271634,18,title="QUAZIMODO")))
        assertEquals(2,disc.next)
        disc.accept(page(2,5,album(8,12)))
        assertNull(disc.next)
        val rows = disc.shelves()
        fun ids(title: String) = rows.first { it.title == title }.cards.map { it.id }
        assertEquals(listOf("8000000001","32271634","8"),ids("Альбомы"))
        assertEquals(listOf("4"),ids("Синглы"))
        assertEquals(listOf("5"),ids("EP"))
        assertEquals(listOf("9"),ids("Сборники и участие"))
        assertEquals(related,rows.last())
        assertEquals(rows,disc.seed(data).shelves)
    }

    @Test fun typedAlbumsEpSinglesAndCompilationsRemainSeparateAcrossMetadataVariants() {
        fun group(raw: JSONObject) = ArtistDiscography.section(read(raw))
        assertEquals("Альбомы",group(album(1,4,"album")))
        assertEquals("Альбомы",group(album(2,1,"LP")))
        assertEquals("EP",group(album(3,8,"EP")))
        assertEquals("EP",group(album(4,1,"single","Проба (EP)")))
        assertEquals("EP",group(album(5,10).put("version","Extended Play")))
        assertEquals("EP",group(album(6).put("edition","мини-альбом")))
        assertEquals("EP",group(album(7).put("releaseType","mini_album")))
        assertEquals("EP",group(album(8).put("albumType","mini-album")))
        assertEquals("EP",group(album(9,4)))
        assertEquals("EP",group(album(901).apply { remove("trackCount");put("tracksCount","5") }))
        assertEquals("Сборники и участие",group(album(902,5).put("compilation",true)))
        assertEquals("EP",group(album(10,6,"single")))
        assertEquals("Синглы",group(album(11,3)))
        assertEquals("Синглы",group(album(12,0,"single")))
        assertEquals("Альбомы",group(album(13,7)))
        assertEquals("Альбомы",group(album(14,0,null,"DEEP")))
        assertEquals("Сборники и участие",group(album(15,4,"compilation")))
        val fromDisks = read(album(16).put("volumes",JSONArray("[[1,2],[3,4]]")))
        assertEquals(4,fromDisks.trackCount)
        assertEquals("EP",ArtistDiscography.section(fromDisks))
        assertEquals(fromDisks,Card.fromCache(fromDisks.cached()))
    }

    @Test fun repeatedPagesEmptyResultsAndLocalIdsStopFurtherRequests() {
        val disc = ArtistDiscography(artist.id,"listener")
        disc.accept(page(0,20,album(1),album(2)))
        disc.accept(page(1,20,album(1),album(2)))
        assertNull(disc.next)
        assertEquals(2,disc.shelves().sumOf { it.cards.size })
        val empty = ArtistDiscography("435","listener")
        empty.accept(page(0,3))
        assertNull(empty.next)
        for (id in listOf("","90000001","800000001","artist/1"))
            assertNull(ArtistDiscography(id,"listener").next)
    }

    @Test fun retryKeepsPreviouslyLoadedPagesAndRateLimitIsNotBypassed() {
        val disc = ArtistDiscography("98765","listener")
        disc.accept(page(0,3,album(1),album(2)))
        disc.failed(429,15)
        assertTrue(disc.incomplete)
        assertEquals(60_015L,disc.limitedUntil)
        assertEquals(1,disc.next)
        assertEquals(2,disc.shelves().sumOf { it.cards.size })
        disc.accept(page(1,3,album(3)))
        assertFalse(disc.incomplete)
        assertEquals(3,disc.shelves().sumOf { it.cards.size })
    }

    @Test fun noPagerFullResponseContinuesAndMalformedResponseCanBeRetried() {
        val all = List(ArtistDiscography.PAGE_SIZE) { album(it+1) }
        fun parse(source: JSONObject) = DirectAlbumsPage.parse(source,0) { Card.album(it) }
        assertTrue(parse(JSONObject().put("albums",JSONArray(all))).more)
        assertFalse(parse(JSONObject().put("albums",JSONArray(all)).put("lastPage",true)).more)
        assertThrows(MusicError::class.java) { parse(JSONObject()) }
    }
}
