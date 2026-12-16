package music.tune.android
import org.junit.Test
import org.junit.Assert.*
class PersonalCopiesTest {
    private val artist=Card(Kind.ARTIST,"33","Jane")
    private fun row(id:String,time:Long,rate:Long,lossless:Boolean=false,singer:Card=artist) =
        Track(id,"Все дома",listOf(singer),duration=time) to CopyQuality(lossless,16,44100,rate)
    @Test fun bestRemainsVisible() {
        val a=row("A",123000,128)
        val b=row("B",123010,320)
        val c=row("C",124400,256,true)
        assertEquals(mapOf("A" to "B"),bestPersonalCopies(listOf(a,b)))
        assertEquals(mapOf("A" to "C","B" to "C"),bestPersonalCopies(listOf(b,c,a)))
        assertTrue(bestPersonalCopies(listOf(a,row("D",125000,320))).isEmpty())
        assertTrue(bestPersonalCopies(listOf(a,row("E",123000,320,singer=artist.copy(title="Alex")))).isEmpty())
    }
}
