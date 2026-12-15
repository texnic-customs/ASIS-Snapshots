package music.tune.android

import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SearchAliasesTest {
    private fun song(id: String, artist: String, title: String) =
        Track(id, title, listOf(Card(Kind.ARTIST, "10", artist)), alternate = true)

    @Test fun understandsCyrillicNamesAndMixedQueries() {
        val first = song("1", "FACE", "Наш менталитет")
        val second = song("2", "A\$AP Rocky", "Distorted Records")
        val third = song("3", "Валентин Стрыкало", "Наше лето")
        val index = SearchAliases.Index(listOf(first, second, third))
        assertEquals(listOf(first), index.search("фэйс наш менталитет"))
        assertEquals(listOf(first), index.search("Фейс nash mentalitet"))
        assertEquals(listOf(second), index.search("асап роки Distorted"))
        assertEquals(listOf(second), index.search("ASAP Rocky"))
        assertEquals(listOf(third), index.search("valentin strikalo nashe leto"))
        assertTrue(index.search("фэ").isEmpty())
        assertTrue(index.search("$$$ !!!").isEmpty())
    }

    @Test fun prioritizesPersonalMatchAfterMergingWithYandex() {
        val personal = listOf(PersonalSongs.now, PersonalSongs.london)
        assertEquals(PersonalSongs.NOW, SearchAliases.personal(personal, "seychas").first().id)
        assertEquals(PersonalSongs.LONDON, SearchAliases.personal(personal, "4 утра в Лондоне").first().id)
        val other = song("1234", "Другой", "Сейчас")
        val results = SearchResults(listOf(other, PersonalSongs.now), emptyList(), SearchBest.Song(other))
        val found = SearchAliases.preferPersonal("сейчас", results)
        assertEquals(SearchBest.Song(PersonalSongs.now), found.best)
        assertEquals(listOf(PersonalSongs.now, other), found.tracks)
    }

    @Test fun offlineCombinesFreshIndexWithPublicCacheAndDropsDeletedPrivateRows() {
        val erased = song("820000000000001", "Убран", "Раньше")
        val removedArtist = Card(Kind.ARTIST, "800000123", "Убран")
        val local = SearchResults(listOf(PersonalSongs.now), emptyList())
        val internet = song("42", "PUBLIC", "Сейчас")
        val saved = song("43", "PUBLIC", "Сейчас")
        val old = SearchResults(listOf(erased, internet), listOf(removedArtist), SearchBest.Song(erased), true)
        val result = SearchAliases.cached("сейчас", local, old, listOf(saved), true)!!
        assertEquals(listOf(PersonalSongs.now, saved, internet), result.tracks)
        assertEquals(SearchBest.Song(PersonalSongs.now), result.best)
        assertTrue(result.cards.isEmpty())
        assertFalse(result.hasMore!!)
    }

    @Test fun syntheticNumericQueriesArePrivateEvenInMixedInput() {
        listOf(PersonalSongs.NOW, "id 600000001000212", "track:9000000001", "800000025", "8170000235")
            .forEach { assertTrue(it, SearchAliases.privateQuery(it)) }
        listOf("4 am in London", "52", "T-Fest", PersonalSongs.LONDON)
            .forEach { assertFalse(it, SearchAliases.privateQuery(it)) }
    }

    @Test fun togglingCatalogReplacesIndex() {
        val first = AlternateVersions.parse(JSONObject("""{"sources":[{"tracksStorages":[{"urlTemplate":"example.org/%%","trackIds":[42]}]}]}"""))
        val second = first.copy()
        val index = SearchAliases.CatalogIndex()
        val row = song("42","A","Name")
        val a = index.get(first, null) { listOf(row) }
        assertSame(a, index.get(first, null) { error("should reuse same snapshot") })
        assertNotSame(a, index.get(second, null) { emptyList() })
        assertTrue(index.get(second, null) { error("should reuse empty snapshot") }.search("Name").isEmpty())
    }

    @Test fun signedCatalogFindsEverySyntheticIdAndExactTitleWithoutYandex() {
        val assets = listOf(File("src/main/assets"), File("app/src/main/assets")).first { it.isDirectory }
        val fck = JSONObject(File(assets,"fc.json").readText())
        val tune = JSONObject(File(assets,"tune.json").readText())
        val base = AlternateVersions.parse(fck)
        val catalog = AlternateVersions.parseCatalog(tune)
        val merged = AlternateVersions.mergeCatalogs(tune, fck)!!
        val restored = AlternateVersions.resolveSearchableTracks(base, emptyList()).toMutableMap()
        File(assets, "catalog.tsv").forEachLine { row ->
            val fields = row.split('\t')
            if (fields.size >= 4 && fields.first() in base.audio) {
                restored[fields.first()] = AlternateVersions.bundledEntry(fields, restored[fields.first()])
            }
        }
        val index = SearchAliases.CatalogIndex()
        fun find(query: String) = AlternateVersions.searchCatalogTracks(merged, restored, query,
            { it in catalog.audio }, { it in base.audio }, index)
        val ids = merged.audio.keys.filter { AlternateVersions.isSyntheticTrackId(it) }
        assertTrue(ids.size >= 927)
        val missing = ids.filter { id ->
            val indexed = find(id).singleOrNull()
            indexed == null || indexed.id != id || find(indexed.title).none { it.id == id }
        }
        assertTrue("Missing $missing", missing.isEmpty())
        val allFace = find("фейс").filter { it.artistText == "FACE" }
        assertTrue(allFace.size >= 152)
        println("Verified synthetic IDs and titles: " + ids.size + ", FACE entries: " + allFace.size)
    }
}
