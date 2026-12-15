package music.tune.android

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class WatchLinkTest {
    @Test fun noApprovalWithoutAnExplicitMatchingConfirmation() {
        val id = WatchWire.id()
        val key = WatchWire.publicPart(WatchWire.keyPair())
        val pending = WatchRequest("watch-a",id,key,"user-a",120_000L)
        val accepted = pending.approved()
        val grant = requireNotNull(accepted.grant)
        assertFalse(pending.completes(1L,"user-a","watch-a",grant))
        assertTrue(accepted.completes(119_999L,"user-a","watch-a",grant))
        assertFalse(accepted.completes(120_000L,"user-a","watch-a",grant))
        assertFalse(accepted.completes(1L,"user-b","watch-a",grant))
        assertFalse(accepted.completes(1L,null,"watch-a",grant))
        assertFalse(accepted.completes(1L,"user-a","watch-b",grant))
        assertFalse(accepted.completes(1L,"user-a","watch-a",WatchWire.id()))
        assertFalse(accepted.completes(1L,"user-a","watch-a",""))
        assertFalse(pending.approved().completes(1L,"user-a","watch-a",grant))
    }

    @Test fun remoteRestrictedToChosenAccountWatchAndCurrentBinding() {
        val link = WatchWire.id()
        val peer = WatchPeer("watch","user",link)
        assertTrue(peer.permits("watch","user",link))
        assertFalse(peer.permits("watch","user2",link))
        assertFalse(peer.permits("watch",null,link))
        assertFalse(peer.permits("watch2","user",link))
        assertFalse(peer.permits("watch","user",WatchWire.id()))
        assertFalse(WatchPeer("watch","user","").permits("watch","user",""))
    }

    @Test fun codeDerivedFromRequestAndRecipient() {
        val request = "0123456789abcdef0123456789abcdef"
        val code = WatchWire.code(request, "key")
        assertTrue(code.matches(Regex("[0-9]{6}")))
        assertEquals(code, WatchWire.code(request, "key"))
        assertNotEquals(code, WatchWire.code(request, "anotherKey"))
        assertNotEquals(code, WatchWire.code("f"+request.drop(1), "key"))
        assertThrows(IllegalArgumentException::class.java) { WatchWire.code("", "key") }
    }

    @Test fun approvalIsEncryptedForOneRecipientAndOneRequest() {
        val recipient = WatchWire.keyPair()
        val other = WatchWire.keyPair()
        val id = WatchWire.id()
        val link = WatchWire.id()
        val fake = "not-a-session-for-unit-test-only"
        val sent = WatchWire.seal(id,WatchWire.publicPart(recipient),fake,link)
        assertFalse(sent.toString().contains(fake))
        assertFalse(sent.toString().contains(link))
        val received = WatchWire.open(recipient,sent,id)
        assertEquals(fake,received.getString("token"))
        assertEquals(link,received.getString("link"))
        assertThrows(Exception::class.java) { WatchWire.open(other,sent,id) }
        val replay = WatchWire.id()
        assertThrows(Exception::class.java) { WatchWire.open(recipient,JSONObject(sent.toString()).put("id",replay),replay) }
        val box = sent.getString("box")
        sent.put("box", (if (box.first()=='A') "B" else "A")+box.drop(1))
        assertThrows(Exception::class.java) { WatchWire.open(recipient,sent,id) }
    }

    @Test fun parserBoundsUntrustedPacketsAndCommands() {
        assertNull(WatchWire.read(ByteArray(0)))
        assertNull(WatchWire.read("{}".toByteArray()))
        assertNull(WatchWire.read("{\"id\":\"a\"}".toByteArray()))
        val valid = JSONObject().put("action","state").put("id",WatchWire.id()).toString().toByteArray()
        assertNotNull(WatchWire.read(valid))
        assertNull(WatchWire.read(valid,valid.size-1))
        for (command in listOf("like","previous","next","toggle","wave","volumeUp","volumeDown","state"))
            assertTrue(command, WatchWire.action(command))
        for (invalid in listOf("pair","finish","login","token","download","settings",""))
            assertFalse(invalid,WatchWire.action(invalid))
    }

    @Test fun localAndSignedUrlsNeverSharedWithRemote() {
        assertEquals("https://avatars.yandex.net/get-music/cover/200x200",
            watchArtwork("avatars.yandex.net/get-music/cover/%%"))
        assertEquals("https://avatars.mds.yandex.net/song",watchArtwork("https://avatars.mds.yandex.net/song"))
        for (cover in listOf(null,"file:///private/pic.jpg","content://album/cover","tune-cover:123","../album",
            "https://avatars.yandex.net/path?token=x", "https://other.invalid#x",
            "https://other.invalid@avatars.yandex.net/path","https://avatars.yandex.net.example.org/path"))
            assertNull(watchArtwork(cover))
    }

    @Test fun stateUsesMillisecondsAndRejectsOtherMessages() {
        val raw = WatchWire.reply(WatchWire.id(),"state").put("title","name")
            .put("artist","artist").put("cover","file:///local")
            .put("liked",true).put("playing",false).put("position",-1L).put("duration",180_000L)
        val state = WatchWire.state(raw)
        assertEquals(0L,state.position)
        assertEquals(180_000L,state.duration)
        assertTrue(state.liked)
        assertFalse(state.playing)
        assertNull(state.cover)
        raw.put("status","denied")
        assertThrows(IllegalArgumentException::class.java) { WatchWire.state(raw) }
    }
}
