package music.tune.android

import org.json.JSONObject
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class WatchReleaseTest {
    @Test fun exportedWatchNameFollowsWatchRelease() {
        assertEquals("ASIS-Watch-2.0.1.apk", UpdateInstaller.watchExportName("2.0.1"))
        assertTrue(runCatching { UpdateInstaller.watchExportName("../2.0.1") }.isFailure)
    }

    private val pkg = "ru.texnic.music"
    private val version = "1.1.8"
    private val phone = "ASIS-$version.apk"
    private val watch = "ASIS-Watch-$version.apk"
    private val base = "https://github.com/texnic-customs/ASIS/releases/download/v$version/"

    private fun asset(name:String) = JSONObject().put("state","uploaded").put("name",name)
        .put("browser_download_url",base+name).put("size",3434112)
        .put("digest","sha256:"+"a".repeat(64))
    private fun feed(vararg files:JSONObject) = JSONObject().put("tag_name","v$version")
        .put("draft",false).put("prerelease",false).put("body","<!-- asis:$pkg:121 -->\r\nОбновление")
        .put("assets",JSONArray().apply { files.forEach { put(it) } })

    @Test fun common221ReleaseUpgrades220OnBothPlatformsAndIsNotReoffered() {
        val root = "https://github.com/texnic-customs/ASIS/releases/download/v2.2.1/"
        fun apk(file: String) = asset(file).put("browser_download_url",root+file)
        val release = feed(apk("ASIS-Watch-2.2.1.apk"),apk("ASIS-2.2.1.apk"))
            .put("tag_name","v2.2.1").put("body","## ASIS 2.2.1\n<!-- asis:ru.texnic.music:146 -->\n- Настройки")
        val list = JSONArray().put(release)
        for (wear in listOf(false,true)) {
            val update = requireNotNull(AppUpdates.newest(list,pkg,145,wear))
            assertEquals(146L,update.archiveCode)
            assertEquals("2.2.1",update.version)
            assertEquals("• Настройки",update.notes)
            assertEquals(root + (if (wear) "ASIS-Watch-2.2.1.apk" else "ASIS-2.2.1.apk"),update.downloadUrl)
            assertTrue(UpdateInstaller.acceptTarget(update,wear,145,"2.2.0",onWatch=wear))
            assertFalse(UpdateInstaller.acceptTarget(update,!wear,145,"2.2.0",onWatch=!wear))
            assertNull(AppUpdates.newest(list,pkg,146,wear))
        }
        val export = requireNotNull(AppUpdates.newest(list,pkg,0,true))
        assertTrue(UpdateInstaller.acceptTarget(export,true,145,"2.2.0"))
    }

    @Test fun watchLabelAndDownloadUseTheSameReleaseAfterPhoneOnlyUpdates() {
        fun release(name: String, code: Int, isWatch: Boolean): JSONObject {
            val filename = if (isWatch) "ASIS-Watch-$name.apk" else "ASIS-$name.apk"
            return feed(asset(filename).put("browser_download_url", base.replace("v$version/", "v$name/") + filename))
                .put("tag_name", "v$name").put("body", "<!-- asis:$pkg:$code -->")
        }
        val releases = JSONArray().put(release("2.1.1",141,false)).put(release("2.1.0",140,false))
            .put(release("2.0.0",136,true))
        val apk = AppUpdates.newest(releases,pkg,0,true)!!
        assertEquals("ASIS Watch 2.0.0",apk.watchHeading())
        assertEquals("ASIS-Watch-2.0.0.apk",apk.downloadUrl.substringAfterLast('/'))
        assertEquals(UpdateInstaller.watchExportName(apk.version),apk.downloadUrl.substringAfterLast('/'))
        assertTrue(runCatching { AppUpdates.newest(releases,pkg,0,false)!!.watchHeading() }.isFailure)
        releases.put(release("2.1.2",142,true))
        assertEquals("ASIS Watch 2.1.2",AppUpdates.newest(releases,pkg,0,true)!!.watchHeading())
    }

    @Test fun splitReleaseTracksOnlyMatchingAssets() {
        val feeds = JSONArray().put(feed(asset(phone))).put(feed(asset(watch)))
        assertTrue(AppUpdates.newest(feeds,pkg,120,true)!!.watch)
        assertFalse(AppUpdates.newest(feeds,pkg,120,false)!!.watch)
        assertNull(AppUpdates.newest(feeds,pkg,121,false))
        assertNull(AppUpdates.newest(JSONArray().put(feed(asset(phone))),pkg,120,true))
    }

    @Test fun twoDigitPatchSelectsTheRightApkForBothDevices() {
        val next = "1.1.20"
        val phoneName = "ASIS-$next.apk"
        val watchName = "ASIS-Watch-$next.apk"
        val root = base.replace(version, next)
        val json = feed(
            asset(watchName).put("browser_download_url", root + watchName),
            asset(phoneName).put("browser_download_url", root + phoneName)
        ).put("tag_name", "v$next").put("body", "<!-- asis:$pkg:135 -->")
        val mobile = AppUpdates.parse(json, pkg, 126)!!
        val wearable = AppUpdates.parse(json, pkg, 126, watchSelf = true)!!
        for (previous in listOf(133L, 134L)) {
            assertEquals(mobile, AppUpdates.parse(json, pkg, previous.toInt()))
            assertEquals(wearable, AppUpdates.parse(json, pkg, previous.toInt(), watchSelf = true))
            assertTrue(UpdateInstaller.acceptTarget(mobile, false, previous, next))
            assertTrue(UpdateInstaller.acceptTarget(wearable, true, previous, next, onWatch = true))
        }
        assertEquals(root + phoneName, mobile.downloadUrl)
        assertEquals(root + watchName, wearable.downloadUrl)
        assertEquals(135L, wearable.archiveCode)
        assertTrue(UpdateInstaller.acceptTarget(mobile, false, 126, "1.1.12"))
        assertTrue(UpdateInstaller.acceptTarget(wearable, true, 126, "1.1.12", onWatch = true))
        assertEquals(wearable, AppUpdates.parse(json, pkg, 135, next))
        assertNull(AppUpdates.parse(json, pkg, 135, watchSelf = true))
        assertNull(AppUpdates.parse(json, pkg, 135))
    }

    @Test fun watchFirstInTheListNeverBecomesPhoneUpdate() {
        val json = feed(asset(watch),asset(phone))
        for (code in listOf(119,120)) {
            val update = AppUpdates.parse(json,pkg,code)!!
            assertFalse(update.watch)
            assertEquals(base+phone,update.downloadUrl)
            assertTrue(UpdateInstaller.acceptTarget(update,false,code.toLong(),version))
            assertFalse(UpdateInstaller.acceptTarget(update,true,code.toLong(),version))
        }
        assertNull(AppUpdates.parse(json,pkg,121))
        val companion = AppUpdates.parse(json,pkg,121,version)!!
        assertTrue(companion.watch)
        assertEquals(base+watch,companion.downloadUrl)
        assertTrue(UpdateInstaller.acceptTarget(companion,true,121,version))
        assertFalse(UpdateInstaller.acceptTarget(companion,false,121,version))
        assertFalse(UpdateInstaller.acceptTarget(companion,true,120,version))
        assertFalse(UpdateInstaller.acceptTarget(companion,true,121,"1.1.7"))
        assertFalse(UpdateInstaller.allowed(companion.copy(watch=false)))
    }

    @Test fun watchUpdatesSelectOnlyANewerWatchPackage() {
        val json = feed(asset(phone), asset(watch))
        val update = AppUpdates.parse(json, pkg, 120, watchSelf = true)!!
        assertEquals(base + watch, update.downloadUrl)
        assertTrue(UpdateInstaller.acceptTarget(update, true, 120, "1.1.7", onWatch = true))
        assertFalse(UpdateInstaller.acceptTarget(update, true, 121, version, onWatch = true))
        assertFalse(UpdateInstaller.acceptTarget(update, false, 120, version, onWatch = true))
        assertFalse(UpdateInstaller.acceptTarget(AppUpdates.parse(json, pkg, 120)!!, false, 120,
            "1.1.7", onWatch = true))
        assertNull(AppUpdates.parse(json, pkg, 121, watchSelf = true))
        assertNull(AppUpdates.parse(json.put("body", "<!-- asis:$pkg:122 -->"), pkg, 121, watchSelf = true))
        assertNull(AppUpdates.parse(feed(asset(phone)), pkg, 120, watchSelf = true))
        assertNull(AppUpdates.parse(feed(asset(watch)).put("prerelease",true), pkg, 120, watchSelf = true))
    }

    @Test fun aWatchRejectsAmbiguousOrMisdirectedDownloads() {
        for (json in listOf(feed(asset(watch),asset(watch)), feed(asset(watch).put("digest","")),
                feed(asset(watch).put("browser_download_url", base+phone)),
                feed(asset(watch).put("browser_download_url","https://example.org/"+watch)))) {
            assertThrows(MusicError::class.java) { AppUpdates.parse(json, pkg, 120, watchSelf = true) }
        }
    }

    @Test fun phoneOnlyAndAmbiguousReleasesAreRejectedForWatch() {
        for (release in listOf(feed(asset(phone)),feed(asset(watch),asset(watch)),
            feed(asset(watch).put("browser_download_url",base+phone)),
            feed(asset(watch).put("state","new")),feed(asset(watch).put("digest","sha256:abc")))) {
            assertThrows(MusicError::class.java) { AppUpdates.parse(release,pkg,121,version) }
        }
        val release = feed(asset(watch))
        assertNull(AppUpdates.parse(release,pkg,120,version))
        assertNull(AppUpdates.parse(release,pkg,121,"1.1.7"))
        assertNull(AppUpdates.parse(release.put("draft",true),pkg,121,version))
        assertThrows(MusicError::class.java) { AppUpdates.parse(feed(asset(watch)),pkg,120) }
    }

    @Test fun phoneHotfixKeepsTheExactPreviousWatchArchiveFor118Only() {
        val json = feed(asset(watch), asset(phone)).put("body", "<!-- asis:$pkg:122 -->")
        val update = AppUpdates.parse(json, pkg, 121)!!
        assertEquals(122L, update.archiveCode)
        assertEquals(base + phone, update.downloadUrl)
        assertTrue(UpdateInstaller.acceptTarget(update, false, 121, version))
        assertFalse(UpdateInstaller.acceptTarget(update, false, 122, version))
        assertNull(AppUpdates.parse(json, pkg, 122))

        val companion = AppUpdates.parse(json, pkg, 122, version)!!
        assertEquals(122, companion.code)
        assertEquals(121L, companion.archiveCode)
        assertEquals(base + watch, companion.downloadUrl)
        assertTrue(UpdateInstaller.acceptTarget(companion, true, 122, version))
        assertFalse(UpdateInstaller.acceptTarget(companion, false, 121, version))
        assertFalse(UpdateInstaller.acceptTarget(companion, true, 121, version))
        assertFalse(UpdateInstaller.acceptTarget(companion, true, 122, "1.1.9"))
        assertNull(AppUpdates.parse(json, pkg, 121, version))
        assertNull(AppUpdates.parse(feed(asset(watch)), pkg, 122, version))
        assertEquals(122L, companion.copy(version = "1.1.9").archiveCode)
        assertEquals(123L, companion.copy(code = 123).archiveCode)
        assertEquals(123L, companion.copy(version = "1.1.9", code = 123).archiveCode)
    }

    @Test fun bezelSeekRejectsStaleTrackOrDamagedPosition() {
        val id = "a".repeat(64)
        val request = JSONObject().put("trackId",id)
        assertTrue(WatchWire.action("seek"))
        assertEquals(12000L,WatchWire.seekTarget(request.put("position",12000),id,90000))
        assertEquals(90000L,WatchWire.seekTarget(request.put("position",Long.MAX_VALUE),id,90000))
        assertNull(WatchWire.seekTarget(request,"b".repeat(64),90000))
        assertNull(WatchWire.seekTarget(request,id,-1))
        assertNull(WatchWire.seekTarget(request.put("position",-1),id,90000))
        assertNull(WatchWire.seekTarget(request.put("position","12000"),id,90000))
    }

    @Test fun volumeAndSongKeyAreOptionalForPreviousWatchBuilds() {
        val raw=WatchWire.reply(WatchWire.id(),"state").put("title","track").put("artist","artist")
            .put("duration",1000).put("position",120).put("liked",false).put("playing",true)
        assertEquals("",WatchWire.state(raw).trackId)
        assertNull(WatchWire.state(raw).volumePercent)
        raw.put("trackId","1".repeat(64)).put("volumePercent",78)
        assertEquals("1".repeat(64),WatchWire.state(raw).trackId)
        assertEquals(78,WatchWire.state(raw).volumePercent)
        assertNull(WatchWire.state(raw.put("volumePercent",101)).volumePercent)
    }
}
