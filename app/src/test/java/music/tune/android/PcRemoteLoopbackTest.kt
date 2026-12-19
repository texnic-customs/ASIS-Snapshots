package music.tune.android

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.Socket
import java.security.MessageDigest

/** Cross-language fixture. The Rust partner uses an empty private data directory. */
class PcRemoteLoopbackTest {
    @Test fun remoteDuringFileTransfer() {
        val dir = System.getenv("ASIS_REMOTE_QA") ?: return
        val port = File(dir, "port").readText().trim().toInt()
        fun open() = Socket("127.0.0.1", port).apply { soTimeout = 12_000 }
        val uid = "qa-handshake"
        val code = "ABCD2345EFGH6789"
        open().use { socket ->
            assertTrue(runCatching { PcRemoteProtocol.open(socket,"other",code,true) }.isFailure)
        }
        open().use { socket ->
            assertTrue(runCatching {
                val wrong = BridgePipe(socket,uid,code)
                wrong.put(JSONObject().put("hello",1))
                wrong.get()
            }.isFailure)
        }
        open().use { socket ->
            val (pc,transfer) = PcRemoteProtocol.open(socket,uid,code,true)
            assertNotNull(transfer)
            assertNotEquals(code,transfer)
            fun runCommand(request: JSONObject) {
                pc.put(request)
                val state = PcRemoteProtocol.state(PcRemoteProtocol.read(pc))
                assertEquals("Тест",state.title)
                assertEquals(24000L,state.position)
                assertTrue(state.connected)
                assertTrue(state.supportsSelection)
                assertEquals("22",state.upcoming.single().id)
            }
            runCommand(JSONObject().put("cmd","poll"))
            runCommand(PcRemoteProtocol.select(listOf("11","22"),1)!!)
            runCommand(PcRemoteProtocol.wave(listOf("user:onyourwave"))!!)
            runCommand(JSONObject().put("cmd","jump").put("trackId","track").put("target","22").put("value",1))
            runCommand(PcRemoteProtocol.select(listOf("22"),0)!!.put("insert",true))
            open().use { file ->
                val data = ByteArray(417*1300)
                for (i in 0 until 1300) byteArrayOf(-1,-5,-112,4).copyInto(data,417*i)
                val sha = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
                val pipe = BridgePipe(file,uid,transfer!!)
                pipe.put(JSONObject().put("hello",1))
                assertTrue(pipe.get().getBoolean("pc"))
                assertTrue(pipe.get().getBoolean("done"))
                pipe.put(JSONObject().put("sha",sha).put("size",data.size).put("ext","mp3").put("credit","123")
                    .put("artist","Night").put("title","Тест пульта").put("words","").put("cover",0))
                assertEquals("add",pipe.get().getString("need"))
                for (offset in data.indices step BridgeWire.CHUNK) {
                    pipe.send(data.copyOfRange(offset,minOf(offset + BridgeWire.CHUNK,data.size)))
                    if (offset == 0) {
                        runCommand(PcRemoteProtocol.command("pause",0,"track")!!)
                        runCommand(PcRemoteProtocol.command("seek",24000,"track")!!)
                        runCommand(PcRemoteProtocol.command("volume",12,"")!!)
                    }
                }
                assertTrue(pipe.get().getBoolean("ok"))
                pipe.put(JSONObject().put("done",true))
                assertTrue(pipe.get().getBoolean("end"))
            }
            runCommand(PcRemoteProtocol.command("next",0,"track")!!)
        }
    }
}
