package music.tune.android

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class PcRemoteProtocolTest {

    @Test fun mirrorOnlyLiveComputerTrack() {
        val pc = PcRemoteState(connected = true, trackId = "42", title = "Song", artist = "Artist", duration = 5000, cover = "art")
        assertNull(pc.copy(connected = false).displayTrack())
        assertNull(pc.copy(trackId = "").displayTrack())
        val track = pc.displayTrack()!!
        assertEquals("Artist", track.artistText)
        assertEquals("Song", track.title)
        assertEquals("art", track.cover)
        assertEquals(5000L, track.duration)
        assertEquals(true, pc.sameDisplay(pc.copy(position = 1000, volume = 60)))
        for (next in listOf(pc.copy(trackId = "43"), pc.copy(playing = true), pc.copy(liked = true),
            pc.copy(cover = null), pc.copy(connected = false))) assertEquals(false, pc.sameDisplay(next))
    }

    @Test fun keepLocalChoiceAndDiscardOldArtworkWhenComputerSkips() {
        val pc = PcRemoteState(connected = true, trackId = "42", cover = "art", mirror = false)
        val paused = pc.withSnapshot(PcRemoteState(connected = true, trackId = "42"))
        assertNull(paused.displayTrack())
        assertEquals("art", paused.cover)
        val next = paused.withSnapshot(PcRemoteState(connected = true, trackId = "43", playing = true))
        assertNull(next.cover)
        assertNull(next.displayTrack())
        assertEquals("43", next.copy(mirror = true).displayTrack()?.id)
        assertEquals(true, PcRemoteState().mirror)
    }

    @Test fun remoteCatalogSelectionPreservesTargetAndRejectsUnsupportedEntries() {
        val ids = (1..200).map { it.toString() }
        for (i in ids.indices) {
            val payload = PcRemoteProtocol.select(ids,i)!!
            val queue = payload.getJSONArray("ids")
            assertEquals(64,queue.length())
            assertEquals(ids[i],queue.getString(payload.getInt("index")))
        }
        val q = PcRemoteProtocol.select(listOf("file:abc","123","456"),1)!!
        assertEquals(0,q.getInt("index"))
        assertNull(PcRemoteProtocol.select(listOf("https://a"),0))
        assertNull(PcRemoteProtocol.select(listOf("1"),1))
        assertNull(PcRemoteProtocol.wave(listOf("file:///a")))
        assertEquals("user:onyourwave",PcRemoteProtocol.wave(listOf(HOME_SEED))!!.getJSONArray("seeds").getString(0))
    }

    @Test fun remoteClockStopsWhenPausedAndNeverRunsPastTrack() {
        val pc = PcRemoteState(playing=true,receivedAt=500,position=12000,duration=13000)
        assertEquals(12400L,pc.estimatedPosition(900))
        assertEquals(12000L,pc.copy(playing=false).estimatedPosition(900))
        assertEquals(13000L,pc.estimatedPosition(9000))
    }

    private val pw = "23456789ABCDEFGH"

    private fun cmd(cmd: String, value: Long = 0L, trackId: String = "t1"): JSONObject? =
        PcRemoteProtocol.command(cmd, value, trackId)

    @Test
    fun remotePairingAcceptsPrivateLanAndStrictPassword() {
        assertEquals("192.168.10.8" to pw, BridgeWire.remotePairing("ASIS:2:192.168.10.8:$pw"))
        assertEquals("10.0.0.5" to pw, BridgeWire.remotePairing("ASIS:2:10.0.0.5:$pw"))
        assertEquals("172.16.0.1" to pw, BridgeWire.remotePairing("ASIS:2:172.16.0.1:$pw"))
        assertEquals("172.31.255.254" to pw, BridgeWire.remotePairing("ASIS:2:172.31.255.254:$pw"))

        assertNull(BridgeWire.remotePairing("ASIS:2:172.15.0.1:$pw"))
        assertNull(BridgeWire.remotePairing("ASIS:2:172.32.0.1:$pw"))
        assertNull(BridgeWire.remotePairing("ASIS:2:8.8.8.8:$pw"))
        assertNull(BridgeWire.remotePairing("ASIS:2:192.168.256.8:$pw"))
        assertNull(BridgeWire.remotePairing("ASIS:2:192.168.10.8:23456789ABCDEFGI"))
        assertNull(BridgeWire.remotePairing("ASIS:2:192.168.10.8:23456789ABCDEFG0"))
        assertNull(BridgeWire.remotePairing("ASIS:2:192.168.10.8:23456789ABCDEFG"))
        assertNull(BridgeWire.remotePairing("ASIS:2:192.168.10.8:23456789ABCDEFGHJKL"))
        assertNull(BridgeWire.remotePairing("ASIS:2:192.168.10.8:"))
        assertNull(BridgeWire.remotePairing("ASIS:2:192.168.10.8"))
        assertNull(BridgeWire.remotePairing(""))
    }

    @Test
    fun modesAreNotInterchangeable() {
        val raw2 = "ASIS:2:192.168.10.8:$pw"
        val raw1 = "ASIS:1:192.168.10.8:$pw"

        assertEquals("192.168.10.8" to pw, BridgeWire.remotePairing(raw2))
        assertEquals("192.168.10.8" to pw, BridgeWire.pairing(raw1))
        assertNull(BridgeWire.remotePairing(raw1))
        assertNull(BridgeWire.pairing(raw2))

        val badLan = "ASIS:2:172.32.0.1:$pw"
        assertNull(BridgeWire.remotePairing(badLan))
        assertNull(BridgeWire.pairing(badLan.replace("ASIS:2:", "ASIS:1:")))
    }

    @Test
    fun commandAcceptsTransportAndVolume() {
        for (c in listOf("play", "pause", "next", "previous", "like")) {
            val json = cmd(c)
            assertNotNull(c, json)
            assertEquals(c, json!!.getString("cmd"))
            assertEquals("t1", json.getString("trackId"))
            assertEquals(0L, json.getLong("value"))
        }

        val seek = cmd("seek", 86400000L)
        assertNotNull(seek)
        assertEquals("seek", seek!!.getString("cmd"))
        assertEquals(86400000L, seek.getLong("value"))
        assertEquals(0L, cmd("seek", 0L)!!.getLong("value"))

        for (v in listOf(0L, 50L, 100L)) {
            val vol = PcRemoteProtocol.command("volume", v, "")
            assertNotNull("volume $v", vol)
            assertEquals("volume", vol!!.getString("cmd"))
            assertEquals("", vol.getString("trackId"))
            assertEquals(v, vol.getLong("value"))
        }
    }

    @Test
    fun commandRejectsBadIdsRangesAndUnknownCommands() {
        assertNotNull(cmd("play", 0L, "a".repeat(512)))
        assertNull(cmd("play", 0L, "a".repeat(513)))
        assertNull(cmd("play", 0L, ""))
        assertNull(cmd("seek", 0L, " "))

        assertNull(PcRemoteProtocol.command("volume", -1L, ""))
        assertNull(PcRemoteProtocol.command("volume", 101L, ""))
        assertNull(PcRemoteProtocol.command("volume", 100L, "t1"))
        assertNull(cmd("seek", -1L))
        assertNull(cmd("seek", 86400001L))

        for (c in listOf("poll", "stop", "PLAY", "play ", "volumeUp", "")) {
            assertNull(c, cmd(c))
        }
    }
}
