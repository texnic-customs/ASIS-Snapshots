package music.tune.android

import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class HomeWaveFiltersTest {
    private val settings=linkedSetOf("settingDiversity:favorite","genre:pop","settingLanguage:russian")
    private val calm=WaveBlend.at(1f,1f)
    private val seeds=waveSessionSeeds(listOf(HOME_SEED),settings,WaveMoodRotation(calm))
    private val track=Track("1","Песня",genres=listOf("pop"),language="russian")

    @Test fun resetClearsPreviousNoticeEvenWhileLoadingOrPlayingFromDownloads() {
        val reset=HomeWaveFilters.summary(emptySet(),null,emptyList())
        assertEquals("",reset)
        assertNull(HomeWaveFilters.notice(null,null,null))
        repeat(2) {
            assertNull(HomeWaveFilters.notice(reset,null,"Спокойно"))
            for(label in listOf(HomeWaveFilters.confirmed(reset),
                HomeWaveFilters.confirmed(reset,approximate=true),HomeWaveFilters.confirmed(reset,offline=true))) {
                assertEquals("",label)
                assertNull(HomeWaveFilters.notice(null,null,label))
            }
        }
        val error=HomeWaveFilters.failure("Нет сети",reset)
        assertEquals("Нет сети\nНажмите, чтобы повторить подбор",HomeWaveFilters.notice(null,error,null))
    }

    @Test fun applyingAfterResetShowsTheNewFiltersAndKeepsFeedback() {
        val title=HomeWaveFilters.summary(setOf("genre:pop"),null,emptyList())
        assertEquals("Поп",title)
        assertEquals("Подбираем треки · Поп",HomeWaveFilters.notice(title,null,null))
        assertEquals("Поп",HomeWaveFilters.notice(null,null,HomeWaveFilters.confirmed(title)))
        assertEquals("Близкая подборка · Поп",HomeWaveFilters.confirmed(title,approximate=true))
        assertEquals("Близкая подборка из загрузок · Поп",HomeWaveFilters.confirmed(title,offline=true))
        val error=HomeWaveFilters.failure("Нет сети",title)
        assertEquals("Нет сети\nНажмите, чтобы повторить подбор · Поп",HomeWaveFilters.notice(null,error,"Спокойно"))
    }

    @Test fun savedGenreKeepsItsCaptionWithoutCreatingEmptyChips() {
        assertNull(HomeWaveFilters.selectedGenre(setOf("genre:  ")))
        assertEquals("Русский",HomeWaveFilters.summary(setOf("genre:","settingLanguage:russian"),null,emptyList()))
        assertEquals("Поп",HomeWaveFilters.summary(setOf("genre:pop"),null,listOf(" " to "genre:pop")))
        assertEquals("Джаз",HomeWaveFilters.summary(setOf("genre:jazz"),null,listOf("Джаз" to "genre:jazz")))
    }

    @Test fun exactExampleAndFullMoodSquare() {
        assertEquals("Спокойно + Любимое + Поп + Русский",HomeWaveFilters.summary(settings,calm,emptyList()))
        assertEquals(listOf(HOME_SEED)+settings+"settingMoodEnergy:calm",seeds)
        assertArrayEquals(intArrayOf(25,25,25,25),WaveBlend.center.percentages())
        for(x in 0..100)for(y in 0..100) {
            val point=WaveBlend.at(x/100f,y/100f)
            assertArrayEquals(intArrayOf((100-x)*(100-y),x*(100-y),x*y,(100-x)*y).map { it*10_000 }.toIntArray(),point.weights)
            assertEquals(100,point.percentages().sum())
        }
    }

    @Test fun pressingApplyTwiceMakesTwoFreshSessionsIncludingAllFilters() {
        var calls=0
        repeat(2) { i ->
            val wave=HomeWaveFilters.load(seeds,{true}) { requested,_ ->
                assertEquals(seeds,requested)
                Wave("s"+calls++,listOf(track))
            }
            assertFalse(wave.approximate)
            assertEquals("s$i",wave.session)
        }
        assertEquals(2,calls)
    }

    @Test fun rejectedOrEmptyCombinationsDropOnlyOptionalSeedsInOrder() {
        val asked=mutableListOf<List<String>>()
        val wave=HomeWaveFilters.load(seeds,{true}) { requested,_ ->
            asked.add(requested)
            if(asked.size==1)throw MusicError("combination",422)
            Wave("session",if(requested.size==1)listOf(track) else emptyList())
        }
        assertTrue(wave.approximate)
        assertEquals(listOf(seeds,seeds-"settingDiversity:favorite",seeds-"settingDiversity:favorite"-"genre:pop",listOf(HOME_SEED)),asked)
        assertEquals(2,HomeWaveFilters.attempts(listOf(HOME_SEED,"settingMoodEnergy:fun")).size)
    }

    @Test fun playablePartialAnswerWinsImmediately() {
        val data=JSONObject().put("rejectedSeeds",JSONArray().put("genre:pop"))
        var count=0
        val response=HomeWaveFilters.load(seeds,{true}) { asked,_ ->
            count++
            Wave("first",listOf(track),HomeWaveFilters.partial(data,asked))
        }
        assertEquals(1,count)
        assertTrue(response.approximate)
        assertFalse(HomeWaveFilters.partial(JSONObject().put("acceptedSeeds",JSONArray(seeds)),seeds))
    }

    @Test fun rotorObjectsAndTagFallbackDoNotTurnMissingAcknowledgementIntoARejection() {
        val accepted=JSONArray().put(JSONObject().put("type","user").put("value","onyourwave"))
        val result=JSONObject().put("acceptedSeeds",accepted)
        assertFalse(HomeWaveFilters.partial(result,seeds))
        assertFalse(HomeWaveFilters.partial(JSONObject(),seeds))
        accepted.put(JSONObject().put("type","genre").put("value","pop"))
        assertTrue(HomeWaveFilters.partial(result,seeds))
        accepted.put(JSONObject().put("type","settingDiversity").put("tag","favorite"))
        accepted.put("settingLanguage:russian")
        accepted.put(JSONObject().put("type","settingMoodEnergy").put("value","calm"))
        assertFalse(HomeWaveFilters.partial(result,seeds))
        for(station in listOf(listOf("artist:123"),seeds+"artist:123",seeds+"playlist:123",listOf(HOME_SEED))) {
            assertFalse(HomeWaveFilters.filtered(station))
            assertEquals(listOf(station),HomeWaveFilters.attempts(station))
        }
    }

    @Test fun authNetworkQuotaAndCancellationNeverRetry() {
        for(code in listOf(0,401,403,429,500)) {
            var count=0
            val failure=runCatching { HomeWaveFilters.load(seeds,{true}) { _,_->count++;throw MusicError("stop",code) } }
            assertTrue(failure.exceptionOrNull() is MusicError)
            assertEquals(1,count)
        }
        var active=true
        val cancelled=runCatching { HomeWaveFilters.load(seeds,{active}) { _,_ ->
            active=false
            Wave("previous",listOf(track))
        } }
        assertTrue(cancelled.exceptionOrNull() is CancellationException)
    }

    @Test fun explicitGenreLanguageAndLikesSurviveDisabledLearningAndPreserveExclusions() {
        val other=track.copy(id="2",genres=listOf("rock"),language="foreign")
        val unknown=track.copy(id="3",genres=emptyList(),language=null)
        val favorite=track.copy(id="4",genres=listOf("ruspop"),language="ru")
        val ignored=track.copy(id="5")
        val filters=WaveFilterBias(settings)
        val result=WaveTuning.rank(listOf(other,unknown,track,favorite,ignored),emptyList(),WavePreferences(enabled=false),
            likes=setOf("4","5"),dislikes=setOf("5"),familiar=filters.favorite,filters=filters)
        assertEquals(listOf("4","1","3","2"),result.map { it.id })
        assertEquals(0.0,filters.score(unknown),0.0)
    }
}
