package music.tune.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackListQueryTest {
    @Test fun noSearchOnSingleOrEmptyList() {
        assertFalse(TrackListQuery.useful(0))
        assertFalse(TrackListQuery.useful(1))
        assertTrue(TrackListQuery.useful(2))
    }

    @Test fun artistAndTitleCanAppearInEitherOrder() {
        for (query in listOf("геКт", "Icegergert", " ICE\u00A0  ГЕКТОР ", "гек ice")) {
            assertTrue(TrackListQuery(query).matches("Гектор", "ICEGERGERT"))
        }
        assertFalse(TrackListQuery("гектор ice").matches("Багира", "ICEGERGERT"))
        assertFalse(TrackListQuery("гектор ice").matches("Гектор", "Другой артист"))
    }

    @Test fun creditsAndRussianSpellingAreSearchable() {
        assertTrue(TrackListQuery("дорн ещё").matches("Еще один день", "Первый, Иван Дорн"))
        assertTrue(TrackListQuery("елка").matches("Название", "Ёлка"))
        assertTrue(TrackListQuery("  \t\n").empty)
        assertTrue(TrackListQuery("").matches("Название", "Исполнитель"))
    }
}
