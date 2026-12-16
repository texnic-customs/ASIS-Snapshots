package music.tune.android

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class PhoneWordSyncTest {
    @get:Rule val temp = TemporaryFolder()
    private val key = "vosk-model-small-ru-0.22"

    private fun archive(vararg entries: Pair<String, ByteArray>): File = temp.newFile().also { file ->
        ZipOutputStream(file.outputStream()).use { output ->
            for ((path, bytes) in entries) {
                output.putNextEntry(ZipEntry(path))
                output.write(bytes)
                output.closeEntry()
            }
        }
    }

    @Test fun unpacksModelUnderItsOwnRootWithoutAnExtraDirectory() {
        val root = temp.newFolder("model")
        val binary = ByteArray(72_113) { it.toByte() }
        val zip = archive(
            "$key/" to byteArrayOf(),
            "$key/am/" to byteArrayOf(),
            "$key/am/final.mdl" to binary,
            "$key/conf/model.conf" to "test config".toByteArray(),
        )
        runBlocking { PhoneWordSync.unpack(zip, root, key) }
        assertArrayEquals(binary, root.resolve("am/final.mdl").readBytes())
        assertEquals("test config", root.resolve("conf/model.conf").readText())
        assertFalse(root.resolve(key).exists())
    }

    @Test fun rejectsTraversalAndUnexpectedRootsBeforeWriting() {
        val root = temp.newFolder("model")
        val sibling = temp.newFolder("model-other")
        for (path in listOf(
            "$key/../model-other/escape",
            "$key/am/../../model-other/escape",
            "$key/..\\model-other\\escape",
            "$key-other/escape",
            "$key/am/../escape",
        )) {
            val zip = archive(path to byteArrayOf(1))
            assertThrows(path, IOException::class.java) {
                runBlocking { PhoneWordSync.unpack(zip, root, key) }
            }
            assertFalse(sibling.resolve("escape").exists())
            assertEquals(0, root.listFiles()!!.size)
        }
    }

    @Test fun refusesToReplaceExistingFiles() {
        val root = temp.newFolder("model")
        val existing = root.resolve("README")
        existing.writeText("initial")
        val zip = archive("$key/README" to "replacement".toByteArray())
        assertThrows(IOException::class.java) { runBlocking { PhoneWordSync.unpack(zip, root, key) } }
        assertEquals("initial", existing.readText())
    }
}
