package music.tune.android

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class PublicNoticeTest {
    @Test fun privateSourceIsNotDisplayed() {
        for (url in listOf(SharedAudio.PREFIX, "https://raw.githubusercontent.com/texnic-customs/asis-library/main/index.json")) {
            assertTrue(publicPlaybackNotice("HTTP 404 $url").startsWith("Не удалось загрузить запись"))
        }
        assertEquals("Запись отозвана", publicPlaybackNotice("Запись отозвана"))
    }

    @Test fun publicDocumentsDoNotNameTheSource() {
        for (path in listOf("src/main/assets/legal/asis.txt", "src/main/java/music/tune/android/ReleaseSummary.kt")) {
            val text = File(path).readText().lowercase()
            assertFalse(text.contains("asis-library"))
            assertFalse(text.contains("библиотека asis"))
        }
    }
}
