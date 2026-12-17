package music.tune.android

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PersonalArchiveTest {
    @get:Rule val temp = TemporaryFolder()
    private val cache get() = File(temp.root, "cache")
    private val kept get() = File(temp.root, "preserved")
    private val samples = mapOf("now.mp3" to "sample1", "london.mp3" to "sample2", "circus.mp3" to "sample3")
    private val entries = samples.mapValues { (_, text) ->
        val bytes = text.toByteArray()
        LegacyRecording(bytes.size.toLong(), MessageDigest.getInstance("SHA-256")
            .digest(bytes).joinToString("") { "%02x".format(it) })
    }

    private fun archive(embedded: Map<String, String> = emptyMap()) =
        PersonalArchive(kept, cache, embedded.keys, entries) {
            ByteArrayInputStream(embedded.getValue(it).toByteArray())
        }

    @Test fun publicInstallDoesNotAdvertiseOrOpenAnyPersonalAsset() {
        val fresh = archive()
        assertTrue(fresh.preserve())
        for (name in entries.keys + "../unknown.mp3") {
            assertFalse(fresh.available(name))
            assertNull(fresh.file(name))
        }
        assertFalse(kept.exists())
        assertNull(preferredLocalAudio(PersonalSongs.CIRCUS, "auto", { null }) { fresh.file("circus.mp3") })
    }

    @Test fun allPersonalAssetsMigrateBeforeTheyArePlayedAndSurviveAPublicUpgrade() {
        assertTrue(archive(samples).preserve())
        assertFalse(cache.exists())
        val update = archive()
        assertTrue(update.preserve())
        for ((name, value) in samples) {
            assertTrue(update.available(name))
            assertEquals(value, update.file(name)?.readText())
        }
        assertEquals(entries.keys, kept.list().orEmpty().toSet())
    }

    @Test fun legacyCacheIsMigratedIndependentlyAndOnlyWhenIntact() {
        cache.mkdirs()
        File(cache, "112-now.mp3").writeText(samples.getValue("now.mp3"))
        File(cache, "112-london.mp3").writeText("changed")
        File(cache, "111-london.mp3").writeText(samples.getValue("london.mp3"))
        File(cache, "112-circus.mp3").writeText("changed")
        File(cache, "111-circus.mp3").writeText("short")
        val update = archive()
        assertTrue(update.preserve())
        assertEquals("sample1", update.file("now.mp3")?.readText())
        assertEquals("sample2", update.file("london.mp3")?.readText())
        assertFalse(update.available("circus.mp3"))
        assertNull(update.file("circus.mp3"))
        assertEquals(setOf("now.mp3", "london.mp3"), kept.list().orEmpty().toSet())
        assertEquals(5, cache.list().orEmpty().size)
    }

    @Test fun failedOrTamperedCopiesAreNotCommittedAndTheNextAttemptCanRetry() {
        val incoming = PersonalArchive(kept, cache, setOf("now.mp3"), entries) { throw IOException() }
        assertFalse(incoming.preserve())
        assertTrue(incoming.available("now.mp3"))
        for (bad in listOf("trunc", "changed", "sample1-oversized")) {
            assertFalse(archive(mapOf("now.mp3" to bad)).preserve())
            assertTrue(kept.listFiles().isNullOrEmpty())
        }
        assertTrue(archive(samples).preserve())
        File(kept, "now.mp3").writeText("changed")
        assertTrue(archive(samples).preserve())
        assertEquals("sample1", archive().file("now.mp3")?.readText())
    }

    @Test fun realRecordingsIfPresentMatchAndSurviveASecondLaunchWithoutAssets() {
        val assets = listOf(File("src/main/assets"), File("app/src/main/assets")).first { it.isDirectory }
        val files = legacyRecordings.keys.filter { File(assets, it).isFile }.toSet()
        val bridge = PersonalArchive(kept, cache, files) { File(assets, it).inputStream() }
        assertTrue(bridge.preserve())
        val update = PersonalArchive(kept, cache, emptySet()) { error("No packaged audio") }
        assertTrue(update.preserve())
        assertEquals(files, legacyRecordings.keys.filter(update::available).toSet())
        for (name in files) {
            val copy = requireNotNull(update.file(name))
            assertEquals(legacyRecordings.getValue(name).bytes, copy.length())
            if (name != "london.mp3") assertNotNull(copy.inputStream().use(::embeddedLyrics))
        }
    }

    @Test fun removingOneMigrationDeletesItsOldCachesAndOnlyItsCover() {
        cache.mkdirs()
        val picked = samples.getValue("now.mp3")
        for (ver in listOf(89,112)) File(cache,"$ver-now.mp3").writeText(picked)
        val unrelated = File(cache,"113-now.mp3").apply { writeText(picked) }
        val external = File(temp.root,"now.mp3").apply { writeText(picked) }
        val copy = archive(samples)
        assertTrue(copy.preserve())
        val image = File(kept,"now.jpg").apply { writeText("private thumbnail") }
        val other = File(kept,"london.jpg").apply { writeText("other thumbnail") }
        assertTrue(copy.remove("now.mp3"))
        assertFalse(copy.remove("now.mp3"))
        assertFalse(image.exists())
        assertTrue(other.exists())
        assertTrue(unrelated.exists())
        assertTrue(external.exists())
        assertFalse(File(kept,"now.mp3").exists())
        for (ver in listOf(89,112)) assertFalse(File(cache,"$ver-now.mp3").exists())
        for (after in listOf(copy, archive(),archive(samples))) {
            assertTrue(after.preserve())
            assertFalse(after.available("now.mp3"))
            assertNull(after.file("now.mp3"))
            assertEquals("sample2",after.file("london.mp3")?.readText())
            assertEquals("sample3",after.file("circus.mp3")?.readText())
        }
    }

    @Test fun staleCacheOrBundledAssetCannotUndoDeletionAndSharedIdIsIndependent() {
        val privateCopy=archive(samples)
        for (song in PersonalSongs.tracks) {
            val name=requireNotNull(PersonalSongs.asset(song.id))
            assertTrue(privateCopy.remove(name))
            cache.mkdirs()
            File(cache,"111-$name").writeText(samples.getValue(name))
            assertFalse(archive(samples).available(name))
            assertFalse(archive().available(name))
        }
        assertNull(PersonalSongs.asset(PersonalSongs.SHARED_NOW))
        assertFalse(privateCopy.remove(PersonalSongs.SHARED_NOW))
        assertFalse(privateCopy.remove("../now.mp3"))
    }

    @Test fun neverEraseUnrecognizedOrUnrelatedFiles() {
        cache.mkdirs()
        val bad=File(cache,"110-now.mp3").apply { writeText("garbage") }
        val sibling=File(cache,"111-circus.mp3").apply { writeText(samples.getValue("circus.mp3")) }
        val copy=archive(samples)
        assertTrue(copy.preserve())
        assertTrue(copy.remove("now.mp3"))
        assertEquals("garbage",bad.readText())
        assertEquals("sample3",sibling.readText())
        assertTrue(archive().available("circus.mp3"))
    }
}
