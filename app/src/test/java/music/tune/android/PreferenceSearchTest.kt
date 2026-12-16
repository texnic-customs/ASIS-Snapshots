package music.tune.android

import org.junit.Assert.*
import org.junit.Test

class PreferenceSearchTest {
    private val entries = listOf(
        PreferenceSearch("Умный DJ", "Звук","сведение диджей"),
        PreferenceSearch("Тексты песен", "", "слова синхронизация"),
        PreferenceSearch("При скачивании", "Звук", "качество flac"),
        PreferenceSearch("Автопоиск текста","Тексты песен"),
        PreferenceSearch("Сначала NetEase","Тексты песен","порядок источников"),
        PreferenceSearch("Шкала трека","Оформление","прогресс бар лента комета"),
        PreferenceSearch("Мои загрузки в Яндексе", "Моя волна","загруженные песни")
    )
    private fun hits(text: String): List<String> {
        val tokens = PreferenceSearch.words(text)
        return entries.filter { it.rank(tokens) >= 0 }.sortedBy { it.rank(tokens) }.map { it.title }
    }
    @Test fun matchesAliasesAndIndependentWords() {
        assertEquals(listOf("Умный DJ"), hits("диджей"))
        assertEquals(listOf("Умный DJ"), hits("  DJ звук "))
        assertEquals(listOf("Тексты песен"), hits("Слова"))
        assertEquals(listOf("При скачивании"), hits("FLAC скач"))
        assertEquals(listOf("Шкала трека"), hits("прогресс-бар"))
        assertEquals(listOf("Мои загрузки в Яндексе"), hits("загружённые"))
    }
    @Test fun topResultIsSpecificAndSearchHasNoFallbackForUnknownLabels() {
        assertEquals("Тексты песен",hits("Тексты песен").first())
        assertEquals("Сначала NetEase",hits("NETEASE сначала").single())
        assertTrue(hits("абракадабра").isEmpty())
        assertEquals(listOf("волна"),PreferenceSearch.words(" ВОЛНА   волна! "))
        assertTrue(PreferenceSearch.words("   ").isEmpty())
    }
    @Test fun checkAllEightSourceCombinations() {
        for (bits in 0..7) {
            val state = LyricSettingsVisibility(bits and 4 != 0, bits and 2 != 0, bits and 1 != 0)
            assertEquals(bits == 7, state.priority)
            assertEquals(bits == 6 || bits == 7, state.mirror)
            assertEquals(bits >= 5, state.canSearch)
        }
    }
}
