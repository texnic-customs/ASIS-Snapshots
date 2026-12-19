package music.tune.android
import org.junit.Test
import org.junit.Assert.*
import org.json.JSONObject

class LibraryBridgeTest {
    @Test fun offlineQrOnlyAcceptsCanonicalLanPairs() {
        val token="23456789ABCDEFGH"
        fun code(ip:String)="ASIS:1:$ip:$token"
        listOf("10.0.0.1","172.16.0.8","172.31.255.9","192.168.255.255").forEach {
            assertEquals(it to token, BridgeWire.pairing(code(it)))
        }
        listOf("172.15.0.8","172.32.0.5","127.0.0.1","10.0.00.5","192.168.999.1",
            "9.9.9.9","localhost","10.0.0.5:81","10.0.0.9 ").forEach {
            assertNull(BridgeWire.pairing(code(it)))
        }
        val raw=code("192.168.1.1")
        listOf(raw+" ",raw+"A",raw.lowercase(),raw.dropLast(1),raw.replace(":1:",":2:"),raw.replace("H","I")).forEach {
            assertNull(BridgeWire.pairing(it))
        }
    }
    @Test fun compatibleWithDesktop() {
        val key=BridgeWire.key("ABCD2345EFGH6789","12345",ByteArray(32){1},ByteArray(32){3})
        val data=BridgeWire.crypt(true,key,2,0,"hello".toByteArray())
        assertEquals("58ba0eabed994e6e75fdd6da8b54329f8e34d5f077",data.joinToString(""){"%02x".format(it)})
        assertEquals("hello",BridgeWire.crypt(false,key,2,0,data).decodeToString())
        assertThrows(Exception::class.java){ BridgeWire.crypt(false,key,1,0,data) }
        assertThrows(Exception::class.java){ BridgeWire.crypt(false,key,2,1,data) }
    }
    @Test fun lanAndFilesOnly() {
        assertEquals("192.168.0.25",BridgeWire.host("192.168.0.25").hostAddress)
        for(s in listOf("localhost","0.0.0.0","1.1.1.1","127.0.0.1","192.168.0.258"))
            assertThrows(Exception::class.java){ BridgeWire.host(s) }
        val m=JSONObject().put("sha","0".repeat(64)).put("size",1).put("ext","flac")
            .put("credit","123").put("words","").put("title","Song").put("cover",0)
        BridgeWire.header(m)
        assertThrows(Exception::class.java){ BridgeWire.header(m.put("ext","../test")) }
        assertThrows(Exception::class.java){ BridgeWire.header(m.put("ext","mp3").put("size",ImportLimits.maxBytes+1)) }
    }
}
