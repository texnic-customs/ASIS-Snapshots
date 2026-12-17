package music.tune.android

import org.json.JSONObject
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class AppUpdatesTest {
    private val pkg = "ru.texnic.music"
    private val url = "https://github.com/texnic-customs/ASIS/releases/download/v1.1.4/ASIS-1.1.4.apk"
    private val asset get() = JSONObject().put("name","ASIS-1.1.4.apk").put("state","uploaded")
        .put("digest","sha256:" + "a".repeat(64)).put("size", 14390866).put("browser_download_url",url)
    private fun feed(apk: JSONObject = asset) = JSONObject().put("tag_name","v1.1.4")
        .put("draft",false).put("prerelease",false)
        .put("body","## ASIS 1.1.4\r\nБыстрый запуск\r\n\r\n<!-- asis:ru.texnic.music:114 -->\r\n")
        .put("assets",JSONArray().put(JSONObject().put("name","LICENSE")).put(apk))
    private fun reject(obj: JSONObject) {
        assertThrows(MusicError::class.java) { AppUpdates.parse(obj,pkg,113) }
    }
    @Test fun onlyOffersHigherStableReleases() {
        assertNull(AppUpdates.parse(feed(),pkg,114))
        assertNull(AppUpdates.parse(feed(),pkg,115))
        assertNull(AppUpdates.parse(feed().put("prerelease",true),pkg,113))
        assertNull(AppUpdates.parse(feed().put("draft",true),pkg,113))
        assertEquals(AppUpdate("1.1.4",url,"Быстрый запуск",114,"a".repeat(64),14390866),AppUpdates.parse(feed(),pkg,113))
    }
    private fun notes(text: String): String {
        val update = feed().put("body", "<!-- asis:ru.texnic.music:114 -->\r\n" + text)
        return AppUpdates.parse(update, pkg, 113)!!.notes
    }

    @Test fun keepsAllChangeItemsAndCompletesLongLines() {
        val items = (1..15).map { "Пункт $it. " + "Подробное описание. ".repeat(6) + "Готово 🎧" }
        val text = "### На телефоне\r\n" + items.joinToString("\r\n") { "* $it" }
        assertEquals("На телефоне\n" + items.joinToString("\n") { "• $it" }, notes(text))
        val oneLine = "я".repeat(639) + "🎧 Последняя фраза."
        assertEquals(oneLine, notes(oneLine))
    }

    @Test fun keepsUsefulTextWhenAChangeContainsALink() {
        val text = """
            ## ASIS 1.1.4
            - ASIS покажет [список](https://github.com/texnic-customs/ASIS/issues) и **сохранит** позицию.
            ASIS снова открывает очередь.
            Исходный код · [Android](https://github.com/texnic-customs/ASIS-Snapshots)
        """.trimIndent()
        assertEquals("• ASIS покажет список и сохранит позицию.\nASIS снова открывает очередь.", notes(text))
        assertEquals("", notes("## ASIS 1.1.4\n\n"))
    }

    @Test fun sameTagHotfixSelectsOnlyTheCurrentApkAndStopsAfterInstall() {
        val hotfix = feed().put("body", "Мини-обновление\n<!-- asis:ru.texnic.music:115 -->")
            .put("assets", JSONArray().put(asset.put("name", "ASIS-1.1.4-original.apk")).put(asset))
        assertEquals(AppUpdate("1.1.4", url, "Мини-обновление", 115, "a".repeat(64), 14390866),
            AppUpdates.parse(hotfix, pkg, 114))
        assertNull(AppUpdates.parse(hotfix, pkg, 115))
    }
    @Test fun rejectsForeignPackageOrBadVersion() {
        reject(feed().put("body","<!-- asis:other.apk:114 -->"))
        reject(feed().put("body","<!-- asis:ru.texnic.music:0114 -->"))
        reject(feed().put("tag_name","v1.1.5"))
        reject(feed().put("tag_name","v1.1.4-beta"))
        reject(feed().put("body","<!-- asis:ru.texnic.music:114 -->\n<!-- asis:ru.texnic.music:115 -->"))
    }
    @Test fun requiresOneExactFinishedAsset() {
        reject(feed().put("assets",JSONArray().put(asset).put(asset)))
        reject(feed(asset.put("digest","md5:"+"e".repeat(64))))
        reject(feed(asset.put("size","123")))
        reject(feed(asset.put("state","open")))
        reject(feed(asset.put("browser_download_url",url.replace("texnic-customs","other"))))
        reject(feed(asset.put("browser_download_url",url.replace("https://","http://"))))
        reject(feed(asset.put("browser_download_url",url + "?token=1")))
    }
}
