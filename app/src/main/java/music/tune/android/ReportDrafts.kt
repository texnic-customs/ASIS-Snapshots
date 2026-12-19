package music.tune.android

import androidx.lifecycle.ViewModel

/** Activity memory only. Do not copy comments to the saved-state bundle, preferences or logs. */
internal class ReportDrafts : ViewModel() {
    data class Entry(val moment: String, val reason: String, val note: String)
    private data class Edition(val id: String, val album: String?, val duration: Long)
    private var owner: String? = null
    private val drafts = LinkedHashMap<Edition, Entry>(12,.75f,true)
    private fun key(track: Track) = Edition(track.id,track.album?.id,track.duration)
    fun useAccount(uid: String?) {
        if (owner != uid) drafts.clear()
        owner = uid
    }
    fun get(uid:String?,track:Track) = if (uid==owner && uid!=null) drafts[key(track)] else null
    fun set(uid:String?,track:Track,entry:Entry?) {
        if (uid==null || owner!=uid) return
        val key=key(track)
        if (entry==null) drafts.remove(key)
        else drafts[key]=entry.copy(moment=entry.moment.take(7),note=entry.note.take(180))
        while(drafts.size>12) drafts.remove(drafts.keys.first())
    }
}
