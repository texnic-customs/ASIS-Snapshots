package music.tune.android

import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject

class WaveTuningTest {
    private fun song(id:String, artist:String, genre:String="") = Track(id, "Song $id",listOf(Card(Kind.ARTIST,artist,artist)),
        genres = listOf(genre).filter(String::isNotBlank))
    private val a=song("1","A")
    private val b=song("2","B")
    private val c=song("3","C")
    private val p=WavePreferences()

    @Test fun personalSkipsAndSignals() {
        assertTrue(WaveTuning.rank(listOf(a),emptyList(),p,skipped=setOf(a.id)).isEmpty())
        assertEquals(listOf(c,b),WaveTuning.rank(listOf(a,b,c),emptyList(),p,skipped=setOf(a.id),
            affinity={ if (it == c) 4.0 else 0.0 }))
        assertEquals(listOf(a,b),WaveTuning.rank(listOf(a,b),emptyList(),p.copy(learn=false),
            skipped=setOf(a.id),affinity={ if (it == b) 5.0 else 0.0 }))
    }
    @Test fun manualFocusAndMigration() {
        val old = WavePreferences.read("""{"spacing":false}""")
        assertTrue(old.learn)
        assertFalse(old.freshReleases)
        val new = old.copy(freshReleases=true,learn=false)
        assertEquals(new, WavePreferences.read(new.encode()))
        assertEquals(b.id,WaveTuning.rank(listOf(a.copy(year=2011),b.copy(year=2025)),emptyList(),new,year=2026).first().id)
        assertEquals("Хочется\nэлектроники",stationHeading("Хочется электроники",true))
    }
    @Test fun likesWithoutFakeFeedback() {
        assertEquals(b,WaveTuning.rank(listOf(a,b,c), emptyList(),p,likes=setOf("2")).first())
    }
    @Test fun selectedArtistBoostAndSpacing() {
        val picks=WaveTuning.rank(listOf(a,b,c,song("4","C")),emptyList(),p.copy(examples=listOf(song("5","C"))))
        assertEquals(c,picks.first())
        assertNotEquals("C",picks[1].artistText)
        assertEquals(4,picks.size)
    }
    @Test fun localArtistsByNameAndGenre() {
        val hint=Track("8","seed",listOf(Card(Kind.ARTIST,"","b")))
        assertEquals(b,WaveTuning.rank(listOf(a,b,c),emptyList(),p.copy(examples=listOf(hint))).first())
        assertEquals("4",WaveTuning.rank(listOf(a,b,song("4","D","hiphop")),emptyList(),
            p.copy(examples=listOf(song("5","E","hiphop")))).first().id)
    }
    @Test fun knownAIAndDislikes() {
        val marked=Track.parse(a.stored().put("isAiGenerated",true))!!
        assertTrue(Track.parse(marked.stored())!!.markedAi)
        assertEquals(listOf(c),WaveTuning.rank(listOf(marked,b,c),emptyList(),p, dislikes=setOf("2")))
        assertEquals(emptyList<Track>(),WaveTuning.rank(listOf(marked),emptyList(),p))
        assertEquals(marked,WaveTuning.rank(listOf(marked),emptyList(),p.copy(skipAi=false)).single())
        assertFalse(WaveTuning.isMarked(JSONObject("""{"title":"AI","aiGenerated":false}""")))
        assertTrue(WaveTuning.isMarked(JSONObject("""{"aiContent":{"type":"AI_GENERATED"}}""")))
    }
    @Test fun avoidRepeatsAndFallback() {
        assertEquals(listOf(b,c),WaveTuning.rank(listOf(a,b,b,c),listOf(a),p))
        assertEquals(2,WaveTuning.rank(listOf(a,b),listOf(a,b),p).size)
        assertEquals(c,WaveTuning.rank(listOf(a,b,c),emptyList(),p,played=setOf("1","2")).first())
    }
    @Test fun offPreservesOrder() {
        assertEquals(listOf(a,b,c),WaveTuning.rank(listOf(a,b,c),listOf(a),p.copy(enabled=false),likes=setOf("2")))
    }
    @Test fun preferenceRoundTripAndSize() {
        val prefs=p.copy(examples=listOf(a,b,c),spacing=false,skipAi=false)
        assertEquals(listOf("1","2","3"),WavePreferences.read(prefs.encode()).examples.map { it.id })
        assertFalse(WavePreferences.read(prefs.encode()).spacing)
        assertEquals(10, WavePreferences.read(p.copy(examples=(1..12).map {song(it.toString(),"B")}).encode()).examples.size)
    }
    @Test fun albumSelection() {
        val one=Card(Kind.ALBUM, "1","A")
        val month=Shelf("Альбомы месяца",listOf(one))
        val news=Shelf("Новые альбомы",listOf(one))
        assertEquals(listOf(news,month),albumShelves(listOf(news),listOf(month),listOf(one,one.copy(id="2",releaseType="single"))))
        assertTrue(albumShelves(emptyList(),emptyList(),emptyList()).isEmpty())
    }
}