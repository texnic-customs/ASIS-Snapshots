package music.tune.android

import org.junit.Assert.*
import org.junit.Test

class WaveMoodTest {
    private val point = WaveBlend.at(.3f,.7f)
    private val center = WaveBlend.center
    private val home = listOf(HOME_SEED)

    @Test fun fastDarkAndSlowBrightTracksCanMatchBothAxes() {
        for (fast in listOf(true,false)) {
            val p = (if (fast) high else low).copy(brightness=if (fast) 0f else 1f)
            val scores = WaveMoodRank(center) { p }.bias(a)!!
            assertEquals(fast, scores[0] > scores[2])
            assertEquals(!fast, scores[1] > scores[3])
        }
    }

    @Test fun exactCoordinatesSurviveRoundingAndOldNeutralZoneIsGone() {
        assertArrayEquals(intArrayOf(21,9,21,49),point.percentages())
        assertArrayEquals(intArrayOf(25,25,25,25),center.percentages())
        assertEquals(WaveBlend(5800,4400),WaveBlend.at(.58f,.44f))
        val moved = WaveBlend.at(.5001f,.5002f)
        assertNotEquals(center,moved)
        assertEquals(moved,WaveBlend.decode(moved.encode()))
        assertNull(WaveBlend.decode(null))
        assertNull(WaveBlend.decode("1,10001"))
        assertNull(WaveBlend.decode("1,-1"))
        assertNull(WaveBlend.decode("0.3,0.7"))
        assertEquals(WaveBlend(0,10000),WaveBlend.at(-.3f,1.3f))
    }

    @Test fun percentagesAlwaysSumTo100AndTiesBreakClockwise() {
        for (x in 0..10000 step 137) for (y in 0..10000 step 313) {
            val p = WaveBlend(x,y)
            assertEquals(100,p.percentages().sum())
            assertEquals(WaveBlend.TOTAL,p.weights.sum())
        }
        assertArrayEquals(intArrayOf(38,13,12,37),WaveBlend.at(.25f,.5f).percentages())
        listOf("active","fun","calm","sad").forEachIndexed { index,name ->
            val corner = WaveBlend.legacy(setOf("settingMoodEnergy:" + name))!!
            assertEquals(100,corner.percentages()[index])
            assertEquals(index,WaveMoodRotation(corner).next())
        }
    }

    @Test fun weightedSessionsResumeAfterRestartAndResetWhenPointMoves() {
        var state: String? = null
        val counts = IntArray(4)
        repeat(100) {
            val rotation = WaveMoodRotation(point,state)
            counts[rotation.next()]++
            state = rotation.encode()
        }
        assertArrayEquals(intArrayOf(21,9,21,49),counts)
        val rotation = WaveMoodRotation(center)
        assertEquals(listOf(0,1,2,3),List(4) { rotation.next() })
        assertEquals(0,rotation.next())
        assertEquals(1,WaveMoodRotation(center,rotation.encode()).next())
        assertEquals(3,WaveMoodRotation(point,rotation.encode()).next())
        assertEquals(0,WaveMoodRotation(center,"5000,5000:-5000,9,0,0").next())
    }

    @Test fun onlyPersonalWaveGetsOneSupportedSeedAndOtherFiltersSurvive() {
        val settings = linkedSetOf("settingMoodEnergy:sad","genre:rock","settingLanguage:russian")
        val cursor = WaveMoodRotation(center)
        val manual = listOf("artist:123")
        assertEquals(manual,waveSessionSeeds(manual,settings,cursor))
        assertEquals(home+settings,waveSessionSeeds(home,settings,null))
        assertEquals(home,waveSessionSeeds(home,emptySet(),null))
        assertEquals(home + listOf("genre:rock","settingLanguage:russian","settingMoodEnergy:active"),
            waveSessionSeeds(home,settings,cursor))
        assertEquals("settingMoodEnergy:fun",waveSessionSeeds(home,settings,cursor).last())
    }

    private val low = AudioProfile(0f,0f,0f,90f,0f,AudioMood.CALM)
    private val high = AudioProfile(1f,1f,1f,160f,1f,AudioMood.ACTIVE)
    private val a = Track("a","Slow one")
    private val b = Track("b","Slow two")
    private val c = Track("c","Fast one")
    private val d = Track("d","Fast two")
    private fun profile(id: String) = if (id=="a" || id=="b") low else high

    @Test fun centerRotatesTargetsAcrossPagesWithAndWithoutPersonalization() {
        for (enabled in listOf(false,true)) {
            val prefs = WavePreferences(enabled=enabled,spacing=false)
            val pages = WavePageMood()
            fun rank(session: String) = WaveTuning.rank(listOf(a,c),emptyList(),prefs,
                mood=pages.forSession(session,center,::profile))
            // Each two-song page consumes two positions. Its first target alternates active and calm.
            assertEquals(listOf(c,a,c,a),List(4) { rank("session").first() })
            assertEquals(c,rank("new session").first())
            assertEquals(listOf(c,d,a,b),WaveTuning.rank(listOf(a,b,c,d),emptyList(),prefs,
                mood=WaveMoodRank(center,::profile)))
            assertEquals(listOf(a,c),WaveTuning.rank(listOf(a,c),emptyList(),prefs,
                mood=pages.forSession("session",null,::profile)))
        }
    }

    @Test fun partialProfilesAndUnknownTracksAreSafeAndLikesAndFiltersWin() {
        val prefs = WavePreferences(spacing=false)
        val active = WaveBlend(0,0)
        val weak = WaveMoodRank(active) { null }
        val slow = a.copy(waveBpm=90f,waveEnergy=0f)
        val fast = c.copy(waveBpm=160f,waveEnergy=1f)
        assertEquals(fast,WaveTuning.rank(listOf(slow,fast),emptyList(),prefs,mood=weak).first())
        assertEquals(listOf(a,c),WaveTuning.rank(listOf(a,c),emptyList(),prefs,mood=weak))
        val full = WaveMoodRank(active,::profile)
        assertEquals(a,WaveTuning.rank(listOf(a,c),emptyList(),prefs,likes=setOf(a.id),mood=full).first())
        assertEquals(listOf(a),WaveTuning.rank(listOf(a,c,d.copy(markedAi=true)),emptyList(),prefs,
            dislikes=setOf(c.id),mood=full))
    }

    @Test fun neutralMetadataStaysUncountedAndModestDifferencesCanChangeOrder() {
        val slow=a.copy(waveEnergy=.30f,waveBpm=110f)
        val fast=c.copy(waveEnergy=.70f,waveBpm=140f)
        for (enabled in listOf(false,true)) {
            val prefs=WavePreferences(enabled=enabled,spacing=false)
            val mix=WaveMoodRank(center) { null }
            assertEquals(fast,WaveTuning.rank(listOf(slow,fast),emptyList(),prefs,mood=mix).first())
            assertEquals(slow,WaveTuning.rank(listOf(fast,slow),emptyList(),prefs,mood=mix).first())
            assertEquals(0,mix.peek())
            WaveTuning.rank(listOf(a,b),emptyList(),prefs,mood=mix)
            assertEquals(0,mix.peek())
            WaveTuning.rank(listOf(fast),emptyList(),prefs,mood=mix)
            assertEquals(1,mix.peek())
            WaveTuning.rank(listOf(a,fast),emptyList(),prefs,mood=mix)
            assertEquals(2,mix.peek())
        }
    }

    @Test fun cacheKeyUsesCoordinatesNotRoundedPercentagesOrSessionCursor() {
        val key = WaveReturn.Key("account",emptySet(),null,null,false,emptySet(),true,true,false,"one",blend=center)
        assertNotEquals(key,key.copy(blend=null))
        val moved = WaveBlend(5000,5001)
        assertArrayEquals(center.percentages(),moved.percentages())
        assertNotEquals(key,key.copy(blend=moved))
        WaveMoodRotation(center).next()
        assertEquals(key,key.copy(blend=WaveBlend.at(.5f,.5f)))
    }

    @Test fun compactGenresKeepASelectedRareStationWithoutChangingTheFullList() {
        val all=((0 until 70).map { "other$it" } + listOf("Рэп","Хип-хоп","Рок","Поп","Метал","Электроника"))
            .map { it to "genre:$it" }
        for ((expanded,limit) in listOf(false to 6,true to 18)) {
            val shown=waveFilterGenres(all,setOf("genre:other65"),expanded)
            assertEquals(limit,shown.size)
            assertEquals("other65",shown.last().first)
            assertEquals(listOf("Поп","Рок","Хип-хоп","Рэп"),shown.take(4).map { it.first })
        }
        assertEquals(76,all.size)
        assertEquals(all.take(2),waveFilterGenres(all.take(2),emptySet(),false))
    }
}
