package music.tune.android

import org.junit.Assert.*
import org.junit.Test

class FoldWaveRailTest {
    private fun wave(seed: String, title: String = "Название") = WheelItem(
        "WAVE", "wheel-item", title, Card(Kind.WAVE, seed, title, seeds = listOf(seed))
    )

    @Test fun captionsFollowTheContent() {
        assertEquals("Артист", FoldRecommendation.caption(wave("artist:10213190")))
        assertEquals("Трек", FoldRecommendation.caption(wave("track:132069094")))
        assertEquals("Жанр", FoldRecommendation.caption(wave("genre:rock")))
        assertEquals("Для вас", FoldRecommendation.caption(wave("mood:shake", "Встряхнуть волну")))
        assertEquals("Настройки", FoldRecommendation.caption(WheelItem("SETTING", "s", "Выбрать", null)))
    }

    @Test fun activeSelectionUsesTheWaveKeyAndNeverInterceptsAnAlbum() {
        val artist = wave("artist:123")
        val album = WheelItem("ALBUM", "album-item", "Релиз", Card(Kind.ALBUM, "artist:123", "Релиз"))
        assertTrue(FoldRecommendation.active(artist, "artist:123"))
        assertFalse(FoldRecommendation.active(artist, "wheel-item"))
        assertFalse(FoldRecommendation.active(artist, null))
        assertFalse(FoldRecommendation.active(album, "artist:123"))
        assertEquals("Альбом", FoldRecommendation.caption(album))
    }

    @Test fun cardNumbersAreOneBasedAndAligned() {
        assertEquals("01", FoldRecommendation.number(0))
        assertEquals("09", FoldRecommendation.number(8))
        assertEquals("10", FoldRecommendation.number(9))
        assertEquals("20", FoldRecommendation.number(19))
    }
}
