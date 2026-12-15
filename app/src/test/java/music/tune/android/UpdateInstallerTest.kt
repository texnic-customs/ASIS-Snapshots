package music.tune.android

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream

class UpdateInstallerTest {
    private val url = "https://github.com/texnic-customs/ASIS/releases/download/v1.1.4/ASIS-1.1.4.apk"
    private val update = AppUpdate(
        "1.1.4", url, "", 114,
        "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", 3L
    )

    @Test fun onlyAcceptsOneVersionedAssetInOurRepository() {
        assertTrue(UpdateInstaller.allowed(update))
        for (invalid in listOf(
            url.replace("https:", "http:"),
            url.replace("github.com", "github.com@example.org"),
            url.replace("/texnic-customs/", "/unknown/"),
            url.replace("v1.1.4", "v1.1.5"),
            url + "?url=x", url + "#x", url + ".zip"
        )) assertFalse(invalid, UpdateInstaller.allowed(update.copy(downloadUrl = invalid)))
        assertFalse(UpdateInstaller.allowed(update.copy(size = 0)))
        assertFalse(UpdateInstaller.allowed(update.copy(size = Long.MAX_VALUE)))
        assertFalse(UpdateInstaller.allowed(update.copy(sha256 = "01234")))
        assertFalse(UpdateInstaller.allowed(update.copy(version = "1.1.4-beta")))
    }

    @Test fun limitsRedirectsToHttpsReleaseStorage() {
        val cdn = "release-assets.githubusercontent.com"
        assertTrue(UpdateInstaller.allowedRedirect("https://$cdn/file?signed=123"))
        assertTrue(UpdateInstaller.allowedRedirect("https://objects.githubusercontent.com/file"))
        for (invalid in listOf(
            "http://$cdn/file", "https://$cdn:444/file", "https://$cdn.evil.invalid/file",
            "https://user@$cdn/file", "https://$cdn/file#frag", "https://github.com/file",
            "https://raw.githubusercontent.com/file", "/relative/path", "not a URL"
        )) assertFalse(invalid, UpdateInstaller.allowedRedirect(invalid))
    }

    @Test fun checksDigestAndSizeBeforeInstalling() {
        fun copy(value: String, meta: AppUpdate = update): String = runBlocking {
            val out = ByteArrayOutputStream()
            UpdateInstaller.copyChecked(value.byteInputStream(), out, meta)
            out.toString("UTF-8")
        }
        assertEquals("abc", copy("abc"))
        assertEquals("abc", copy("abc", update.copy(sha256 = update.sha256.uppercase())))
        for (bad in listOf("", "ab", "abcd", "def")) {
            assertThrows(MusicError::class.java) { copy(bad) }
        }
    }
}
