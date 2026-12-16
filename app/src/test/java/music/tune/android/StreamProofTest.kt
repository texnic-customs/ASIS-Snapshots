package music.tune.android

import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class StreamProofTest {
    private val raw = ByteBuffer.allocate(42).putInt(0x664c6143).putInt(0x80000022.toInt())
        .putShort(4096).putShort(4096)
        .putLong(18, (44100L shl 44) or (1L shl 41) or (15L shl 36) or 4410000L).array()

    @Test fun streamInfoAndActualSize() {
        val info = flacHeader(raw)
        assertEquals(FlacHeader(44100,16,2,4410000), info)
        val audio = confirmStream("audio/flac",44100,2,-1,info,11_462_500,99_999)!!
        assertEquals("FLAC · 16 бит · 44.1 кГц · ≈ 917 кбит/с", audio.label)
        assertTrue(audio.evidence.contains("декодер"))
        assertTrue(confirmStream("audio/raw",44100,2,-1,info,0,0)!!.label.startsWith("FLAC"))
    }

    @Test fun neverGuessFromBitrateOrPcm() {
        assertNull(confirmStream(null,44100,2,917000,null,11_462_500,100_000))
        assertNull(confirmStream("audio/raw",44100,2,1411200,null,0,0))
        assertNull(confirmStream("audio/raw",48000,2,1411200,flacHeader(raw),0,0))
        assertTrue(confirmStream("audio/mp4a-latm",44100,2,917000,flacHeader(raw),0,0)!!.label.startsWith("AAC"))
        assertEquals("FLAC · 44.1 кГц", confirmStream("audio/flac",44100,2,-1,null,0,0)!!.label)
        assertEquals("FLAC · 48 кГц · 150 кбит/с", confirmStream("audio/flac",48000,2,150000,null,0,0)!!.label)
    }

    @Test fun malformedOrPartialHeaderIsNotEvidence() {
        assertNull(flacHeader(raw.copyOf(41)))
        assertNull(flacHeader(raw.clone().also { it[4] = 1 }))
        for (i in listOf(0,7,10)) assertNull(flacHeader(raw.clone().also { it[i] = 0 }))
        assertNull(flacHeader(raw.clone().also { it.fill(0,18,26) }))
    }

    @Test fun decoderSelectionSupersedesServiceHintsEvenAfterProofWasReplacedByARangeRequest() {
        val service = "FLAC · по данным сервиса"
        for (rate in listOf(44_100, 48_000)) {
            val signal = confirmStream("audio/flac",rate,2,-1,null,0,180_000)!!
            assertEquals(signal, playingReport(service, signal))
            assertEquals(signal, playingReport(null, signal))
            assertFalse(playingReport(service, signal)!!.label.contains("бит"))
            val flac = confirmStream("audio/flac",rate,2,-1,FlacHeader(rate,24,2,rate*180L),38_520_000,180_000)!!
            assertTrue(playingReport(service, flac)!!.label.contains("24 бит"))
            assertTrue(playingReport(service, flac)!!.label.contains("1712 кбит/с"))
            assertTrue(playingReport(service, flac)!!.evidence.contains("декодер"))
            val pcmOnly = confirmStream("audio/raw",rate,2,1536000,null,0,180_000)
            assertTrue(playingReport(service, pcmOnly)!!.evidence.contains("пока не подтверждён"))
        }
        val another = confirmStream("audio/mp4a-latm",44100,2,-1,null,0,0)!!
        assertEquals(another, playingReport("FLAC · 24 бит · 48 кГц", another))
        val changed = confirmStream("audio/flac",44100,2,-1,null,0,0)!!
        assertEquals(changed, playingReport("FLAC · 24 бит · 48 кГц", changed))
        assertEquals("FLAC · 24 бит · 44.1 кГц", playingReport("FLAC · 24 бит · 44.1 кГц", changed)!!.label)
    }
}
