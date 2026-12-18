package music.tune.android
import org.junit.Assert.*
import org.junit.Test
class Library220Test {
    @Test fun searchRecoversMissingLetterAndKeepsArtist() {
        val track=Track("117219738","Кайфоград",listOf(Card(Kind.ARTIST,"312","Слава КПСС")),duration=153000)
        for(q in listOf("кайфоград","кафоград","Слава КПСС Кайфоград")){
            assertEquals(listOf(track.id),SearchAliases.personal(listOf(track,track),q).map{it.id})
        }
        assertFalse(SearchAliases.near("кайфоград2","кайфоград"))
        assertFalse(SearchAliases.near("град","градус"))
    }
    @Test fun coversStayAtTheSignedHost(){
        val filename="cover-"+"b".repeat(64)+".jpg"
        assertTrue(SharedAudio.customCover(SharedAudio.PREFIX+"2/"+filename))
        assertFalse(SharedAudio.customCover(SharedAudio.PREFIX+"0/"+filename))
        assertFalse(SharedAudio.customCover(SharedAudio.PREFIX+"2/../"+filename))
    }
}
