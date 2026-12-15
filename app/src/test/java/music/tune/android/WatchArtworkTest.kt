package music.tune.android

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class WatchArtworkTest {
    private val path = "/get-music-content/123/album/200x200"
    private val primary = "https://music-avatars.music.yandex.net$path"
    private val mirror = "https://avatars.yandex.net$path"
    private val jpeg = byteArrayOf(-1, -40, 0, 1, -1, -39)
    private val preview = WatchPreview(Base64.getUrlEncoder().withoutPadding().encodeToString(jpeg))
    private val peer = WatchWire.id()

    private fun request(link: String = peer) = JSONObject()
        .put("action","state").put("link",link).put("id",WatchWire.id())
    private fun reply() = WatchWire.reply(WatchWire.id(),"state").put("cover", primary)
        .put("title","Title").put("artist","Name").put("playing",true)
        .put("liked",false).put("position",100L).put("duration",1_200L)

    @Test fun bothYandexHostsWorkLocallyAndOnTheRemote() {
        assertEquals(primary, watchArtwork("music-avatars.music.yandex.net/get-music-content/123/album/%%"))
        assertEquals(primary, WatchWire.state(reply()).cover)
        assertEquals(mirror, watchCoverMirror(primary))
        assertEquals(primary, watchCoverMirror(mirror))
        assertEquals(mirror, WatchWire.state(reply().put("cover",mirror)).cover)
    }

    @Test fun aBrokenCoverCanFallBackToAnAlbumOrArtistWithoutDuplication() {
        val track = Track("1","name", listOf(Card(Kind.ARTIST,"2","artist",cover = mirror)),
            "tune-cover:private", album = Card(Kind.ALBUM,"3","album",cover = primary))
        val art = requireNotNull(watchLocalArtwork(track))
        assertEquals(listOf("tune-cover:private",primary,mirror),art.sources())
        assertEquals(primary,art.sources().firstNotNullOfOrNull(::watchArtwork))
        assertEquals(listOf(mirror),watchLocalArtwork(track.copy(cover = mirror,album = null))?.sources())
        assertNull(watchLocalArtwork(null))
    }

    @Test fun onlyPublicYandexUrlsCanBeRequestedOrMirrored() {
        for (url in listOf("$primary?token=x", "$primary#secret", "https://music-avatars.music.yandex.net.evil.test$path",
            "https://localhost$path", "https://user@music-avatars.music.yandex.net$path",
            "file:///private.jpg","content://art/1","tune-cover:private")) {
            assertNull(url,watchArtwork(url))
            assertNull(url,watchCoverMirror(url))
            assertNull(url,WatchWire.state(reply().put("cover",url)).cover)
        }
        assertNull(watchCoverMirror("https://avatars.yandex.net/not-music/file"))
    }

    @Test fun aThumbnailIsSentOnceThenReusedAcrossPollsUntilArtworkChanges() {
        val cache = WatchPreviewCache()
        repeat(3) { poll ->
            val r = request().also(cache::prepare)
            val data = reply().also { preview.attach(r,it) }
            assertEquals(poll == 0,data.has("preview"))
            assertNotNull(WatchWire.read(data.toString().toByteArray()))
            cache.restore(r,data)
            val parsed = watchRemoteArtwork(WatchWire.state(data).cover)
            assertArrayEquals(jpeg, WatchPreview.jpeg(requireNotNull(parsed?.preview)))
        }
        val r = request().also(cache::prepare)
        val data = reply()
        cache.restore(r,data)
        assertEquals(primary, WatchWire.state(data).cover)
        assertEquals("", request().also(cache::prepare).getString("havePreview"))
    }

    @Test fun thumbnailsCannotCrossBindingsOrLeakIntoPairingAndLegacyPackets() {
        val cache = WatchPreviewCache()
        val old = request().also(cache::prepare)
        cache.restore(old,reply().also { preview.attach(old,it) })
        assertEquals(preview.id,request().also(cache::prepare).getString("havePreview"))
        assertEquals("",request(WatchWire.id()).also(cache::prepare).getString("havePreview"))
        assertFalse(request().put("action","pair").also(cache::prepare).has("havePreview"))
        assertFalse(reply().also { preview.attach(request(),it) }.has("preview"))
    }

    @Test fun invalidOrExcessiveAttachmentsFallBackWithoutDroppingControlPackets() {
        val request = request()
        val cache = WatchPreviewCache()
        cache.prepare(request)
        val malformed = reply().put("previewId",preview.id).put("preview","not-an-image")
        cache.restore(request,malformed)
        assertEquals(primary, WatchWire.state(malformed).cover)
        assertNull(WatchPreview.jpeg("x".repeat(8193)))
        val long = reply().put("extra","x".repeat(12_000))
        WatchPreview("x".repeat(8192)).attach(request,long)
        assertFalse(long.has("preview"))
        assertNotNull(WatchWire.read(long.toString().toByteArray()))
    }
}
