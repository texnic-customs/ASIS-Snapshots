package music.tune.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class IncomingLyricsTest {
    @Test fun keepsPlainAndTimedWordsAndNormalizesLineBreaks() {
        assertEquals("Напев\nСлова", plainLyricInput("\ufeffНапев\r\nСлова\r\n"))
        val timed = "[00:05.00]Первая\n[00:09.10]<00:09.10>Вторая"
        assertEquals(timed, plainLyricInput(timed))
        assertEquals("One", plainLyricInput("One"))
    }

    @Test fun rejectsPageLinksAttachmentsAndEmptySelections() {
        for (text in listOf("", " \t \n", "https://genius.com/a-song", "www.genius.com/a",
            "genius.com/a", "content://files/abc", "file:///track.txt", "intent://track",
            "<https://example.net/>", "http://example.org\nhttps://example.net",
            "текст\u0000", "\ufffdтекст", "слова\u001b")) {
            assertNull(plainLyricInput(text))
        }
    }

    @Test fun respectsEditorLimitsBeforeDisplayingExternalInput() {
        for (text in listOf("а".repeat(601), "а\n".repeat(801), "а\n".repeat(40_001))) {
            assertNull(plainLyricInput(text))
        }
        val valid = List(800) { "строка" }.joinToString("\n")
        assertEquals(valid, plainLyricInput(valid))
    }
}
