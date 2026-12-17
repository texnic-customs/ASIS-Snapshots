package music.tune.android
import org.junit.Assert.*
import org.junit.Test

class AsisTwoTest {
    @Test fun signedIndexRejectsAlteredContent() {
        val envelope=org.json.JSONObject(java.io.File("src/test/java/music/tune/android/editions.json").readText())
        assertEquals(0,Community.verify(envelope).getJSONObject("tracks").length())
        envelope.put("payload","e30=")
        assertTrue(runCatching { Community.verify(envelope) }.isFailure)
    }
    @Test fun deliberateShakeOnlyOnce() {
        val gate = ShakeGate()
        for (i in 0..15) assertFalse(gate.accept(100L*i, 1f, 9.8f, 1f))
        val triggers = (0..13).filter { gate.accept(2000L + 100L*it, if (it%2 == 0) 26f else -26f,0f,0f) }
        assertEquals(listOf(2),triggers)
    }
    @Test fun unifiedSearch() {
        val labels = listOf("За рулём","Тренировка","Учёба")
        val cards = labels.mapIndexed { i,name -> Card(Kind.WAVE, "activity:$i",name) }
        val index = GenreSearch(listOf(Shelf("По занятиям",cards)),true)
        listOf("еду в машине","занимаюсь","учусь").forEachIndexed { i, query ->
            assertSame(cards[i],index.filter(query).single().cards.single())
        }
        assertTrue(PreferenceSearch("Только FLAC", "Звук").rank(PreferenceSearch.words("флак")) >= 0)
    }
}
