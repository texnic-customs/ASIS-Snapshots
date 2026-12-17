package music.tune.android

import org.junit.Assert.*
import org.junit.Test

class AddedRecordingTest {
    private val regular = Track("223", "Название", listOf(Card(Kind.ARTIST, "47", "Артист")),
        duration = 80000L, album = Card(Kind.ALBUM, "101", "Альбом"))

    @Test fun markOnlyTheAddedEditionWithoutChangingMetadata() {
        assertFalse(addedRecording(regular, false, null))
        assertTrue(addedRecording(regular, true, null))
        assertTrue(addedRecording(regular, false, "101"))
        assertFalse(addedRecording(regular, false, "102"))
        assertTrue(addedRecording(regular.copy(album = null), false, "0"))
        assertTrue(addedRecording(regular.copy(uploaded = true), false, null))
        assertTrue(addedRecording(PersonalSongs.now, false, null))
        assertFalse(regular.explicit)
    }
}
