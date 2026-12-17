package music.tune.android
import org.junit.Test
import org.junit.Assert.*
import java.io.File

class SharedAudioTest {
    @Test fun signedBundleAndTamper(){
        val assets=File("src/main/assets")
        val key=File(assets,"library210.pub").readBytes()
        val raw=File(assets,"asis-library.json").readText()
        val song=SharedAudio.parse(raw,key).tracks.getValue("143970958")
        assertEquals("38638490",song.album)
        assertTrue(song.url.endsWith(".mp3"))
        assertTrue(runCatching{SharedAudio.parse(raw.replace("143970958","143970959"),key)}.isFailure)
    }
}
