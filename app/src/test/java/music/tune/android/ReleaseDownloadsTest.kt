package music.tune.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ReleaseDownloadsTest {
    private fun file(name: String, count: Any?) = JSONObject()
        .put("name", name).put("state", "uploaded").put("download_count", count)

    private fun phone(version: String, count: Any?) = file("ASIS-$version.apk", count)

    private fun release(version: String, vararg files: JSONObject) = JSONObject()
        .put("tag_name", "v$version").put("draft", false).put("prerelease", false)
        .put("assets", JSONArray(files.toList()))

    private fun summary(vararg releases: JSONObject): String? {
        ReleaseDownloads.record(JSONArray(releases.toList()))
        return requireNotNull(ReleaseDownloads.forRole(LocalRole.ADMIN)).value
    }

    @Test fun linuxArchivesAndPackagesShareOneCounter() {
        val text=requireNotNull(summary(release("2.2.0",phone("2.2.0",3),
            file("ASIS-2.2.0-Linux-x64.deb",2),file("ASIS-2.2.0-Linux-x64.deb",2),
            file("ASIS-2.2.0-Linux-arm64.tar.gz",5),file("ASIS-2.2.0-Linux.json",999))))
        assertTrue(text.startsWith("Всего · 10"))
        assertTrue(text.contains("Linux · x64 · deb · 2"))
        assertTrue(text.contains("Linux · arm64 · tar.gz · 5"))
        assertTrue(text.endsWith("Linux · 7  /  2.2.0 · 7"))
    }

    @Test fun splitLinuxRowsAreMergedAndMissingCountersStayUnknown() {
        val text=requireNotNull(summary(
            release("2.2.0",file("ASIS-2.2.0-Linux-x64.deb",2)),
            release("2.2.0",file("ASIS-2.2.0-Linux-x64.deb",2),file("ASIS-2.2.0-Linux-arm64.rpm",null))))
        assertTrue(text.startsWith("Всего · не менее 2"))
        assertTrue(text.contains("Linux · arm64 · rpm · нет данных"))
        assertTrue(text.endsWith("Linux · не менее 2  /  2.2.0 · не менее 2"))
    }

    @Test fun cachedCountersAreRestrictedToAdmin() {
        val data = release("2.0.2", phone("2.0.2", 0))
        val text = requireNotNull(summary(data))
        assertTrue(text.startsWith("Всего · 0\nAndroid · 0  /  2.0.2 · 0"))
        assertTrue(text.endsWith("Galaxy Watch · нет данных"))
        assertNull(ReleaseDownloads.forRole(null))
        assertNull(ReleaseDownloads.forRole(LocalRole.HQ))
        assertEquals(text, ReleaseDownloads.forRole(LocalRole.ADMIN)?.value)
    }

    @Test fun legacyAndCurrentLibraryUsageDistinguishUnknownAndMeasuredCounters() {
        val part=JSONObject().put("part",2).put("count",997).put("free",3).put("bytes",1049088)
        val stats=JSONObject().put("tracks",2).put("texts",1).put("timed",1).put("parts",JSONArray().put(part))
        val legacy=libraryUsage(stats)
        assertTrue(legacy.contains("свободно 3"))
        assertFalse(legacy.contains("GitHub"))
        assertFalse(legacy.contains("Резерв"))
        part.put("pairs",1).put("audio",1048576).put("covers",512).put("older",4)
        stats.put("versions",7).put("mirrored",6).put("indexBytes",512).put("shards",3).put("textBytes",2048)
        val now=libraryUsage(stats)
        for (expected in listOf("с копией на GitHub 6","дополнительных частей 3","отдельных мест 1",
            "вне текущей версии 4","Звук 1.0 МиБ","обложки 512 Б","тексты 2.0 КиБ")) {
            assertTrue(now,now.contains(expected))
        }
    }

    @Test fun numericOrderAndSeparatePlatformReleases() {
        val text = requireNotNull(summary(
            release("2.0.9", phone("2.0.9", 11)),
            release("2.0.0", file("ASIS-Watch-2.0.0.apk", 6)),
            release("2.0.10", phone("2.0.10", 4), file("ASIS-2.0.10-Windows-x64.exe", 7))
        ))
        assertEquals(listOf("Всего · 28", "Android · 15  /  2.0.10 · 4",
            "Windows · 7  /  2.0.10 · 7", "Galaxy Watch · 6  /  2.0.0 · 6"), text.lines())
    }

    @Test fun onlyCountExactCompletedFilesOnceAcrossDuplicateRows() {
        val v = "2.0.2"
        val row = release(v, phone(v, null), phone(v, 15), phone(v, 15),
            phone("2.0.1", 99), file("ASIS-$v-original.apk", 80), file("ASIS-$v-SHA256.txt", 40),
            file("ASIS-$v.zip", 12), file("ASIS-$v-Windows-x64.exe", 99).put("state", "open"))
        val text = requireNotNull(summary(row, row, release(v, phone(v, 2))))
        assertTrue(text.startsWith("Всего · 15\nAndroid · 15  /  2.0.2 · 15"))
        assertTrue(text.contains("Windows · нет данных"))
    }

    @Test fun omitUnstableAndMalformedReleases() {
        val v = "2.0.2"
        fun row() = release(v, phone(v, 10))
        assertNull(summary(row().put("draft", true), row().put("prerelease", true),
            row().put("draft", "false"), row().put("prerelease", JSONObject.NULL),
            row().put("tag_name", "2.0.2"), row().put("tag_name", "v2.0.2-beta"),
            row().put("assets", "invalid"), JSONObject()))
    }

    @Test fun unknownDoesNotBecomeZeroOrHideNewestVersion() {
        for (invalid in listOf(null, JSONObject.NULL, true, "7", -3, 0.5)) {
            val row = release("2.0.2", phone("2.0.2", invalid))
            assertNull(summary(row))
            val text = requireNotNull(summary(row, release("2.0.1", phone("2.0.1", 5))))
            assertTrue(text.startsWith("Всего · не менее 5\nAndroid · не менее 5  /  2.0.2 · нет данных"))
        }
        assertNull(summary())
    }

    @Test fun restrictToTwentyStableVersionsAndPreventOverflow() {
        val releases = (1..21).map { n ->
            val v = "1.0.$n"
            release(v, phone(v, if (n == 1) 100 else 1))
        }
        assertTrue(requireNotNull(summary(*releases.toTypedArray())).startsWith("Всего · 20\n"))
        val huge = requireNotNull(summary(release("2.0.0", phone("2.0.0", Long.MAX_VALUE)),
            release("2.0.1", phone("2.0.1", 1))))
        assertEquals("9223372036854775808", huge.lineSequence().first().filter(Char::isDigit))
    }
}
