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
                               val mixPlan: DjPlan? = null)

// Unequal intro and outro lengths can put both tracks near full scale at
// once. Preserve their ratio and never amplify a quiet part of a transition.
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
    val minLength = if (extended) 16.0 else 30.0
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
internal class Crossfade(
    private val main: ExoPlayer,
    private val scope: CoroutineScope,
    private val create: () -> ExoPlayer,
    private val setting: () -> Int,
    private val gain: (Track) -> Float,
    private val restoreGain: () -> Unit,
    private val warm: (MediaItem, Boolean?, () -> Boolean) -> Unit = { _,_,_ -> },
    private val analyzeEdges: (Track, Track) -> Boolean = { _, _ -> false },
    private val sleepAtEnd: () -> Boolean = { false },
    private val refine: suspend (Track, Track, FadeWindow) -> FadeWindow? = { _, _, w -> w },
    private val blended: (Track, Int) -> Unit = { _, _ -> },
    private val djBus: DjBus = DjBus(),
) : Player.Listener {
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

    init { main.addListener(this) }

    fun schedule() {
        if (released || !main.isPlaying || setting() == 0 || running != null || main.repeatMode == Player.REPEAT_MODE_ONE) return
        val from = main.currentMediaItem ?: return
        val nextIndex = main.nextMediaItemIndex.takeIf { it != C.INDEX_UNSET && it != main.currentMediaItemIndex } ?: return
        val to = main.getMediaItemAt(nextIndex)
        if (attempted == (from to nextIndex)) return
        val current = QueueItems.track(from) ?: return
        val next = QueueItems.track(to) ?: return
        val context = QueueItems.context(from)
        val mix = context.kind == "radio" && context.item?.split(',')?.any { it.startsWith("mix-") } == true
        var window = fadeWindow(current, next, main.duration, setting(), mix) ?: return
        if (main.currentPosition > window.end - 500) return
        // Publish the job before the first callback on Dispatchers.Main.immediate.
        val task = scope.launch(start = CoroutineStart.LAZY) {
            val job = currentCoroutineContext()[Job]
            var reschedule = false
            var warmFrom: Job? = null
            var warmTo: Job? = null
            try {
                val analyze = analyzeEdges(current,next)
                val scanAt = window.start - if (analyze) 32_000L else 12_000L
                while (isActive && stillOn(from, to, nextIndex) && main.currentPosition < scanAt) {
                    val waitMs = ((scanAt - main.currentPosition) / main.playbackParameters.speed)
                        .toLong().coerceIn(60L, 1_000L)
                    delay(waitMs)
                }
                if (!stillOn(from, to, nextIndex) || sleepAtEnd()) return@launch
                fun prepare(item: MediaItem, head: Boolean?) = scope.launch(Dispatchers.IO) {
                    optional { warm(item, head) { isActive } }
                }
                if (analyze) {
                    val tail = prepare(from,false)
                    val head = prepare(to,true)
                    warmFrom = tail
                    warmTo = head
                    // They are independent workers. Never hold the playback thread or
                    // wait past the time needed to prepare the second player.
                    val available = djScanWaitMs(window, main.currentPosition, main.playbackParameters.speed)
                    withTimeoutOrNull(available) { tail.join(); head.join() }
                    if (!stillOn(from,to,nextIndex) || sleepAtEnd()) return@launch
                }
                window = refine(current, next, window) ?: return@launch
                if (!stillOn(from, to, nextIndex) || sleepAtEnd() || main.currentPosition >= window.end - 300) return@launch
                window = window.fitDjWindow(main.currentPosition, main.playbackParameters.speed) ?: return@launch
                attempted = from to nextIndex
                if (!analyze) {
                    warmFrom = prepare(from,null)
                    warmTo = prepare(to,null)
                }
                val prepareAt = window.start - if (window.dj) 12_000 else 6_000
                while (isActive && stillOn(from, to, nextIndex) && main.currentPosition < prepareAt) {
                    val waitMs = ((prepareAt - main.currentPosition) / main.playbackParameters.speed)
                        .toLong().coerceIn(50L, 1_000L)
                    delay(waitMs)
                }
                if (!stillOn(from, to, nextIndex) || sleepAtEnd()) return@launch
                // Never wait for the speculative network lookup past the cue.
                if (window.dj) {
                    djBus.incomingArmed = false
                    djBus.window = window
                }
                val outgoing = create().also { auxiliary = it }
                outgoing.volume = 0f
                outgoing.playbackParameters = main.playbackParameters
                val preRollAt = (window.start - 2_500L).coerceAtLeast(main.currentPosition + 500L).coerceAtMost(window.end - 400L)
                // AudioTrack can report PLAYING well before its first frame moves.
                // Start the muted deck slightly earlier and measure real clock
                // motion before deciding which way to correct a clock offset.
                val startLead = if (window.dj) (115L * main.playbackParameters.speed).roundToLong() else 45L
                outgoing.setMediaItem(from, preRollAt)
                outgoing.prepare()
                while (isActive && stillOn(from, to, nextIndex) && !sleepAtEnd() && main.currentPosition < window.end - 300) {
                    if (outgoing.playerError != null) return@launch
                    if (outgoing.playbackState == Player.STATE_READY && main.currentPosition >= preRollAt - startLead) break
                    delay(if (preRollAt - main.currentPosition <= 250L) 15L else 40L)
                }
                if (!stillOn(from, to, nextIndex) || sleepAtEnd() ||
                    outgoing.playbackState != Player.STATE_READY || main.currentPosition >= window.end - 300) return@launch
                // A slow source may have missed the muted lead-in during preparation.
                // Allow one further adjustment before making either deck audible.
                if (window.dj && main.currentPosition > preRollAt + 250L) {
                    window = window.fitDjWindow(main.currentPosition, main.playbackParameters.speed) ?: return@launch
                    djBus.window = window
                }
                val outGain = main.volume
                outgoing.volume = 0f
                outgoing.play()
                val readyDeadline = SystemClock.elapsedRealtime() + 600L
                while (isActive && stillOn(from, to, nextIndex) && !sleepAtEnd() &&
                    (!outgoing.isPlaying || (window.dj && outgoing.currentPosition <= preRollAt)) &&
                    SystemClock.elapsedRealtime() < readyDeadline && main.currentPosition < window.start) {
                    if (outgoing.playerError != null || outgoing.playbackState == Player.STATE_ENDED) return@launch
                    delay(10)
                }
                while (isActive && stillOn(from, to, nextIndex) && !sleepAtEnd() && main.currentPosition < window.start) {
                    if (outgoing.playerError != null || outgoing.playbackState == Player.STATE_ENDED) return@launch
                    val drift = main.currentPosition - outgoing.currentPosition
                    if (abs(drift) > 350L && window.start - main.currentPosition > 750L) {
                        outgoing.playbackParameters = main.playbackParameters
                        outgoing.seekTo((main.currentPosition + 120L).coerceAtMost(window.end - 350L))
                        delay(180L)
                    } else if (abs(drift) > 9L && window.start - main.currentPosition > 120L) {
                        val maxChange = if (window.dj && window.start - main.currentPosition < 1200L) .12f else .065f
                        val factor = 1f + (drift / 480f).coerceIn(-maxChange, maxChange)
                        val target = main.playbackParameters.speed * factor
                        if (abs(target - outgoing.playbackParameters.speed) > .005f)
                            outgoing.playbackParameters = PlaybackParameters(target, main.playbackParameters.pitch)
                        delay(90L)
                    } else {
                        if (outgoing.playbackParameters != main.playbackParameters) {
                            outgoing.playbackParameters = main.playbackParameters
                        }
                        delay(if (window.start - main.currentPosition <= 150L) 15L else 25L)
                    }
                }
                outgoing.playbackParameters = main.playbackParameters
                if (!stillOn(from, to, nextIndex) || sleepAtEnd() || !outgoing.isPlaying ||
                    main.currentPosition >= window.end - 300) return@launch
                // Never replace an audible source with a late, unsynchronised
                // copy. If the network fell behind, let the original finish.
                if (!readyForHandoff(main.currentPosition, outgoing.currentPosition,
                        outgoing.totalBufferedDuration, window.end)) return@launch
                mixing = true
                activeTarget = to
                transitioning = true
                for (step in 1..8) {
                    if (!outgoing.isPlaying || outgoing.playerError != null) return@launch
                    val frac = easeIn(step / 8f)
                    outgoing.volume = outGain * frac
                    main.volume = outGain * (1f - frac)
                    if (step < 8) delay(6L)
                }
                if (!stillOn(from, to, nextIndex) || sleepAtEnd()) return@launch
                val outBase = outgoing.currentPosition.coerceIn(window.start, window.end - 250L)
                val timing = window.mixPlan
                val master = main.playbackParameters
                var nextAdjustment = 0L
                var lastRatio = 1f
                fun setRate(ratio: Float) {
                    if (abs(ratio - lastRatio) < .001f) return
                    outgoing.playbackParameters = PlaybackParameters(master.speed * ratio, master.pitch)
                    lastRatio = ratio
                }
                if (timing != null) setRate(slewDjRate(lastRatio, timing.speed))
                val fadeStart = SystemClock.elapsedRealtime()
                val fadeSpan = (window.end - outBase).coerceAtLeast(300L)
                val inSpan = (window.incomingEnd - window.incomingStart).coerceAtLeast(300L)
                if (window.dj) djBus.incomingArmed = true
                handingOff = true
                if (window.incomingStart > 0) main.seekTo(nextIndex, window.incomingStart) else main.seekToNextMediaItem()
                transitioning = false
                handingOff = false
                var outDone = false
                var inDone = false
                var inStartedAt: Long? = null
                var inGain = 1f
                var lastProgress = 0f
                var lastOutPos = 0L
                var movedAt = fadeStart
                while (isActive && main.currentMediaItem == to && main.playWhenReady) {
                    if (main.playerError != null) break
                    val elapsed = ((SystemClock.elapsedRealtime() - fadeStart) * main.playbackParameters.speed).toLong().coerceAtLeast(0L)
                    val outPos = if (outgoing.currentPosition >= outBase) outgoing.currentPosition - outBase else elapsed
                    val sourceElapsed = if (timing != null) outPos else maxOf(outPos, elapsed)
                    if (outPos > lastOutPos) {
                        movedAt = SystemClock.elapsedRealtime()
                        lastOutPos = outPos
                    }
                    val drained = timing != null && djTailDrained(fadeSpan - outPos, SystemClock.elapsedRealtime() - movedAt)
                    val outPart = if (outDone || drained || outgoing.playbackState == Player.STATE_ENDED || outgoing.playerError != null) 1f
                    else (sourceElapsed.toFloat() / fadeSpan).coerceIn(0f, 1f)
                    if (!outDone && outPart >= 1f) {
                        outDone = true
                        outgoing.volume = 0f
                        outgoing.pause()
                    }
                    if (inStartedAt == null && (main.isPlaying || main.currentPosition > window.incomingStart + 25L)) {
                        // Wait for the incoming source before choosing its R128 gain.
                        inGain = gain(next)
                        inStartedAt = SystemClock.elapsedRealtime()
                    }
                    val inPos = inStartedAt?.let { started ->
                        val inElapsed = ((SystemClock.elapsedRealtime() - started) * main.playbackParameters.speed).toLong().coerceAtLeast(0L)
                        val mediaMs = (main.currentPosition - window.incomingStart).coerceAtLeast(0L)
                        if (window.dj) mediaMs else maxOf(mediaMs, inElapsed)
                    } ?: 0L
                    if (timing != null && !outDone && main.isPlaying && inPos >= nextAdjustment && inPos > 200L) {
                        val target = timing.rateAt(outgoing.currentPosition, main.currentPosition, outPart)
                        setRate(slewDjRate(lastRatio, target))
                        nextAdjustment = inPos + 600L
                    }
                    val inPart = when {
                        inDone || outDone && window.dj -> 1f
                        window.dj -> djProgress(inPos, (fadeSpan - sourceElapsed).coerceAtLeast(0),
                            lastRatio, lastProgress, main.isPlaying)
                        else -> (inPos.toFloat() / inSpan).coerceIn(0f, 1f)
                    }
                    lastProgress = inPart
                    val phase = if (timing == null) inPart else inPart * inPart * (3f - 2f * inPart)
                    val outVolume = if (outDone) 0f else outGain * if (window.dj) sqrt(easeOut(phase)) else easeOut(outPart)
                    val inVolume = inGain * if (window.dj) sqrt(easeIn(phase)) else easeIn(inPart)
                    val scale = if (timing == null) crossfadeScale(outVolume, inVolume)
                        else timing.mixScale(outVolume, inVolume)
                    if (!outDone) outgoing.volume = outVolume * scale
                    main.volume = inVolume * scale
                    if (inPart >= 1f) inDone = true
                    if (outDone && inDone) break
                    if (elapsed > maxOf(fadeSpan, inSpan) + 3_000L) break
                    delay(20)
                }
                reschedule = isActive && main.currentMediaItem == to && main.playWhenReady
                if (reschedule && outDone && inDone && main.playerError == null && outgoing.playerError == null) {
                    window.djGroup?.let { blended(next, it) }
                }
            } finally {
                if (djBus.window === window) djBus.window = null
                warmFrom?.cancel()
                warmTo?.cancel()
                auxiliary?.release()
                auxiliary = null
                val restore = mixing
                mixing = false
                handingOff = false
                transitioning = false
                activeTarget = null
                if (running === job) running = null
                if (restore) restoreGain()
                if (reschedule) scope.launch { schedule() }
            }
        }
        running = task
        if (!task.start() && running === task) running = null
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
        main.isPlaying && main.currentMediaItem == from && nextIndex == main.nextMediaItemIndex &&
            nextIndex in 0 until main.mediaItemCount && main.getMediaItemAt(nextIndex) == to

    private fun cancel(reset: Boolean = true) {
        if (released) return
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
        // Only the synchronous seek to the incoming item belongs to the mixer.
        // A user seek during the short gain handoff also invalidates the plan.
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
        if (events.contains(Player.EVENT_PLAY_WHEN_READY_CHANGED) && !main.playWhenReady) auxiliary?.pause()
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

    fun settingsChanged() = cancel()

    fun release() {
        released = true
        djBus.window = null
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
