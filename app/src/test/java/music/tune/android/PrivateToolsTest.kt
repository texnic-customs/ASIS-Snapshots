package music.tune.android

import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import kotlinx.coroutines.runBlocking

class PrivateToolsTest {
    @get:Rule val folder=TemporaryFolder()
    @Test fun versionRequiresTwelveConsecutiveTaps() {
        val taps=VersionTaps()
        for(i in 1..11) assertFalse(taps.hit(i*100L))
        for(i in 1..11) assertFalse(taps.hit(4000L+i*100))
        assertTrue(taps.hit(5200))
        assertFalse(taps.hit(5300))
    }

    private fun verifier(chars:CharArray):String {
        val key=PBEKeySpec(chars,ByteArray(16),210000,256)
        return "00".repeat(16)+":"+SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(key)
            .encoded.joinToString(""){ "%02x".format(it) }
    }
    @Test fun roleChecksDoNotShareAccessAndClearInput() {
        val sample=CharArray(6) { ('1'.code+it).toChar() }
        val testAdmin=sample+sample
        val admin=verifier(testAdmin)
        val audio=verifier(sample)
        assertNull(AccessCode.check(sample.copyOf(),admin,""))
        assertNull(AccessCode.check(testAdmin.copyOf(),audio,admin))
        assertNull(AccessCode.check(sample.copyOf().apply { set(2,'9') },admin,audio))
        assertEquals(LocalRole.HQ,AccessCode.check(sample,admin,audio))
        assertEquals(LocalRole.ADMIN,AccessCode.check(testAdmin,admin,audio))
        assertTrue((sample+testAdmin).all { it=='\u0000' })
        assertEquals(0,AccessCode.waitSeconds(4))
        assertEquals(30,AccessCode.waitSeconds(5))
        assertEquals(960,AccessCode.waitSeconds(70))
    }
    private fun archive(vararg entries:String) = ByteArrayOutputStream().apply {
        ZipOutputStream(this).use { zip ->
            entries.forEach {
                zip.putNextEntry(ZipEntry(it))
                zip.write(java.nio.ByteBuffer.allocate(58).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    .put("RIFF".toByteArray()).putInt(50).put("WAVEJUNK".toByteArray()).putInt(1)
                    .putShort(0).put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(2)
                    .putInt(44100).putInt(176400).putShort(4).putShort(16)
                    .put("data".toByteArray()).putInt(4).putInt(0).array())
                zip.closeEntry()
            }
        }
    }.toByteArray().inputStream()
    @Test fun waveWithOddMetadataBlockKeepsOriginalFormat() {
        val dir=folder.newFolder()
        runBlocking { SqArchive.read(archive("SQ/1. Фаза.wav"),dir) }
        val file=dir.resolve("1. Фаза.wav")
        assertEquals(AudioDetails("WAV",16,44100,1411),inspectAudio(file))
        file.writeBytes(file.readBytes().dropLast(2).toByteArray())
        assertNull(inspectAudio(file))
    }
    @Test fun referencePackDoesNotTrustNames() {
        listOf(arrayOf("../escape.wav"),arrayOf("folder/t.mp3"),arrayOf("hidden.flac"),
            arrayOf("a.wav","folder/a.wav"),arrayOf("/test.wav"),arrayOf("x\\..\\out.wav")).forEach { entries ->
            val dir=folder.newFolder()
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { SqArchive.read(archive(*entries),dir) }
            }
        }
        assertFalse(folder.root.resolve("escape.wav").exists())
    }
    @Test fun naturalOrderForCompetitionTracks() {
        val dir=folder.newFolder()
        listOf("10. LC.wav","7. L.wav","2. HF.wav","11. RC.wav","6..wav").forEach { dir.resolve(it).createNewFile() }
        assertEquals(listOf("HF","Запись № 6","L","LC","RC"),SqArchive.sorted(dir).map { SqArchive.title(it) })
    }
}
