package music.tune.android

import org.junit.Assert.*
import org.junit.Test

class LyricEditorTest {
    @Test fun restoreDraftExactly() {
        val raw = "\ufeffПрипев  \r\n\r\n  Ночь 🎶\rВсё"
        val data = lyricDocument(raw,"v1")
        assertEquals("Припев  \n\n  Ночь 🎶\nВсё", editableLyrics(data))
        val text = LyricsText.fromCache(data,null,true,"v1")!!
        assertEquals(LyricsSource.LOCAL,text.source)
        assertEquals(LyricsTiming.PLAIN,text.timing)
        assertEquals("Ночь 🎶",text.lines[1].text)
    }

    @Test fun keepWordTimingWhenEdited() {
        val raw = "[offset:+30]\n[00:02.500]<00:02.500>Свет <00:02.740>ночной"
        val first = lyricDocument(raw,"a")
        val edited = editableLyrics(first).replace("Свет","Город")
        val saved = lyricDocument(edited,"a")
        assertEquals(edited,editableLyrics(saved))
        assertEquals(LyricsTiming.WORDS,LyricsText.fromCache(saved,null,true,"a")!!.timing)
        assertEquals(LyricsTiming.PLAIN,LyricsText.fromCache(saved,null,true,"b")!!.timing)
        assertEquals(raw,editableLyrics(first))
    }

    @Test fun existingFileCanBeEdited() {
        val old = privateLyrics("[00:05.202]Песня\n[00:06.043]День")
        assertEquals(old,privateLyrics(editableLyrics(old.toCache("local","recording"))))
    }

    @Test fun invalidDraftDoesNotOverwrite() {
        listOf("", "   ", "\u0000", "x".repeat(601), "x\n".repeat(801), "[00:01.03]").forEach {
            assertThrows(MusicError::class.java) { lyricDocument(it, "x") }
        }
    }
}
