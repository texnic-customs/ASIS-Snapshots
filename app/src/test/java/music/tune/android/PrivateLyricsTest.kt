package music.tune.android
import org.junit.Assert.*
import org.junit.Test

class PrivateLyricsTest {
    @Test fun readLrc() {
        val text=privateLyrics("\ufeff[00:01.50]Строка 1\n[00:09.30]Строка 2")
        assertEquals(1500L,text.lines.first().position)
        assertEquals(LyricsSource.LOCAL,text.source)
        assertEquals(text,LyricsText.fromCache(text.toCache("local"),null,true))
    }
    @Test fun readText() {
        val lines=privateLyrics("Первая\nВторая").lines
        assertEquals(2,lines.size)
        assertNull(lines.last().position)
    }
    @Test fun rejectBinaryAndVeryLongFiles() {
        listOf("","A\u0000\u0001","x".repeat(601),"a\n".repeat(820)).forEach {
            assertThrows(MusicError::class.java) { privateLyrics(it) }
        }
    }
}