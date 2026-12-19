package music.tune.android

import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

class SqImageMixTest {
    @Test fun legacyAndNewProfilesStayIndependent() {
        val p=SqProfile.initial(1)
        val old=p.encode().apply { remove("lcShift"); remove("rcShift") }
        assertEquals(p,SqProfile.parse(old))
        val adjusted=p.copy(mix=SqMix(delay=3, lcShift=-12, rcShift=24))
        val b=SqBank(active=1).save(adjusted)
        assertEquals(b,SqBank.parse(b.encode()))
        assertEquals(adjusted,b.selected)
        assertFalse(b.slots[0].mix.active)
        assertTrue(b.selected.mix.active)
        val doc=org.json.JSONObject(b.encode())
        val slot=doc.getJSONArray("slots").getJSONObject(1)
        slot.put("rcShift",-101)
        assertNull(SqBank.parse(doc.toString()))
        slot.remove("rcShift")
        assertNull(SqBank.parse(doc.toString()))
    }

    @Test fun fivePannedTonesPlayAtOnce() {
        val cycles=doubleArrayOf(3.25,9.5,17.25,26.75,39.5)
        val tone=Array(5) { k -> FloatArray(2048) { i -> sin(2*PI*cycles[k]*i/512).toFloat() } }
        val data=Array(2048){ i ->
            val pair=FloatArray(2)
            SqPoint.entries.forEachIndexed { k,p ->
                pair[0]+=.09f*tone[k][i]*p.left
                pair[1]+=.09f*tone[k][i]*p.right
            }
            pair
        }
        for ((lc,rc) in listOf(0 to 0, 60 to 0, 0 to -60, 60 to -60, -60 to 60, 300 to -300, -300 to 300)) {
            val dsp=SqMixer(48000,SqMix(lcShift=lc,rcShift=rc))
            val projection=FloatArray(5)
            repeat(16384) { n ->
                val frame=data[n%2048].copyOf()
                dsp.process(frame)
                if (lc==0 && rc==0) assertArrayEquals(data[n%2048],frame,0f)
                else if(n>=8192) {
                    val i=(n-512)%2048
                    val dl=frame[0]-data[i][0]
                    val dr=frame[1]-data[i][1]
                    assertEquals(0f,dl+dr,1e-6f)
                    for (k in 0..4) projection[k]+=dr*tone[k][i]
                }
            }
            val expected=listOf(0,lc,0,rc,0)
            SqPoint.entries.forEachIndexed { k,p ->
                val delta = when {
                    expected[k] == 300 && p == SqPoint.LC -> (p.left - p.right) / 2f
                    expected[k] == -300 && p == SqPoint.RC -> (p.left - p.right) / 2f
                    expected[k] == 300 -> p.left
                    expected[k] == -300 -> -p.right
                    else -> .00075f * expected[k] * (p.left + p.right)
                }
                assertEquals(p.name,delta,projection[k]/4096f/.09f,.003f)
            }
        }
    }

    @Test fun fullScaleAndBypassDoNotLeaveOldAudio() {
        val mix=SqMix(lcShift=-300,rcShift=300)
        val dsp=SqMixer(44100,mix)
        val frame=FloatArray(2)
        repeat(10000) { i ->
            frame[0]=sin(2*PI*480*i/44100).toFloat()
            frame[1]=.405f*frame[0]
            dsp.process(frame)
            assertTrue(frame.all { it in -1f..1f })
        }
        dsp.configure(SqMix())
        repeat(2000) { frame.fill(0f);dsp.process(frame) }
        assertFalse(dsp.active)
        dsp.configure(mix)
        repeat(2500) {frame.fill(0f);dsp.process(frame);assertArrayEquals(floatArrayOf(0f,0f),frame,0f)}
    }
}
