package music.tune.android

import org.json.JSONArray
import org.json.JSONObject

/** The edition id stays fixed when editing the credits. A missing artist id
 * represents a name only, never the id of a similarly named performer. */
internal data class LibraryCredits(val song:String, val artists:List<Card>, val disc:Int=0, val position:Int=0) {
    val by get()=artists.joinToString(", "){it.title}
    val title get()=("$by · $song").take(240)

    fun possibleDuplicate(targetId:String, entries:Map<String,SharedAudio.Entry>):String? {
        val lead = artists.firstOrNull() ?: return null
        val titleKey = creditKey(song)
        val name = creditKey(lead.title)
        return entries.entries.firstOrNull { (id, row) ->
            if (id == targetId || creditKey(row.title) != titleKey) return@firstOrNull false
            val first = row.artists.firstOrNull()
            val otherId = first?.id.orEmpty().ifBlank { row.artistId }
            if (lead.id.isNotBlank() && otherId.isNotBlank()) lead.id == otherId
            else creditKey(first?.title ?: row.artist) == name
        }?.key
    }

    fun check(album:String):String? {
        val ids=artists.map { it.id }.filter { it.isNotBlank() }
        return when {
            !validName(song,160) -> "Введите название до 160 символов"
            artists.size !in 1..8 -> "Укажите от одного до восьми исполнителей"
            artists.any { it.kind!=Kind.ARTIST || !validName(it.title,80) } -> "Проверьте имена исполнителей, до 80 символов каждое"
            artists.any { it.id.isNotEmpty() && !artistId.matches(it.id) } -> "ID исполнителя должен содержать от 1 до 10 цифр или быть пустым"
            ids.distinct().size!=ids.size || artists.distinctBy { it.id to it.title.lowercase() }.size!=artists.size -> "Исполнитель указан дважды"
            by.length>180 -> "Список исполнителей длиннее 180 символов"
            by.length+song.length>237 -> "Сократите название с исполнителями до 237 символов"
            disc !in 0..99 || position !in 0..999 -> "Проверьте номер диска и позицию трека"
            album=="0" && (disc>0 || position>0) -> "Номер диска и позицию можно задать только в альбоме"
            else -> null
        }
    }

    fun params(album:String,release:String,editing:Boolean=false):Map<String,String> {
        require(check(album)==null)
        val names=JSONArray()
        artists.forEach { names.put(JSONObject().put("id",it.id).put("name",it.title)) }
        return buildMap {
            put("artist",by)
            if(editing || artists.first().id.isNotBlank())put("artistId",artists.first().id)
            put("artists",names.toString())
            put("song",song)
            put("release",if(album=="0")"" else release.take(180))
            if(editing || disc>0)put("disc",disc.toString())
            if(editing || position>0)put("position",position.toString())
        }
    }

    companion object {
        val artistId=Regex("[1-9][0-9]{0,9}")
        private fun validName(value:String,limit:Int)=value.isNotBlank() && value.length<=limit &&
            value==value.trim() && value.none { it.isISOControl() || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' }
        fun read(row:JSONObject):List<Card> {
            val array=row.optJSONArray("artists") ?: return emptyList()
            require(array.length()<=8)
            return List(array.length()) { n ->
                val data=array.getJSONObject(n)
                val id=if(data.isNull("id"))"" else data.getString("id")
                val name=data.getString("name")
                require((id.isEmpty() || artistId.matches(id)) && validName(name,80))
                Card(Kind.ARTIST,id,name)
            }
        }
    }
}
