package music.tune.android

import androidx.media3.common.Player
import org.json.JSONArray
import org.json.JSONObject

/** Only public catalogue ids cross the link. Neither URLs nor account or local audio data are accepted. */
internal data class QueueHandoff(val ids:List<String>,val index:Int,val ms:Long,val playing:Boolean) {
    val current get()=ids[index]
    fun pack()=JSONObject().put("ids",JSONArray(ids)).put("index",index).put("ms",ms).put("playing",playing)
    data class Ready(val tracks:List<Track>,val index:Int) {
        fun start(p:Player, at:Long, run:Boolean) {
            val current=tracks[index]
            p.shuffleModeEnabled=false
            p.repeatMode=Player.REPEAT_MODE_OFF
            p.setMediaItems(tracks.map{QueueItems.make(it,PlayContext(name="С другого устройства"))},index,
                at.coerceIn(0L,(current.duration-1).coerceAtLeast(0L)))
            p.prepare()
            p.playWhenReady=run
        }
    }
    suspend fun resolve(store:MusicStore):Ready {
        val lookup=store.online {tracks(ids.distinct())}.filter{it.publicLink()!=null && store.canPlay(it)}.associateBy{it.id}
        return selected(lookup)
    }
    fun selected(found:Map<String,Track>):Ready {
        if(current !in found) throw MusicError("Трек недоступен",404)
        return Ready(ids.mapNotNull(found::get),ids.take(index).count(found::containsKey))
    }
    companion object {
        const val LIMIT=300
        fun parse(v:JSONObject?):QueueHandoff? = runCatching {
            val o=requireNotNull(v)
            val a=o.getJSONArray("ids")
            require(a.length() in 1..LIMIT)
            val ids=List(a.length()){i->
                (a.get(i) as String).also{ require(it.matches(Regex("[1-9][0-9]{0,9}")) && !AlternateVersions.isSyntheticTrackId(it)) }
            }
            val index=o.getInt("index")
            val pos=o.getLong("ms")
            require(index in ids.indices && pos in 0..604800000L)
            QueueHandoff(ids,index,pos,o.getBoolean("playing"))
        }.getOrNull()
        fun snapshot(p:Player):QueueHandoff? {
            val i=p.currentMediaItemIndex
            if(i !in 0 until p.mediaItemCount || QueueItems.track(p.currentMediaItem)?.publicLink()==null)return null
            val start=(i-50).coerceAtLeast(0).coerceAtMost((p.mediaItemCount-LIMIT).coerceAtLeast(0))
            val portion=(start until minOf(start+LIMIT,p.mediaItemCount)).map {
                QueueItems.track(p.getMediaItemAt(it))?.takeIf{t->t.publicLink()!=null}?.id
            }
            return QueueHandoff(portion.filterNotNull(),portion.take(i-start).count{it!=null},
                p.currentPosition.coerceAtLeast(0),p.playWhenReady&&p.playbackState!=Player.STATE_ENDED)
        }
    }
}
