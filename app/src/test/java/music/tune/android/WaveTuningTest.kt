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

    @Test fun changingExamplesPreservesAllPlaybackAndLearningSwitches() {
        val before = p.copy(enabled=false, learn=false, smart=true, freshReleases=true,
            spacing=false, skipAi=false, examples=listOf(a))
        val changed = before.withExamples(listOf(c,b,c))
        assertEquals(before.copy(examples=listOf(c,b)), changed)
        assertEquals(before.copy(examples=emptyList()), changed.withExamples(emptyList()))
        val restored = WavePreferences.read(changed.encode())
        assertEquals(changed.copy(examples=emptyList()), restored.copy(examples=emptyList()))
        assertEquals(changed.examples.map { Triple(it.id,it.title,it.artistText) },
            restored.examples.map { Triple(it.id,it.title,it.artistText) })
    }

    @Test fun tenDistinctSongsRemainInSelectionOrderAcrossChanges() {
        val all = (1..12).map { song("$it","X") }
        val first = p.withExamples(listOf(all.first()) + all)
        assertEquals(all.take(10), first.examples)
        val second = first.copy(learn=false, spacing=false, enabled=false).withSmart(true)
        assertEquals(first.examples, second.examples)
        assertEquals(all.drop(1).take(10), second.withExamples(second.examples.drop(1) + all[10]).examples)
    }

    @Test fun djPicksCompatibleIntroOnlyAmongComparableSongs() {
        val anchor = song("10","X")
        val input = listOf(a,b,c)
        val mix: (Track,Track)->Double? = { _, next -> if (next == b) 1.0 else 0.0 }
        for (spacing in listOf(true,false)) {
            val prefs = p.copy(spacing=spacing)
            assertEquals(b,WaveTuning.rank(input,listOf(anchor),prefs,transition=mix).first())
            assertEquals(input,WaveTuning.rank(input,listOf(anchor),prefs,transition={_,_->null}))
            assertEquals(a,WaveTuning.rank(input,listOf(anchor),prefs,dislikes=setOf(b.id),transition=mix).first())
            assertEquals(a,WaveTuning.rank(input,listOf(anchor),prefs.copy(examples=listOf(a)),transition=mix).first())
            assertEquals(input,WaveTuning.rank(input,listOf(anchor),prefs.copy(enabled=false),transition={_,_->error("disabled")}))
            assertEquals(a,WaveTuning.rank(input,emptyList(),prefs,transition=mix).first())
        }
    }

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

    @Test fun indexedSpacingMatchesThreeTrackScanIncludingAliasesGuestsAndUntouchedTail() {
        val random = kotlin.random.Random(116)
        fun track(id: Int) = Track(id.toString(), "Song $id", List(random.nextInt(4)) {
            val n = random.nextInt(10)
            Card(Kind.ARTIST, if (random.nextBoolean()) "id$n" else "", " Artist ${n % 7} ")
        })
        fun overlaps(a: Track, b: Track) = a.artists.any { left -> b.artists.any { right ->
            (left.id.isNotBlank() && left.id == right.id) ||
                left.title.trim().equals(right.title.trim(), ignoreCase = true)
        } }
        repeat(24) { pass ->
            val batch = List(72) { track(it) }
            val recent = List(pass % 5) { track(-it - 1) }
            val expected = recent.toMutableList()
            val pending = batch.take(48).withIndex().toMutableList()
            while (pending.isNotEmpty()) {
                val latest = expected.takeLast(3).asReversed()
                val best = pending.maxBy { entry ->
                    -entry.index * .42 - when (latest.indexOfFirst { overlaps(it, entry.value) }) {
                        0 -> 12.0; 1 -> 6.0; 2 -> 3.0; else -> 0.0
                    }
                }
                expected.add(best.value)
                pending.remove(best)
            }
            val ranked = WaveTuning.rank(batch, recent, p)
            assertEquals(expected.drop(recent.size) + batch.drop(48), ranked)
            assertEquals(batch, WaveTuning.rank(batch, recent, p.copy(spacing = false)))
        }
    }

    @Test fun equalScoresKeepServerOrderWithAndWithoutSpacing() {
        for (spacing in listOf(false, true)) {
            val tracks = listOf(a, b, c)
            val result = WaveTuning.rank(tracks, emptyList(), p.copy(spacing = spacing),
                affinity = { tracks.indexOf(it) * .42 })
            assertEquals(tracks, result)
        }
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
