package music.tune.android

import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ShuffleOrder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt

internal data class FadeWindow(val start: Long, val end: Long, val incomingStart: Long, val incomingEnd: Long,
                               val djGroup: Int? = null, val dj: Boolean = false,
                               val mixPlan: DjPlan? = null, val albumOverlap: AlbumOverlap? = null,
                               val join: Boolean = false, val effect: DjEffect = DjEffect.CLEAN,
                               val levels: DjLevelMatch? = null)

/** Service cues inform the automatic duration, never the offset of ordinary playback. */
internal fun ordinaryWindow(window: FadeWindow, durationMs: Long, nextMs: Long, seconds: Int): FadeWindow {
    val duration = durationMs.takeIf { it > 0 } ?: window.end
    val requested = if (seconds > 0) seconds * 1000L else window.end - window.start
    val length = minOf(requested, duration / 3, if (nextMs > 0) nextMs / 3 else Long.MAX_VALUE)
    return FadeWindow(duration - length, duration, 0, length)
}

// Unequal intro and outro lengths can put both tracks near full scale at
// once. Preserve their ratio and never amplify a quiet part of a transition.
internal fun quickDjSpan(a: Float?, b: Float?): Long =
    if (a != null && b != null && a in 60f..210f && abs(a-b) < .08f*a)
        (120_000f/a).roundToLong().coerceIn(600L,1450L) else 750L

internal fun crossfadeScale(outgoing: Float, incoming: Float) = 1f / maxOf(1f, outgoing + incoming)

/** Reclaim time spent buffering the new track. Neither fader should run out
 * while the new renderer is still preparing its first audible frame. */
internal fun djOverlap(playedMs: Long, elapsedMs: Long, spanMs: Long): Float {
    val wait = (elapsedMs - playedMs).coerceAtLeast(0L)
    return (playedMs.toFloat() / (spanMs - wait).coerceAtLeast(250L)).coerceIn(0f,1f)
}

private fun Double.toMillis(): Long = (this * 1000.0).roundToLong()

internal fun fadeWindow(current: Track, next: Track, duration: Long, setting: Int, mix: Boolean): FadeWindow? {
    if (setting == 0 || listOf(current.mediaType, next.mediaType, current.album?.releaseType, next.album?.releaseType)
            .any { it in setOf("podcast", "audiobook", "podcast_episode", "audiobook_chapter") }) return null
    val currentLength = (duration.takeIf { it > 0 } ?: current.duration) / 1000.0
    val extended = setting == DJ_AUTO_SECONDS || setting == 15
    val minLength = if (setting == DJ_AUTO_SECONDS) 4.0 else if (extended) 16.0 else 30.0
    if (currentLength < minLength) return null
    val nextLength = next.duration / 1000.0
    if (nextLength > 0.0 && nextLength < minLength) return null

    if (setting > 0) {
        val span = if (extended) minOf(setting.toDouble(), currentLength / 3.0,
            if (nextLength > 0) nextLength / 3.0 else 15.0) else setting.coerceIn(1, 12).toDouble()
        val outEnd = current.fade?.outStop?.takeIf {
            it >= currentLength * 0.5 && it <= currentLength && currentLength - it <= 15.0
        } ?: currentLength
        val rawInStart = (next.fade?.inStart ?: 0.0).coerceIn(0.0, 2.5)
        val inStart = if (rawInStart < 0.08 || (nextLength > 0.0 && rawInStart >= nextLength * 0.15)) 0.0 else rawInStart
        val outStart = maxOf(0.0, outEnd - span)
        if (outEnd - outStart < 0.3 || outStart < currentLength * 0.5) return null
        val inEnd = inStart + (outEnd - outStart)
        return FadeWindow(outStart.toMillis(), outEnd.toMillis(), inStart.toMillis(), inEnd.toMillis())
    }

    if (mix) {
        val marked = current.mixFade ?: current.fade
        val incoming = next.mixFade ?: next.fade
        if (marked != null) {
            val outEnd = marked.outStop.coerceIn(0.0, currentLength)
            val outStart = marked.outStart.coerceIn(0.0, outEnd)
            if (outEnd - outStart < 0.3 || outStart < currentLength * 0.5) return null
            val rawInStart = maxOf(0.0, incoming?.inStart ?: 0.0)
            val inStart = if (rawInStart < 0.08) 0.0 else rawInStart
            if (nextLength > 0.0 && inStart >= nextLength) return null
            val outSpan = outEnd - outStart
            val rawInSpan = incoming?.let { it.inStop - it.inStart }
            val inSpan = if (rawInSpan != null && rawInSpan >= 0.4) minOf(rawInSpan, maxOf(outSpan, 12.0)) else outSpan
            return FadeWindow(outStart.toMillis(), outEnd.toMillis(), inStart.toMillis(), (inStart + inSpan).toMillis())
        }
    }

    val marked = current.fade
    val incoming = next.fade
    val outEnd = if (marked != null && marked.outStop >= currentLength * 0.5) minOf(marked.outStop, currentLength) else currentLength
    val rawOut = if (marked != null) maxOf(0.0, outEnd - marked.outStart) else 4.0
    val baseOut = rawOut.coerceIn(0.4, 6.0)
    val rawInStart = (incoming?.inStart ?: 0.0).coerceIn(0.0, 2.5)
    val inStart = if (rawInStart < 0.08 || (nextLength > 0.0 && rawInStart >= nextLength * 0.15)) 0.0 else rawInStart
    val rawIn = incoming?.let { maxOf(0.0, it.inStop - it.inStart) }
    val outSpan: Double
    val inSpan: Double
    if (rawIn != null) {
        outSpan = minOf(baseOut, maxOf(rawIn + 1.2, 1.5))
        inSpan = rawIn.coerceIn(minOf(outSpan, 0.5), minOf(outSpan + 1.0, 6.0))
    } else {
        outSpan = minOf(baseOut, 4.0)
        inSpan = outSpan
    }
    val outStart = maxOf(0.0, outEnd - outSpan)
    if (outEnd - outStart < 0.3 || outStart < currentLength * 0.5) return null
    val inEnd = inStart + inSpan
    return FadeWindow(outStart.toMillis(), outEnd.toMillis(), inStart.toMillis(), inEnd.toMillis())
}

@OptIn(UnstableApi::class)
internal class PlaybackDeck(val player: ExoPlayer, val signals: DjBus)

@OptIn(UnstableApi::class)
internal class Crossfade(
    private var deck: PlaybackDeck,
    private val scope: CoroutineScope,
    private val create: () -> PlaybackDeck,
    private val promote: (PlaybackDeck, PlaybackDeck) -> Unit,
    private val setting: () -> Int,
    private val gain: (Track) -> Float,
    private val restoreGain: () -> Unit,
    private val currentTrackGain: () -> Float = { deck.player.volume },
    private val masterGain: () -> Float = { 1f },
    private val allowEarlyIntro: () -> Boolean = { false },
    private val manualEnabled: () -> Boolean = { false },
    private val manualCues: suspend (Track, Track, Long, DjLiveGrid) -> QuickDj = { a,b,pos,_ -> quickDjCues(a,b,pos,null,null) },
    private val manualFallback: (Int, Boolean) -> Unit = { _,_ -> },
    private val warm: suspend (MediaItem, Boolean?, Boolean, () -> Boolean) -> Unit = { _,_,_,_ -> },
    private val analyzeEdges: (Track, Track) -> Boolean = { _, _ -> false },
    private val sleepAtEnd: () -> Boolean = { false },
    private val refine: suspend (Track, Track, FadeWindow, Long?) -> FadeWindow? = { _, _, w, _ -> w },
    private val blended: (Track, Int) -> Unit = { _, _ -> },
) : Player.Listener {
    private val main get() = deck.player
    private var running: Job? = null
    private var released = false
    private var revision = 0L
    private var auxiliary: ExoPlayer? = null
    private var handingOff = false
    private var attempted: Pair<MediaItem, Int>? = null
    private var activeTarget: MediaItem? = null
    var mixing: Boolean = false
        private set
    var transitioning: Boolean = false
        private set

    private fun trackRhythm() {
        deck.signals.followBeats = manualEnabled() && setting() == DJ_AUTO_SECONDS
    }

    init {
        trackRhythm()
        main.addListener(this)
    }

    private var requestedIndex: Int? = null
    var manualTransition: Boolean = false
        private set

    var backwardTransition: Boolean = false
        private set

    // All controllers enter here. Keep the audible deck until the new PCM is ready.
    fun skip(backward: Boolean = false): Boolean {
        if (released || !main.isPlaying || !manualEnabled() || sleepAtEnd() ||
            main.repeatMode==Player.REPEAT_MODE_ONE) return false
        val from = main.currentMediaItem ?: return false
        val old = requestedIndex
        val origin = old ?: main.currentMediaItemIndex
        if (origin !in 0 until main.mediaItemCount) return false
        val timeline = main.currentTimeline
        val target = if (backward) timeline.getPreviousWindowIndex(origin,main.repeatMode,main.shuffleModeEnabled)
            else timeline.getNextWindowIndex(origin,main.repeatMode,main.shuffleModeEnabled)
        if (target !in 0 until main.mediaItemCount) return false
        if (target == main.currentMediaItemIndex) {
            if (old == null) return false
            cancel()
            return true
        }
        val current = QueueItems.track(from) ?: return false
        val to = QueueItems.track(main.getMediaItemAt(target)) ?: return false
        val duration = main.duration.takeIf { it > 0 } ?: current.duration
        if (current.id == to.id || duration-main.currentPosition<650L ||
            fadeWindow(current,to,duration,DJ_AUTO_SECONDS,false)==null) return false
        requestedIndex=target
        val request=++revision
        val last=running
        last?.cancel()
        scope.launch {
            last?.join()
            if (request!=revision || released) return@launch
            attempted=null
            if (running===last) running=null
            if (main.isPlaying && main.currentMediaItem==from) schedule(target,backward)
            if (running==null && request==revision) requestedIndex=null
        }
        return true
    }

    fun schedule(manualIndex: Int? = null, backward: Boolean = false) {
        val manual = manualIndex!=null
        if (!manual && requestedIndex!=null) return
        if (released || !main.isPlaying || (!manual && setting() == 0) || running != null || main.repeatMode == Player.REPEAT_MODE_ONE) return
        val from = main.currentMediaItem ?: return
        val nextIndex = manualIndex ?: main.nextMediaItemIndex.takeIf { it != C.INDEX_UNSET && it != main.currentMediaItemIndex } ?: return
        val to = main.getMediaItemAt(nextIndex)
        if (to.mediaId == from.mediaId || attempted == (from to nextIndex)) return
        val current = QueueItems.track(from) ?: return
        val next = QueueItems.track(to) ?: return
        val context = QueueItems.context(from)
        val mix = context.kind == "radio" && context.item?.split(',')?.any { it.startsWith("mix-") } == true
        val mode = if (manual) DJ_AUTO_SECONDS else setting()
        val duration = main.duration.takeIf { it > 0L } ?: current.duration
        val suggested = fadeWindow(current, next, duration, mode, mix) ?: return
        var window = if (mode == DJ_AUTO_SECONDS) suggested else ordinaryWindow(suggested, duration, next.duration, mode)
        val smartSkip = manual && setting() == DJ_AUTO_SECONDS
        if (manual) window=FadeWindow(main.currentPosition, duration, 0, 750L, dj=smartSkip)
        if (main.currentPosition > window.end - 500) return
        // Publish the job before the first callback on Dispatchers.Main.immediate.
        val task = scope.launch(start = CoroutineStart.LAZY) {
            val job = currentCoroutineContext()[Job]
            var reschedule = false
            var warmFrom: Job? = null
            var warmTo: Job? = null
            try {
                val quick = if (manual && !smartSkip) QuickDj(0L,750L,null,DjEffect.CLEAN) else if (manual) {
                    val cursor = main.currentPosition
                    withTimeoutOrNull(80L) { manualCues(current,next,cursor,deck.signals.live) }
                        ?: quickDjCues(current,next,cursor,null,null)
                } else null
                if (quick != null) {
                    window = window.copy(incomingStart=quick.entryMs, incomingEnd=quick.entryMs+quick.spanMs,
                        effect=quick.effect, mixPlan=quick.timing)
                }
                val analyze = !manual && analyzeEdges(current,next)
                val album = analyze && isDjAlbumPair(current, next, context, QueueItems.context(to),
                    !main.shuffleModeEnabled && nextIndex == main.currentMediaItemIndex + 1, mode)
                // Album analysis reuses the next item resolved by Media3's
                // 50-second buffer. Never ask it to open the next file early.
                val scanAt = if (album) duration - 48_000L else window.start - if (analyze) 32_000L else 12_000L
                fun prepare(item: MediaItem, head: Boolean?) = scope.launch(Dispatchers.IO) {
                    optional { warm(item, head, album) { isActive } }
                }
                // Move the existing intro scan earlier for manual DJ, once
                // the listener has settled on this song. Never open an album
                // neighbour early. Reuse this job for the automatic handoff.
                val earlyHead = analyze && !album && manualEnabled() && scanAt > 35_000L && allowEarlyIntro()
                val introAt = 18_000L
                while (isActive && stillOn(from, to, nextIndex) && main.currentPosition < scanAt) {
                    if (earlyHead && warmTo == null && main.currentPosition >= introAt && !sleepAtEnd())
                        warmTo = prepare(to,true)
                    val at = if (earlyHead && warmTo == null && main.currentPosition < introAt) introAt else scanAt
                    val waitMs = ((at - main.currentPosition) / main.playbackParameters.speed)
                        .toLong().coerceIn(60L, 1_000L)
                    delay(waitMs)
                }
                if (!stillOn(from, to, nextIndex) || sleepAtEnd()) return@launch
                if (analyze) {
                    val tail = prepare(from,false)
                    val head = warmTo ?: prepare(to,true)
                    warmFrom = tail
                    warmTo = head
                    // They are independent workers. Never hold the playback thread or
                    // wait past the time needed to prepare the second player.
                    val available = if (album) ((duration - main.currentPosition - 12_000L) /
                        main.playbackParameters.speed).toLong().coerceIn(0L, 15_500L)
                    else djScanWaitMs(window, main.currentPosition, main.playbackParameters.speed)
                    withTimeoutOrNull(available) { tail.join(); head.join() }
                    if (album) { tail.cancel(); head.cancel() }
                    if (!stillOn(from,to,nextIndex) || sleepAtEnd()) return@launch
                }
                if (!manual) window = refine(current, next, window, duration.takeIf { album }) ?: return@launch
                if (!stillOn(from, to, nextIndex) || sleepAtEnd() || main.currentPosition >= window.end - 300) return@launch
                if (window.join) {
                    // Same timeline, no duplicated bars. Pass a short, decorrelated
                    // tail to the incoming PCM without cutting either recording.
                    deck.signals.window = window
                    while (isActive && stillOn(from, to, nextIndex) && !sleepAtEnd()) delay(120)
                    return@launch
                }
                if (!manual) window = window.fitDjWindow(main.currentPosition, main.playbackParameters.speed) ?: return@launch
                window = window.withVariation(previousEffect)
                attempted = from to nextIndex
                val prepareAt = window.start - if (window.dj) 12_000 else 6_000
                while (isActive && stillOn(from, to, nextIndex) && main.currentPosition < prepareAt) {
                    val waitMs = ((prepareAt - main.currentPosition) / main.playbackParameters.speed)
                        .toLong().coerceIn(50L, 1_000L)
                    delay(waitMs)
                }
                if (!stillOn(from, to, nextIndex) || sleepAtEnd()) return@launch
                // Prepare the next item only. The original AudioTrack keeps
                // rendering the tail uninterrupted, even while metadata changes.
                val previous = deck
                val outgoing = previous.player
                val oldIndex = outgoing.currentMediaItemIndex
                val prepared = create()
                val incoming = prepared.player.also { auxiliary = it }
                incoming.volume = 0f
                incoming.playbackParameters = outgoing.playbackParameters
                incoming.repeatMode = outgoing.repeatMode
                incoming.shuffleModeEnabled = outgoing.shuffleModeEnabled
                val overlap = window.albumOverlap
                val effects = window.dj && overlap == null && window.effect != DjEffect.CLEAN
                if (effects) prepared.signals.window = window
                val items = List(outgoing.mediaItemCount) { outgoing.getMediaItemAt(it) }
                incoming.setMediaItems(items, nextIndex, window.incomingStart)
                if (outgoing.shuffleModeEnabled) {
                    val timeline = outgoing.currentTimeline
                    var cursor = timeline.getFirstWindowIndex(true)
                    val order = IntArray(items.size) {
                        val index = cursor
                        if (index !in items.indices) return@launch
                        cursor = timeline.getNextWindowIndex(index, Player.REPEAT_MODE_OFF, true)
                        index
                    }
                    incoming.setShuffleOrder(ShuffleOrder.DefaultShuffleOrder(order, System.nanoTime()))
                }
                incoming.prepare()
                val deadline = SystemClock.elapsedRealtime() + 2_500L
                while (isActive && stillOn(from, to, nextIndex) && !sleepAtEnd()) {
                    val position = outgoing.currentPosition
                    val remaining = window.end - position
                    val speed = outgoing.playbackParameters.speed
                    if (manual && (SystemClock.elapsedRealtime() >= deadline || incoming.playerError != null)) {
                        return@launch
                    }
                    if (incoming.playerError != null || remaining < maxOf(250L, (300 * speed).toLong())) return@launch
                    if (position >= window.start && incoming.playbackState == Player.STATE_READY &&
                        incoming.currentMediaItemIndex == nextIndex && readyForMix(remaining,
                            outgoing.totalBufferedDuration, incoming.bufferedPosition - incoming.currentPosition, speed)) break
                    delay(if (window.start - position > 200L) 40L else 10L)
                }
                if (overlap != null && !lockAlbumCue(from, to, nextIndex, incoming, window.start, overlap)) return@launch
                if (quick != null) {
                    val wait = quick.holdMs(outgoing.currentPosition, outgoing.playbackParameters.speed)
                    if (wait > 0 && window.end-outgoing.currentPosition > 750L) delay(wait)
                }
                if (!isActive || !stillOn(from, to, nextIndex) || sleepAtEnd() ||
                    items.size != outgoing.mediaItemCount || incoming.currentMediaItem != to) return@launch
                val outGain = currentTrackGain()
                val inGain = gain(next)
                val outBase = outgoing.currentPosition
                val timing = window.mixPlan
                val master = outgoing.playbackParameters
                // Leave a small guard before the old player's automatic advance.
                val available = window.end - outBase - (75 * master.speed).toLong()
                val runway = if (quick != null) minOf(available,(quick.spanMs * master.speed).toLong()) else available
                val fadeSpan = if (overlap != null) minOf(runway, 120L) else runway.coerceAtLeast(1L)
                if (fadeSpan <= 0L) return@launch
                val inBase = if (overlap != null) incoming.currentPosition else window.incomingStart
                val inSpan = if (overlap != null) fadeSpan else (window.incomingEnd - inBase).coerceAtLeast(300L)
                mixing = true
                activeTarget = to
                transitioning = true
                handingOff = true
                outgoing.removeListener(this@Crossfade)
                if (effects) {
                    previous.signals.incoming = false
                    previous.signals.window = if (manual) window.copy(start = outBase, end = outBase + fadeSpan) else window
                }
                deck = prepared
                trackRhythm()
                auxiliary = outgoing
                incoming.addListener(this@Crossfade)
                if (manual) requestedIndex=null
                manualTransition=manual
                backwardTransition=backward
                try { promote(previous, prepared) } finally {
                    manualTransition=false
                    backwardTransition=false
                }
                handingOff = false
                transitioning = false
                var nextAdjustment = 0L
                var lastRatio = 1f
                fun setRate(ratio: Float) {
                    if (abs(ratio - lastRatio) < .001f) return
                    outgoing.playbackParameters = PlaybackParameters(master.speed * ratio, master.pitch)
                    lastRatio = ratio
                }
                val fadeStart = SystemClock.elapsedRealtime()
                var lastProgress = 0f
                var lastOutPos = 0L
                var movedAt = fadeStart
                var completed = false
                while (isActive && main.currentMediaItem == to && main.playWhenReady &&
                    main.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE) {
                    if (main.playerError != null) break
                    val now = SystemClock.elapsedRealtime()
                    val outPos = (outgoing.currentPosition - outBase).coerceAtLeast(0L)
                    if (outPos > lastOutPos) {
                        movedAt = now
                        lastOutPos = outPos
                    }
                    val remaining = fadeSpan - outPos
                    val done = remaining <= 0L || outgoing.currentMediaItemIndex != oldIndex ||
                        djTailDrained(remaining, now - movedAt) || outgoing.playbackState == Player.STATE_ENDED ||
                        outgoing.playerError != null
                    val inPos = (main.currentPosition - inBase).coerceAtLeast(0L)
                    if (timing != null && !done && main.isPlaying && inPos >= nextAdjustment && inPos > 40L) {
                        val target = timing.rateAt(outgoing.currentPosition, main.currentPosition, lastProgress)
                        setRate(slewDjRate(lastRatio, target))
                        nextAdjustment = inPos + if (manual) 95L else if (inPos < 1_200L) 180L else 600L
                    }
                    val progress = if (done) 1f else mixProgress(inPos, remaining, inSpan,
                        lastRatio, lastProgress, main.isPlaying, window.dj)
                    lastProgress = progress
                    val balance = window.levels
                    val phase = djFaderPhase(if (window.effect == DjEffect.DROP) progress else
                        balance?.balance(progress) ?: progress, timing != null, window.effect)
                    val power = effects || balance != null
                    val outVolume = outGain * if (power) sqrt(easeOut(phase)) else easeOut(phase)
                    val inVolume = inGain * if (power) sqrt(easeIn(phase)) else easeIn(phase)
                    val scale = balance?.scale(outVolume,inVolume) ?: timing?.mixScale(outVolume, inVolume)
                        ?: crossfadeScale(outVolume, inVolume)
                    // Master is applied after summing/headroom calculations so both decks
                    // follow live adjustments immediately without pumping at low volume.
                    val scaled = scale * masterGain()
                    outgoing.volume = if (progress >= 1f) 0f else outVolume * scaled
                    main.volume = inVolume * scaled
                    if (progress >= 1f) {
                        completed = true
                        break
                    }
                    if (now - fadeStart > fadeSpan / master.speed + 3_000L) break
                    delay(if (fadeSpan < 1_000L) 10L else 20L)
                }
                reschedule = isActive && main.currentMediaItem == to && main.playWhenReady
                if (reschedule && completed && main.playerError == null && outgoing.playerError == null) {
                    if (window.dj) previousEffect = window.effect
                    window.djGroup?.let { blended(next, it) }
                }
            } finally {
                deck.signals.window = null
                warmFrom?.cancel()
                warmTo?.cancel()
                auxiliary?.volume = 0f
                auxiliary?.pause()
                auxiliary?.release()
                auxiliary = null
                val restore = mixing
                mixing = false
                handingOff = false
                transitioning = false
                activeTarget = null
                if (manual && isActive && requestedIndex == manualIndex) {
                    val advance = stillOn(from,to,nextIndex) && !sleepAtEnd()
                    requestedIndex = null
                    attempted = null
                    // Hand off a failed preroll once through the same command path
                    // as a plain skip. A pause, queue edit or newer request wins.
                    if (advance) manualFallback(nextIndex,backward)
                    reschedule = main.isPlaying
                }
                if (running === job) running = null
                if (restore) restoreGain()
                if (reschedule) scope.launch { schedule() }
            }
        }
        running = task
        if (!task.start() && running === task) running = null
    }

    private var previousEffect = DjEffect.CLEAN

    // Both players run through the duplicated passage. Only the muted deck
    // can change speed. If their clocks do not converge before the chosen
    // dip, leave the original queue untouched and let Media3 play through.
    private suspend fun lockAlbumCue(from: MediaItem, to: MediaItem, index: Int, incoming: ExoPlayer,
                                     start: Long, overlap: AlbumOverlap): Boolean {
        val master = main.playbackParameters
        var lastRatio = 1f
        val lock = AlbumClockLock(overlap.cueMs)
        incoming.play()
        while (stillOn(from, to, index) && !sleepAtEnd() && incoming.playerError == null &&
            incoming.currentMediaItemIndex == index) {
            val played = main.currentPosition - start
            if (played > overlap.cueMs + 24L) return false
            val error = played - incoming.currentPosition
            val playing = incoming.isPlaying && incoming.currentPosition > 0L
            if (playing) {
                val ratio = albumLockRate(error)
                if (abs(lastRatio - ratio) >= .008f) {
                    incoming.playbackParameters = PlaybackParameters(master.speed * ratio, master.pitch)
                    lastRatio = ratio
                }
            }
            if (lock.ready(played, error, playing && incoming.playbackParameters == master)) {
                return incoming.bufferedPosition - incoming.currentPosition > 500L
            }
            delay(10L)
        }
        return false
    }

    private fun easeOut(progress: Float): Float {
        val c = cos(PI * progress.coerceIn(0f, 1f) / 2.0)
        return (c * c).toFloat()
    }

    private fun easeIn(progress: Float): Float {
        val s = sin(PI * progress.coerceIn(0f, 1f) / 2.0)
        return (s * s).toFloat()
    }

    private fun stillOn(from: MediaItem, to: MediaItem, nextIndex: Int) =
        main.isPlaying && main.currentMediaItem == from && nextIndex == (requestedIndex ?: main.nextMediaItemIndex) &&
            nextIndex in 0 until main.mediaItemCount && main.getMediaItemAt(nextIndex) == to

    private fun cancel(reset: Boolean = true) {
        if (released) return
        requestedIndex = null
        if (reset) attempted = null
        val request = ++revision
        val previous = running
        previous?.cancel()
        scope.launch {
            previous?.join()
            if (request == revision && !released) {
                if (running === previous) running = null
                schedule()
            }
        }
    }

    override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) {
        if (handingOff && main.currentMediaItem == activeTarget) return
        if (mixing && main.currentMediaItem == activeTarget && reason != Player.DISCONTINUITY_REASON_SEEK) return
        cancel()
    }

    override fun onTimelineChanged(timeline: Timeline, reason: Int) {
        if (handingOff) return
        if (reason != Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) return
        if (mixing && main.currentMediaItem == activeTarget) return
        cancel()
    }

    override fun onEvents(player: Player, events: Player.Events) {
        if (events.size() == 1 && events.contains(Player.EVENT_VOLUME_CHANGED)) return
        if (!main.playWhenReady || main.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE) {
            auxiliary?.pause()
            if (mixing && !handingOff) { cancel(); return }
        }
        if (handingOff || (transitioning && main.playWhenReady)) return
        if (mixing) {
            val targetChanged = main.currentMediaItem != activeTarget
            val stopped = !main.playWhenReady
            val modeChanged = events.containsAny(
                Player.EVENT_REPEAT_MODE_CHANGED,
                Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED,
                Player.EVENT_PLAYBACK_PARAMETERS_CHANGED,
            )
            if (targetChanged || stopped || modeChanged) cancel()
            return
        }
        if (events.containsAny(
                Player.EVENT_MEDIA_ITEM_TRANSITION,
                Player.EVENT_REPEAT_MODE_CHANGED,
                Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED,
                Player.EVENT_PLAYBACK_PARAMETERS_CHANGED,
            )) {
            cancel()
        } else if (events.contains(Player.EVENT_IS_PLAYING_CHANGED)) {
            if (main.isPlaying) schedule() else {
                auxiliary?.pause()
                // A pause during pre-roll must not consume this handoff.
                cancel()
            }
        }
    }

    fun settingsChanged() {
        trackRhythm()
        cancel()
    }

    fun release() {
        released = true
        deck.signals.window = null
        main.removeListener(this)
        running?.cancel()
        running = null
        auxiliary?.release()
        auxiliary = null
        mixing = false
        handingOff = false
        transitioning = false
        activeTarget = null
    }
}
