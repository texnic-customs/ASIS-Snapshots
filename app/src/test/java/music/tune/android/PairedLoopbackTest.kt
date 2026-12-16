package music.tune.android
import org.junit.*
import org.json.JSONObject
import java.net.Socket
import java.io.File
import java.security.MessageDigest

class PairedLoopbackTest {
    @Test fun desktopRoundTrip(){
        val dir=System.getenv("ASIS_BRIDGE_QA") ?: return
        val port=File(dir,"port").readText().trim().toInt()
        Socket("127.0.0.1",port).use { socket ->
            socket.soTimeout=30000
            val p=BridgePipe(socket,"qa-handshake","ABCD2345EFGH6789")
            p.put(JSONObject().put("hello",1))
            val data=ByteArray(417*1300)
            for(i in 0 until 1300) byteArrayOf(-1,-5,-112,4).copyInto(data,417*i)
            val sha=MessageDigest.getInstance("SHA-256").digest(data).joinToString(""){"%02x".format(it)}
            val info=JSONObject().put("sha",sha).put("size",data.size).put("ext","mp3").put("credit","123")
                .put("artist","Night").put("title","Имена").put("words","[00:00.11]Слова").put("cover",0)
            val done=JSONObject().put("done",true)
            p.put(info)
            Assert.assertEquals("add",p.get().getString("need"))
            for(offset in data.indices step BridgeWire.CHUNK)
                p.send(data.copyOfRange(offset,minOf(offset+BridgeWire.CHUNK,data.size)))
            Assert.assertTrue(p.get().getBoolean("ok"))
            p.put(done)
            val back=p.get()
            BridgeWire.header(back)
            Assert.assertEquals(sha,back.getString("sha"))
            Assert.assertEquals("Имена",back.getString("title"))
            Assert.assertEquals("[00:00.11]Слова",back.getString("words").trim())
            p.put(JSONObject().put("need","add"))
            var pos=0
            while(pos<data.size){
                val block=p.read(BridgeWire.CHUNK)
                Assert.assertArrayEquals(data.copyOfRange(pos,pos+block.size),block)
                pos+=block.size
            }
            p.put(JSONObject().put("ok",true))
            Assert.assertTrue(p.get().getBoolean("done"))
            p.put(info.put("title","Другая подпись"))
            Assert.assertEquals("edit",p.get().getString("need"))
            Assert.assertTrue(p.get().getBoolean("ok"))
            p.put(done)
            Assert.assertTrue(p.get().getBoolean("end"))
        }
    }
}
