package music.tune.android

import org.junit.Assert.*
import org.junit.Test

class GenreSearchTest {
    private val rap = Card(Kind.WAVE, "genre:rap", "Рэп")
    private val hipHop = Card(Kind.WAVE, "123", "Хип-хоп", seeds = listOf("genre:hiphop"), color = "#FFDDEE")
    private val local = Card(Kind.WAVE, "genre:rusrap", "Русский рэп")
    private val shelves = listOf(Shelf("Жанры", listOf(local, hipHop, rap)),
        Shelf("Настроение", listOf(Card(Kind.WAVE, "mood:rap", "Рэп для прогулок"))))
    private val index = GenreSearch(shelves)

    @Test fun clearingRestoresSectionsAndLeavesOriginalStationPayloadsIntact() {
        assertSame(shelves, index.filter(""))
        assertSame(shelves, index.filter("  "))
        for (text in listOf("хипхоп", "   ХИП хоп ", "hip hop", "hip-hop", "HIP")) {
            val match = index.filter(text).single().cards.single()
            assertSame(hipHop, match)
            assertEquals(listOf("genre:hiphop"), match.stationSeeds())
        }
        assertTrue(index.filter("джаз").isEmpty())
    }

    @Test fun exactMatchesFirstThenPartialInOriginalOrderAndNoMoods() {
        assertEquals(listOf(rap, local), index.filter("рэп").single().cards)
        assertEquals(listOf(rap, local), index.filter("rap").single().cards)
        assertEquals(listOf(local), index.filter("рэп рус").single().cards)
        assertTrue(index.filter("прогулок").isEmpty())
    }
}
