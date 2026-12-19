package music.tune.android

import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

/** Rotor accepts one mood seed per session. Keep the requested mix for local ranking. */
internal object HomeWaveFilters {
    val moods=listOf("Энергично","Весело","Спокойно","Грустно")
    val diversity=listOf("Любимое" to "settingDiversity:favorite","Хиты" to "settingDiversity:popular",
        "Незнакомое" to "settingDiversity:discover")
    val languages=listOf("Русский" to "settingLanguage:russian","Иностранный" to "settingLanguage:not-russian",
        "Без слов" to "settingLanguage:without-words")

    fun summary(settings:Set<String>,blend:WaveBlend?,genres:List<Pair<String,String>>):String {
        val point=blend ?: WaveBlend.legacy(settings)
        val parts=buildList {
            if(point!=null) {
                val percents=point.percentages()
                val active=percents.indices.filter { percents[it]>0 }
                add(active.joinToString(" · ") { if(active.size==1)moods[it] else moods[it]+" "+percents[it]+"%" })
            }
            diversity.firstOrNull { it.second in settings }?.let { add(it.first) }
            selectedGenre(settings)?.let { seed ->
                val id=seed.substringAfter(':')
                add(genres.firstOrNull { it.second==seed }?.first?.takeIf(String::isNotBlank) ?: when(id) {
                    "pop" -> "Поп"
                    "rock" -> "Рок"
                    "hiphop" -> "Хип-хоп"
                    "rap" -> "Рэп"
                    else -> id
                })
            }
            languages.firstOrNull { it.second in settings }?.let { add(it.first) }
        }
        return parts.joinToString(" + ")
    }

    fun selectedGenre(settings:Set<String>) =
        settings.firstOrNull { it.startsWith("genre:") && it.substringAfter(':').isNotBlank() }

    // null means no Apply request. An empty summary is a real request to reset the wave.
    fun notice(requested:String?,problem:String?,active:String?):String? {
        if(requested!=null)return requested.takeIf(String::isNotBlank)?.let { "Подбираем треки · $it" }
        return (problem ?: active)?.takeIf(String::isNotBlank)
    }

    fun failure(message:String,summary:String):String {
        val retry="$message\nНажмите, чтобы повторить подбор"
        return if(summary.isBlank())retry else "$retry · $summary"
    }

    fun confirmed(summary:String,approximate:Boolean=false,offline:Boolean=false):String = when {
        summary.isBlank() -> ""
        offline -> "Близкая подборка из загрузок · $summary"
        approximate -> "Близкая подборка · $summary"
        else -> summary
    }

    private val prefixes=setOf("genre","settingMoodEnergy","settingDiversity","settingLanguage","activity","settingActivity")
    private fun isSetting(seed:String)=seed.substringBefore(':') in prefixes && seed.substringAfter(':',"").isNotBlank()
    fun filtered(seeds:List<String>)=seeds.firstOrNull()==HOME_SEED && seeds.size>1 && seeds.drop(1).all(::isSetting)

    fun attempts(seeds:List<String>):List<List<String>> {
        if(!filtered(seeds))return listOf(seeds)
        return listOf(
            seeds,
            seeds.filterNot { it.startsWith("settingDiversity:") || it.startsWith("activity:") ||
                it.startsWith("settingActivity:") },
            seeds.filter { it==HOME_SEED || it.startsWith(WaveBlend.PREFIX) || it.startsWith("settingLanguage:") },
            listOf(HOME_SEED)
        ).distinct()
    }

    fun partial(data:JSONObject,asked:List<String>):Boolean {
        if(!filtered(asked))return false
        val rejected=data.opt("rejectedSeeds")
        if(when(rejected) {
            is JSONArray -> rejected.length()>0
            is JSONObject -> rejected.length()>0
            is String -> rejected.isNotBlank()
            else -> false
        })return true
        val accepted=data.optJSONArray("acceptedSeeds") ?: return false
        val ids=(0 until accepted.length()).mapNotNull { n ->
            when(val row=accepted.opt(n)) {
                is String -> row
                is JSONObject -> {
                    val type=row.opt("type") as? String ?: return@mapNotNull null
                    val value=(row.opt("value") as? String)?.takeIf(String::isNotBlank)
                        ?: row.opt("tag") as? String ?: return@mapNotNull null
                    "$type:$value"
                }
                else -> null
            }
        }.filter(::isSetting)
        // Some Rotor responses only acknowledge the station, not its settings.
        return ids.isNotEmpty() && asked.drop(1).any { it !in ids }
    }

    fun load(seeds:List<String>, active:()->Boolean, now:()->Long={System.nanoTime()/1_000_000L},
             fetch:(List<String>,Int)->Wave):Wave {
        val until=now()+6500L
        var last:Wave?=null
        for((i,asked) in attempts(seeds).withIndex()) {
            if(!active())throw CancellationException("Newer wave request")
            val remaining=until-now()
            if(remaining<300L)break
            val response=try { fetch(asked,minOf(remaining,3500L).toInt()) }
            catch(error:MusicError) {
                // Retry a rejected combination only. Never retry account or quota errors.
                if(error.status !in listOf(400,422) || asked.size==1)throw error
                continue
            }
            if(!active())throw CancellationException("Newer wave request")
            last=response.copy(approximate=i>0 || response.approximate)
            if(last.tracks.any { !it.unavailable })return last
        }
        return last ?: throw MusicError("Не удалось подобрать треки",cause=java.io.IOException("Rotor timeout"))
    }
}

/** A missing tag is neutral. Matching a related genre is weaker than an exact match.
 * The existing ranker still handles dislikes, personal exclusions and repeat spacing. */
internal class WaveFilterBias(settings:Set<String>) {
    val favorite="settingDiversity:favorite" in settings
    val discover="settingDiversity:discover" in settings
    private val genre=settings.firstOrNull { it.startsWith("genre:") }?.substringAfter(':')?.lowercase()
    private val family=genre?.let(::waveGenreFamily)?.takeIf { it!="other" }
    private val language=when {
        "settingLanguage:russian" in settings -> WaveLanguage.RUSSIAN
        "settingLanguage:not-russian" in settings -> WaveLanguage.FOREIGN
        "settingLanguage:without-words" in settings -> WaveLanguage.INSTRUMENTAL
        else -> null
    }
    val active=genre!=null || language!=null || favorite || discover

    fun score(track:Track):Double {
        val style=when {
            genre==null || track.genres.isEmpty() -> 0.0
            track.genres.any { it.equals(genre,true) } -> 3.5
            family!=null && track.genres.any { waveGenreFamily(it)==family } -> 1.8
            else -> -1.5
        }
        if(language==null)return style
        val actual=when(track.language?.lowercase()) {
            "ru","rus","ru-ru" -> WaveLanguage.RUSSIAN
            "en","eng","not-russian" -> WaveLanguage.FOREIGN
            "without-words","zxx" -> WaveLanguage.INSTRUMENTAL
            else -> WaveLanguage.fromWire(track.language)
        }
        return style+when(actual) {
            null -> 0.0
            language -> 3.5
            else -> -3.0
        }
    }
}
