package music.tune.android

import android.net.Uri
import java.util.concurrent.Semaphore
import kotlin.math.abs
import kotlin.math.log10

internal data class DjEdge(
    val profile: AudioProfile?, val trimMs: Long, val activeRatio: Float,
    val rmsDb: Float, val durationMs: Long,
)

// One frame spans 25 ms. Require sustained music rather than one click in the silence.
internal fun measureDjEdge(rms: FloatArray, head: Boolean, durationMs: Long, profile: AudioProfile?): DjEdge? {
    if (rms.size < 80) return null
    val threshold = maxOf(.0025f, (rms.maxOrNull() ?: 0f) * .024f)
    val span = rms.indices.firstOrNull { offset ->
        offset + 8 <= rms.size && (offset until offset + 8).count { j ->
            rms[if (head) j else rms.lastIndex-j] >= threshold
        } >= 6
    } ?: return DjEdge(null, 0, 0f, -100f, durationMs)
    var active = 0
    var energy = 0.0
    val size = minOf(rms.size - span, 600)
    repeat(size) { i ->
        val value = rms[if (head) span + i else rms.lastIndex - span - i]
        if (value >= threshold) active++
        energy += value * value
    }
    return DjEdge(profile, ((span - 2) * 25L).coerceAtLeast(0L), active / 600f,
        (10 * log10(maxOf(1e-10,energy/size))).toFloat(), durationMs)
}

private data class EdgeKey(val uid: String, val id: String, val edition: String, val head: Boolean)
private val cache = LinkedHashMap<EdgeKey, DjEdge>(96,.75f,true)
private val decoders = Semaphore(2)

private fun MusicStore.edgeKey(uid: String, id: String, head: Boolean): EdgeKey? {
    val recording = files.playingLyricsRecording(uid,id) ?: return null
    return EdgeKey(uid,id,recording.key,head)
}

internal fun MusicStore.djEdge(id: String, head: Boolean): DjEdge? {
    val key = edgeKey(profile.value?.uid ?: return null,id,head) ?: return null
    return synchronized(cache) { cache[key] }
}

internal fun MusicStore.scanDjEdge(uid: String, track: Track, uri: Uri, head: Boolean, keep: () -> Boolean) {
    val key = edgeKey(uid,track.id,head) ?: return
    if (uri.scheme != "file" && (uri.scheme != "https" || offline)) return
    if (synchronized(cache) { key in cache } || !decoders.tryAcquire()) return
    try {
        val deadline = System.nanoTime() + 10_000_000_000L
        fun valid() = keep() && System.nanoTime() < deadline && profile.value?.uid == uid &&
            (uri.scheme == "file" || !offline)
        if (!valid()) return
        val edge = audioProfiles.decodePcmAndAnalyze(uri, head, track.duration, ::valid) ?: return
        if (!valid() || key != edgeKey(uid,track.id,head)) return
        synchronized(cache) {
            cache[key] = edge
            while (cache.size > 96) cache.remove(cache.keys.first())
        }
    } finally { decoders.release() }
}

/** No IO for song bytes during ranking. Missing evidence is neutral. */
internal fun MusicStore.djCompatibility(a: Track, b: Track): Double? {
    val tail = djEdge(a.id,false)
    val head = djEdge(b.id,true)
    return djMatch(a,b,tail?.profile ?: audioProfiles.get(a.id),head?.profile ?: audioProfiles.get(b.id))
}

internal fun djMatch(a: Track, b: Track, left: AudioProfile?, right: AudioProfile?): Double? {
    var sum = 0.0
    var weight = 0.0
    fun add(value: Double, scale: Double) {
        if (value.isFinite()) { sum += value.coerceIn(0.0,1.0)*scale; weight += scale }
    }
    tempoDistance(left?.tempo?.takeIf { left.pulse >= .15f } ?: a.waveBpm,
        right?.tempo?.takeIf { right.pulse >= .15f } ?: b.waveBpm)?.let { add(1 - it / .21, 3.0) }
    val e1 = left?.energy ?: a.waveEnergy
    val e2 = right?.energy ?: b.waveEnergy
    if (e1 != null && e2 != null) add(1 - abs(e1-e2)/.55,2.0)
    if (a.loudness != null && b.loudness != null) add(1 - abs(a.loudness-b.loudness)/10.0,1.0)
    if (left != null && right != null) {
        add(1 - abs(left.bass-right.bass)/.6,1.0)
        left.timbreSimilarity(right)?.let { add((1+it)/2.0,1.0) }
        if (left.vocal != null && right.vocal != null) add(1.0 - left.vocal * right.vocal,1.0)
    }
    return if (weight == 0.0) null else sum / weight
}

internal fun djCues(base: FadeWindow, tail: DjEdge?, head: DjEdge?): FadeWindow? {
    if (listOfNotNull(tail,head).any { it.activeRatio < .14f }) return null
    val end = tail?.let { it.durationMs - it.trimMs } ?: base.end
    val start = head?.trimMs ?: base.incomingStart
    var span = minOf(base.end-base.start, end/3, ((head?.durationMs ?: 180_000L)-start)/3)
    if (listOfNotNull(tail,head).any { it.activeRatio < .6f }) span = minOf(span,5_000L)
    if (tail != null && head != null && abs(tail.rmsDb-head.rmsDb) > 10f) span = minOf(span,8_000L)
    if (span < 1_000L) return null
    return base.copy(start=end-span,end=end,incomingStart=start,incomingEnd=start+span)
}
