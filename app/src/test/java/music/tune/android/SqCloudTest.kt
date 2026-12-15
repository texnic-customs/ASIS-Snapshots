package music.tune.android

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SqCloudTest {
    @get:Rule val folder = TemporaryFolder()
    private val data = ByteBuffer.allocate(52).order(ByteOrder.LITTLE_ENDIAN)
        .put("RIFF".toByteArray()).putInt(44).put("WAVEfmt ".toByteArray())
        .putInt(16).putShort(1).putShort(2).putInt(44100).putInt(176400)
        .putShort(4).putShort(16).put("data".toByteArray()).putInt(8).putLong(0L).array()
    private fun sha(value:ByteArray) = MessageDigest.getInstance("SHA-256").digest(value)
        .joinToString("") { "%02x".format(it) }

    private fun asset(id:Long, name:String) = JSONObject()
        .put("name",name).put("state","uploaded").put("label","Запись").put("size",data.size)
        .put("id",id).put("digest","sha256:"+sha(data))
        .put("browser_download_url","https://example.invalid/not-used")
    private fun release(vararg entries:JSONObject) = JSONObject().put("tag_name","sq-v1")
        .put("draft",false).put("assets",JSONArray(entries.toList()))
    private fun entry() = SqCloudApi.parseCatalog(release(asset(12,"01.wav")).toString()).single()

    @Test fun onlyMetadataForNumberedReleaseAssetsIsAccepted() {
        val result = SqCloudApi.parseCatalog(release(asset(78,"15.flac"),asset(12,"01.wav"),
            asset(31,"../10.wav"),asset(41,"playlist.zip"),asset(61,"20.wav").put("digest","")).toString())
        assertEquals(listOf("01.wav","15.flac"),result.map { it.name })
        assertEquals("Запись",result.first().label)
        assertThrows(IllegalArgumentException::class.java) {
            SqCloudApi.parseCatalog(release(asset(1,"01.wav"),asset(2,"01.wav")).toString())
        }
        assertThrows(IllegalArgumentException::class.java) {
            SqCloudApi.parseCatalog(release(asset(1,"02.wav")).put("draft",true).toString())
        }
        assertThrows(IllegalArgumentException::class.java) {
            SqCloudApi.parseCatalog(release(asset(1,"02.wav")).put("tag_name","other").toString())
        }
    }

    @Test fun fixedApiAndCredentialFreeRedirectsWithoutNetwork() {
        val token = ("github_pat_" + "a".repeat(40)).toCharArray()
        assertTrue(SqCloudApi.tokenValid(token))
        assertFalse(SqCloudApi.tokenValid("classic".toCharArray()))
        val catalog = SqCloudApi.request(token,null,null)
        assertEquals("https://api.github.com/repos/texnic-customs/ASIS-SQ/releases/tags/sq-v1",catalog.url.toString())
        val audio = SqCloudApi.request(token,12L,null)
        assertEquals("https://api.github.com/repos/texnic-customs/ASIS-SQ/releases/assets/12",audio.url.toString())
        assertNotNull(audio.header("Authorization"))
        assertEquals("application/octet-stream",audio.header("Accept"))
        for (host in listOf("release-assets.githubusercontent.com","objects.githubusercontent.com")) {
            val target = "https://$host/asset?part=one"
            val redirected = SqCloudApi.request(null,12L,target)
            assertNull(redirected.header("Authorization"))
            assertNull(redirected.header("Cookie"))
            assertThrows(IllegalArgumentException::class.java) { SqCloudApi.request(token,12L,target) }
        }
        token.fill('\u0000')
        assertFalse(SqCloudApi.tokenValid(token))
    }

    @Test fun redirectsCannotChangeOriginOrUseCredentials() {
        for (bad in listOf("https://objects.githubusercontent.com.evil.example/a", "http://objects.githubusercontent.com/a",
            "https://objects.githubusercontent.com:8443/a","https://objects.githubusercontent.com/a#x",
            "https://user@objects.githubusercontent.com/a","https://api.github.com/a","//objects.githubusercontent.com/a")) {
            assertFalse(SqCloudApi.validAssetRedirect(bad))
        }
    }

    @Test fun copiesOnlyTheSelectedVerifiedFile() {
        val file = File(folder.root,"sample.wav")
        var seen=0
        SqCloudApi.copyVerified(data.inputStream(),file,entry(),{}) { seen=it }
        assertEquals(99,seen)
        assertArrayEquals(data, file.readBytes())
        assertEquals(1,folder.root.listFiles()?.size)
    }

    @Test fun corruptWrongTypeAndCancelledDownloadsLeaveNoFiles() {
        val file = File(folder.root,"sample.wav")
        val item = entry()
        for (bad in listOf(item.copy(bytes=49),item.copy(bytes=55),item.copy(sha256="a".repeat(64)),
            item.copy(name="02.flac"))) {
            assertThrows(IllegalArgumentException::class.java) {
                SqCloudApi.copyVerified(data.inputStream(),file,bad,{},{})
            }
            assertFalse(file.exists())
        }
        assertThrows(CancellationException::class.java) {
            SqCloudApi.copyVerified(data.inputStream(),file,item,{ throw CancellationException("cancel") },{})
        }
        assertFalse(file.exists())
    }
}
