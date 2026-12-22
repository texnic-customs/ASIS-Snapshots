package music.tune.android

import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Dialog
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.SystemClock
import android.text.Layout
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.animation.PathInterpolator
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.media3.common.Player
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import androidx.core.animation.doOnEnd
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.Insets
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.abs

private const val READING_IDLE_MS = 5_000L

// All inputs are measured pixels. Only the two-column player supplies a seek position.
internal fun lyricFocusY(viewportHeight: Int, viewportTop: Int, surfaceHeight: Int, seekY: Int?): Int {
    if (viewportHeight <= 0) return 0
    if (seekY == null || surfaceHeight <= 0) return viewportHeight / 2
    val middle = surfaceHeight / 2
    // Large accessibility fonts and split windows can push the controls far from the middle.
    val anchor = if (abs(seekY - middle) <= surfaceHeight / 20) seekY else middle
    val guard = viewportHeight / 3
    return (anchor - viewportTop).coerceIn(guard, viewportHeight - guard)
}

internal fun lyricScrollTarget(top: Int, bottom: Int, viewportHeight: Int, contentHeight: Int,
                              focusY: Int = viewportHeight / 2): Int =
    (top + (bottom - top) / 2 - focusY)
        .coerceIn(0, (contentHeight - viewportHeight).coerceAtLeast(0))

internal class PlayerPanel(
    private val activity: MainActivity, startWithLyrics: Boolean, val geometry: PlayerGeometry,
    val sceneOpen: Boolean = false,
    private val simple: Boolean = false
) {
    private val ui = TuneUi(activity)
    private val margin = ui.dp(geometry.inset)
    private val subdued = 0xcaffffff.toInt()
    private val carMode = geometry.car
    private val carTop = if (carMode && !simple) CarDisplay.mode(activity.store.preferences) else CarDisplay.COVER
    private val backgroundOnly = carTop == CarDisplay.BACKGROUND
    private val lyricsBeforeScene = startWithLyrics
    val returnToLyrics get() = if (sceneOpen) lyricsBeforeScene else lyricsVisible
    private var restoreLyrics = !simple && !sceneOpen && (startWithLyrics || carTop == CarDisplay.LYRICS)
    private var quickScene: SqQuickView? = null
    private val stage = object : FrameLayout(activity) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            // The stage never grows to the full length of the lyrics.
            val preferred = when {
                sceneOpen -> if (geometry.widthDp >= 480) 120 else 238
                !carMode -> 128
                geometry.widthDp < 480 -> 106
                else -> 86
            }
            val h = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY) heightMeasureSpec
                else MeasureSpec.makeMeasureSpec(ui.dp(preferred), MeasureSpec.EXACTLY)
            super.onMeasure(widthMeasureSpec, h)
        }
    }
    val lyricsVisible get() = showingLyrics || restoreLyrics
    private val store = activity.store
    private val player get() = activity.controller
    private val pc get() = activity.displayedPc
    private fun seekDisplayed(position: Long) {
        val remote = pc
        if (remote != null) {
            if (remote.trackId == currentId) activity.pcCommand("seek", position.coerceIn(0L, remote.duration))
        } else player?.seekTo(position)
    }
    private fun previousDisplayed() {
        if (pc != null) activity.pcCommand("previous") else activity.previous()
    }
    private fun nextDisplayed() = activity.skipDisplayed(true)
    private val source = ui.line("", 14, bold = true).apply { gravity = Gravity.CENTER }
    private val sourceKind = ui.line("", 10, subdued, bold = true).apply {
        gravity = Gravity.CENTER
        letterSpacing = .13f
    }
    private val title = TrackTitle(ui, geometry.typeSize, onDark = true).apply {
        label.apply {
            typeface = ui.display
            letterSpacing = -.018f
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.MARQUEE
            marqueeRepeatLimit = 2
            isSelected = true
        }
        isFocusable = true
        pressFeedback(.97f)
        setOnClickListener { activity.displayedTrack()?.let(activity::openTrackAlbum) }
    }
    private val artistLink = PlayerArtistLink(ui, geometry, subdued, activity::openTrackArtist)
    private var topTone = Palette.lifted
    private var toneAnimator: ValueAnimator? = null
    private val backdrop = SmoothGradientDrawable(Palette.lifted, 0xff0d0d0d.toInt())
    private val art = CoverTrackPager(ui, geometry.inset, geometry.liftArtwork) { tone ->
        animateTone(ColorUtils.blendARGB(tone, 0xff0e0e0f.toInt(), .25f))
    }
    private val lyricBody = ui.column()
    private val lyricScroll = LyricsScroll().apply {
        clipChildren = true
        clipToPadding = true
        isVerticalScrollBarEnabled = false
        isVerticalFadingEdgeEnabled = true
        isNestedScrollingEnabled = true
        overScrollMode = View.OVER_SCROLL_NEVER
        addView(lyricBody, ViewGroup.LayoutParams(-1, -2))
    }
    private val lyricStatus = FrameLayout(activity)
    private val lyricPane = FrameLayout(activity).apply {
        clipChildren = true
        clipToPadding = true
        visibility = View.GONE
        alpha = 0f
        addView(lyricScroll, FrameLayout.LayoutParams(-1, -1))
        addView(lyricStatus, FrameLayout.LayoutParams(-1, -1))
    }
    private val elapsed = ui.text("0:00", 12, subdued).apply { fontFeatureSettings = "tnum" }
    private var showRemaining = store.preferences.getBoolean("playerRemainingTime", false)
    private val duration = ui.text("0:00", 12, subdued).apply {
        fontFeatureSettings = "tnum"
        setPadding(ui.dp(6), ui.dp(2), 0, ui.dp(2))
        setOnClickListener {
            showRemaining = !showRemaining
            store.preferences.edit().putBoolean("playerRemainingTime", showRemaining).apply()
            progress()
        }
    }
    private val seek = PlayerSeekBar(ui)
    private val bufferRing = BufferRingView(activity)
    private val toggle = ui.icon(Symbol.PLAY, "Воспроизвести", CoverSwatch.ink(AppAccents.current.fill), activity::toggle).apply {
        background = ui.touch(AppAccents.current.fill, 40)
        decorateForWinter(store.preferences)
        iconSize = if (geometry.compact) 30 else 34
        pressFeedback(.91f)
    }
    private val shuffle = ui.icon(Symbol.SHUFFLE, "Перемешать") { if (pc != null) activity.pcCommand("shuffle") else player?.let { it.shuffleModeEnabled = !it.shuffleModeEnabled } }
    private val repeat = ui.icon(Symbol.REPEAT, "Повтор") {
        if (pc != null) activity.pcCommand("repeat") else player?.let { it.repeatMode = (it.repeatMode + 1) % 3 }
    }
    private val like = ui.icon(Symbol.HEART, "Мне нравится") { if (pc != null) activity.pcCommand("like") else activity.displayedTrack()?.let { activity.rate(it) } }.apply { iconSize = 28 }
    private val dislike = ui.icon(Symbol.THUMB_DOWN, "Не нравится") { if (pc != null) activity.pcCommand("dislike") else activity.displayedTrack()?.let { activity.rate(it, true) } }
    private val lyricButton = IconView(activity, Symbol.LYRICS, Palette.text).apply { iconSize = 19 }
    private val lyricLabel = ui.line("Текст", 13, bold = true)
    private val lyricSwitch = ui.row().apply {
        gravity = Gravity.CENTER
        isFocusable = true
        contentDescription = "Текст песни"
        background = ui.touch(0x18ffffff, 9)
        pressFeedback(.92f)
        setOnClickListener { toggleLyrics() }
        addView(lyricButton, LinearLayout.LayoutParams(ui.dp(20), ui.dp(20)))
        if ((!carMode || geometry.widthDp >= 526) && geometry.controlsWidth >= 276 && resources.configuration.fontScale < 1.3f) {
            addView(lyricLabel, LinearLayout.LayoutParams(-2, -2).apply { marginStart = ui.dp(4) })
        }
    }
    private val download = ui.icon(Symbol.DOWNLOAD_CIRCLE, "Скачать трек", click = ::toggleDownload).apply { iconSize = 21 }
    private val downloadRing = ProgressRingView(activity, 0x38ffffff, Palette.accent).apply { visibility = View.GONE }
    private val downloadSlot = FrameLayout(activity).apply {
        addView(download, FrameLayout.LayoutParams(-1, -1))
        addView(downloadRing, FrameLayout.LayoutParams(ui.dp(22), ui.dp(22), Gravity.CENTER))
    }
    private val statusRow = ui.row().apply {
        gravity = Gravity.CENTER
    }
    private var lastStatusSignature: String? = null
    private var nextFormatCheck = 0L
    private val soundButton = ui.icon(Symbol.SETTINGS, "Настройки звука", click = ::showSound)
    private val sleepButton = ui.icon(Symbol.MOON, "Таймер сна", click = ::sleepTimer)
    private var dragging = false
    private var dialog: Dialog? = null
    private var lyricJob: Job? = null
    private var sharedJob: Job? = null
    private var previewFor: Pair<String, String>? = null
    private var previewBase: Long? = null
    private var sharedVersion = 0L
    private var reviewBar: View? = null
    private var syncMenu: (() -> Unit)? = null
    private var syncDialog: Dialog? = null
    private var showingLyrics = false
    private var lyricMotion: AnimatorSet? = null
    private var scrollAnimator: ValueAnimator? = null
    private var scrollTargetY = -1
    private var lyrics: List<LyricsLine> = emptyList()
    private var lyricRows: List<TextView> = emptyList()
    private var timedLyrics = false
    val followingWords get() = showingLyrics && listening && (pc?.playing ?: (player?.isPlaying == true))
    private var lyricBinding: LyricsRecording? = null
    private var lyricEdition: Triple<String?,String?,Long>? = null
    private var lyricOffline = false
    private var lyricMediaLength = 0L
    private var rhythm: RhythmLyrics? = null
    private var phrases: List<IntRange>? = null
    private var activePhrase = IntRange.EMPTY
    private var phraseFade: ValueAnimator? = null
    private var fadingRows = emptySet<Int>()
    private var rhythmShift = 0L
    private var rhythmBpm = 0
    private var rhythmBeatAt: Long? = null
    private var rhythmLabel: TextView? = null
    @Volatile private var activeLine = -1
    private var wordJob: Job? = null
    private var listening = false
    private var lastAnchor = -1
    private var lastAnchorEnd = -1
    private var recenterLyrics = false
    private var sideFocusY: Int? = null
    private val lyricFocus: Int
        get() = if (reading) lyricScroll.height / 2
            else sideFocusY?.coerceIn(0, lyricScroll.height) ?: lyricScroll.height / 2
    private var queueAdapter: BaseAdapter? = null
    private var currentId: String? = null

    private fun setSidePanelHidden(hidden: Boolean) {
        if (!geometry.supportsSidePanel || !view.isAttachedToWindow) return
        // Closing the lyrics pane returns to the cover. Reopening it while
        // reading lyrics in single-pane mode moves the text back to the right.
        if (hidden && showingLyrics) toggleLyrics()
        store.preferences.edit().putBoolean(PlayerGeometry.SIDE_HIDDEN, hidden).apply()
        activity.adaptOpenPlayer()
    }

    private val toolbarActions = ui.row().apply {
        if (geometry.supportsSidePanel && !geometry.sidePanel) {
            addView(ui.row().apply {
                gravity = Gravity.CENTER
                contentDescription = "Показать панель «Далее» и «Текст»"
                tooltipText = contentDescription
                isFocusable = true
                pressFeedback(.95f)
                background = ui.touch(0x18ffffff, 10)
                setPadding(ui.dp(12), 0, ui.dp(12), 0)
                addView(IconView(activity, Symbol.QUEUE, Color.WHITE).apply {
                    iconSize = 18
                }, LinearLayout.LayoutParams(ui.dp(20), ui.dp(20)))
                if (geometry.widthDp >= 540 * resources.configuration.fontScale) addView(ui.line("Далее / Текст", 13, Color.WHITE, bold = true).apply {
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = ui.dp(7) })
                setOnClickListener { setSidePanelHidden(false) }
            }, LinearLayout.LayoutParams(-2, ui.dp(44)).apply { gravity = Gravity.CENTER_VERTICAL })
        }
        if (carMode && geometry.widthDp >= 526) addView(sleepButton)
        if (carMode && geometry.widthDp < 526) addView(soundButton)
        if (!carMode || geometry.widthDp >= 450) addView(ui.icon(Symbol.SHARE, "Отправить трек") {
            activity.displayedTrack()?.let(activity::shareTrack)
        }.apply { iconSize = 21 })
        addView(ui.icon(Symbol.MORE, "Ещё") { showTrackActions() })
    }

    private val outputLabel = if (simple) null else PlayerOutputLabel(activity, ui, sourceKind)
    private val heading = ui.column().apply {
        setDefaultFocusHighlightEnabled(false)
        gravity = Gravity.CENTER
        addView(sourceKind)
        addView(source, LinearLayout.LayoutParams(-2, -2).apply { topMargin = ui.dp(2) })
        outputLabel?.let { addView(it.line, LinearLayout.LayoutParams(-2, -2).apply { topMargin = ui.dp(2) }) }
        pressFeedback(.97f)
        setOnClickListener { if (pc != null) activity.pcRemotePanel() else activity.waveSettings() }
        isClickable = false
    }

    private val down = ui.icon(Symbol.DOWN, "Свернуть плеер") {
        if (!exitReading()) activity.closePlayer(animate = true)
    }
    private val toolbar = object : FrameLayout(activity) {

        init {
            val inset = (margin - ui.dp(8)).coerceAtLeast(0)
            setPadding(inset, 0, inset, 0)
            addView(down, LayoutParams(ui.dp(48), ui.dp(48), Gravity.START or Gravity.CENTER_VERTICAL))
            if (carMode && geometry.widthDp >= 526) addView(ui.row().apply {
                addView(shuffle)
                addView(repeat)
            }, LayoutParams(-2, -2, Gravity.START or Gravity.CENTER_VERTICAL).apply { marginStart = ui.dp(48) })
            addView(heading, LayoutParams(-2, -2, Gravity.CENTER))
            addView(toolbarActions, LayoutParams(-2, -2, Gravity.END or Gravity.CENTER_VERTICAL))
        }
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            val room = PlayerGeometry.centeredTitleWidth(measuredWidth - paddingLeft - paddingRight,
                down.measuredWidth, toolbarActions.measuredWidth)
            val width = if (heading.isClickable) minOf(room, ui.dp(168)) else room
            heading.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(measuredHeight, MeasureSpec.EXACTLY))
        }
    }

    private val side = if (geometry.sidePanel) {
        FoldSidePanel(activity, ui, lyricPane, ::toggleLyrics, ::showQueue) { if (!exitReading()) setSidePanelHidden(true) }
    } else null

    // A single viewport scrolls only for very large accessibility fonts or a
    // tiny split window. Normal-height screens allocate all surplus to art.
    private lateinit var transport: View
    private val layout = ScrollView(activity).apply {
        isVerticalScrollBarEnabled = false
        isFillViewport = true
        overScrollMode = View.OVER_SCROLL_NEVER
        val horizontal = geometry.sideBySide
        val body = (if (horizontal) ui.row() else ui.column()).apply {
            gravity = Gravity.CENTER
            clipChildren = false
            clipToPadding = false
        }
        val lyricInset = if (geometry.sidePanel) ui.dp(16) else margin
        lyricPane.setPadding(lyricInset, ui.dp(8), lyricInset, ui.dp(8))
        if (carMode) {
            lyricPane.setBackgroundColor(0x39000000)
            art.visibility = if (backgroundOnly) View.INVISIBLE else View.VISIBLE
        }
        stage.addView(art, FrameLayout.LayoutParams(-1, -1))
        if (side == null) stage.addView(lyricPane, FrameLayout.LayoutParams(-1, -1))
        body.addView(stage, if (horizontal) LinearLayout.LayoutParams(0, -1, 1f) else LinearLayout.LayoutParams(-1, 0, 1f))

        if (carMode) body.addView(carControls(), ui.full()) else {
            val controls = ui.column().apply {
                clipChildren = false
                setPadding(margin, 0, margin, ui.dp(if (geometry.short) 4 else if(geometry.tallPhone) 22 else 16))
            }
            val compact = geometry.compact
            val short = geometry.short
            controls.addView(ui.row().apply {
                addView(ui.column().apply {
                    addView(title, ui.full())
                    addView(artistLink, ui.full())
                }, ui.weight())
                val ratingWidth = if (geometry.controlsWidth < 332) 42 else 48
                addView(dislike.apply { iconSize = 20 }, LinearLayout.LayoutParams(ui.dp(ratingWidth), ui.dp(48)))
                addView(like, LinearLayout.LayoutParams(ui.dp(ratingWidth), ui.dp(48)))
            }, ui.full())
            if (!short) controls.addView(ui.space(8))
            controls.addView(seek, ui.full(if (short) 28 else 36))
            controls.addView(FrameLayout(activity).apply {
                addView(elapsed, FrameLayout.LayoutParams(-2, -2, Gravity.START or Gravity.CENTER_VERTICAL))
                addView(statusRow, FrameLayout.LayoutParams(-2, ui.dp(20), Gravity.CENTER).apply {
                    leftMargin = ui.dp(46)
                    rightMargin = ui.dp(46)
                })
                addView(duration, FrameLayout.LayoutParams(-2, -2, Gravity.END or Gravity.CENTER_VERTICAL))
            }, ui.full(22))
            controls.addView(ui.space(if (short) 2 else if(geometry.tallPhone) 14 else 10))
            val play = geometry.playDiameter
            val wheel = play + 12
            controls.addView(ui.row().apply {
                clipChildren = false
                fun action(icon: IconView, size: Int) {
                    icon.iconSize = size
                    addView(icon, LinearLayout.LayoutParams(0, ui.dp(54), 1f))
                }
                action(shuffle, 21)
                action(skip(Symbol.PREVIOUS, "Предыдущий", -5_000, ::previousDisplayed), if (compact) 32 else 36)
                addView(FrameLayout(activity).apply {
                    clipChildren = false
                    addView(bufferRing, FrameLayout.LayoutParams(-1, -1))
                    addView(toggle, FrameLayout.LayoutParams(ui.dp(play), ui.dp(play), Gravity.CENTER))
                }, LinearLayout.LayoutParams(ui.dp(wheel), ui.dp(wheel)))
                action(skip(Symbol.NEXT, "Следующий", 5_000, ::nextDisplayed), if (compact) 32 else 36)
                action(repeat, 21)
            }, ui.full(wheel))
            controls.addView(ui.space(if (short) 4 else if (geometry.tallPhone) 22 else 16))
            controls.addView(ui.row().apply {
                addView(lyricSwitch, LinearLayout.LayoutParams(0, ui.dp(42), if (lyricLabel.parent != null) 1.6f else 1f))
                listOf<View>(soundButton, sleepButton, downloadSlot, ui.icon(Symbol.QUEUE, "Очередь", click = ::showQueue)).forEach { item ->
                    (item as? IconView)?.iconSize = 21
                    addView(item, LinearLayout.LayoutParams(0, ui.dp(48), 1f))
                }
            }, ui.full(48))
            body.addView(controls, if (!horizontal && geometry.supportsSidePanel && !geometry.sidePanel)
                LinearLayout.LayoutParams(ui.dp(560), -2)
                else if (!horizontal) ui.full()
                else if (geometry.widthDp < 572) LinearLayout.LayoutParams(ui.dp(geometry.controlsWidth), -2)
                else LinearLayout.LayoutParams(0, -2, 1f))
        }
        transport = body.getChildAt(1)
        addView(body, ViewGroup.LayoutParams(-1, -2))
    }

    private fun carControls() = ui.column().apply {
        val roomy = geometry.heightDp >= 462
        val wide = geometry.widthDp >= 526
        val lowScene = sceneOpen && geometry.heightDp < 420 && geometry.widthDp >= 480
        val diameter = if (roomy) 76 else if (lowScene) 54 else 60
        val wheel = diameter + 10
        val touch = if (roomy) 64 else if (lowScene) 48 else 50
        clipChildren = false
        setPadding(margin, 0, margin, ui.dp(if (roomy) 10 else 4))
        addView(ui.row().apply {
            addView(ui.column().apply {
                addView(title, ui.full())
                addView(artistLink, ui.full())
            }, ui.weight())
            if (wide) addView(statusRow, LinearLayout.LayoutParams(-2, ui.dp(32)).apply {
                marginEnd = ui.dp(12)
            })
            addView(dislike.apply { iconSize = 25 }, LinearLayout.LayoutParams(ui.dp(touch), ui.dp(touch)))
            addView(like.apply { iconSize = 31 }, LinearLayout.LayoutParams(ui.dp(touch), ui.dp(touch)).apply {
                marginStart = ui.dp(if (wide) 32 else 14)
            })
        }, ui.full())
        if (!wide) addView(statusRow, ui.full())
        addView(ui.row().apply {
            elapsed.textSize = 14f
            duration.textSize = 14f
            addView(elapsed)
            addView(seek, LinearLayout.LayoutParams(0, -1, 1f))
            addView(duration)
        }, ui.full(if (roomy) 54 else if (lowScene) 36 else 42))
        addView(ui.row().apply {
            clipChildren = false
            fun key(button: View, size: Int = 25, weight: Float = 1f) {
                (button as? IconView)?.iconSize = size
                addView(button, LinearLayout.LayoutParams(0, ui.dp(touch), weight))
            }
            key(lyricSwitch, weight = if (wide) 1.4f else 1f)
            if (wide) key(soundButton)
            key(skip(Symbol.PREVIOUS, "Предыдущий", -5_000, ::previousDisplayed), 39, 1.3f)
            addView(FrameLayout(activity).apply {
                clipChildren = false
                addView(bufferRing, FrameLayout.LayoutParams(-1, -1))
                addView(toggle, FrameLayout.LayoutParams(ui.dp(diameter), ui.dp(diameter), Gravity.CENTER))
            }, LinearLayout.LayoutParams(ui.dp(wheel), ui.dp(wheel)))
            key(skip(Symbol.NEXT, "Следующий", 5_000, ::nextDisplayed), 39, 1.3f)
            if (wide) key(downloadSlot)
            key(ui.icon(Symbol.QUEUE, "Очередь", click = ::showQueue), weight = if (wide) 1.4f else 1f)
        }, ui.full(wheel))
    }

    private fun showScene() {
        if (sceneOpen || !view.isAttachedToWindow || store.localRole() == null) return
        activity.setPlayerLayout(this, tune = true)
    }

    fun attachScene() {
        if (!sceneOpen || quickScene != null) return
        art.visibility = View.INVISIBLE
        lyricPane.visibility = View.GONE
        val panel = SqQuickView(activity) { hideScene() }
        quickScene = panel
        stage.addView(panel, FrameLayout.LayoutParams(-1, -1).apply {
            val padding = ui.dp(if (geometry.widthDp >= 480) 16 else 8)
            setMargins(padding, ui.dp(4), padding, ui.dp(8))
        })
    }

    fun hideScene(): Boolean {
        if (!sceneOpen) return false
        activity.setPlayerLayout(this, tune = false)
        return true
    }

    private val profileTabs = ui.row().apply { visibility = View.GONE }
    private fun updateProfiles(device: SqDevice?) {
        profileTabs.removeAllViews()
        val route=device ?: if (sceneOpen) store.sqDevice() else null
        profileTabs.visibility=if (route!=null && !route.pure) View.VISIBLE else View.GONE
        if (route==null || route.pure) return
        route.bank.slots.forEachIndexed { index, p ->
            val selected = index==route.bank.active
            profileTabs.addView(ui.line(p.name,12,if(selected) Palette.accent else Palette.muted,true).apply {
                gravity=Gravity.CENTER
                background=ui.touch(if(selected) AppAccents.tint(0x24) else 0x22ffffff,16)
                contentDescription="SQ · " + p.name
                setOnClickListener {
                    if (selected) activity.showHqAudio()
                    else if(store.saveSqBank(route,route.bank.copy(active=index))) {
                        lastStatusSignature = null
                        updateProfiles(store.sqDevice())
                    }
                }
            },ui.weight().apply { height=ui.dp(32); if(index>0) marginStart=ui.dp(5) })
        }
    }

    private val container = ui.row().apply {
        clipChildren = false
        clipToPadding = false
        addView(ui.column().apply {
            if (!sceneOpen || geometry.heightDp >= 420 || geometry.widthDp < 480) addView(toolbar, ui.full(48))
            addView(profileTabs,ui.full(40).apply { marginStart=ui.dp(8);marginEnd=ui.dp(8) })
            addView(layout, LinearLayout.LayoutParams(-1, 0, 1f))
        }, LinearLayout.LayoutParams(0, -1, 1f))
        side?.let { addView(it.root, LinearLayout.LayoutParams(0, -1, 1f)) }
    }

    val view: FrameLayout = PlayerSurface().apply {
        if (simple) setBackgroundColor(0xff121217.toInt()) else background = backdrop
        isClickable = true
        if (!simple && AsisThemes.selected(store.preferences) != AsisThemes.STANDARD) {
            addView(MusicBackdrop(activity, store.preferences).apply {
                bottomSpace = ui.dp(if (geometry.short) 80 else 128)
            }, FrameLayout.LayoutParams(-1, -1))
        }
        addView(container, FrameLayout.LayoutParams(-1, -1))
    }

    fun applyInsets(bars: Insets) {
        container.setPadding(bars.left, ui.dp(if (geometry.short) 0 else 6) + bars.top, bars.right, bars.bottom)
    }

    private fun animateTone(target: Int) {
        if (simple || AsisThemes.selected(store.preferences) != AsisThemes.STANDARD) return
        if (topTone == target) return
        toneAnimator?.cancel()
        if (!ValueAnimator.areAnimatorsEnabled() || !view.isAttachedToWindow) {
            topTone = target
            backdrop.setColors(target, 0xff0d0d0d.toInt())
            return
        }
        val start = topTone
        toneAnimator = ValueAnimator.ofArgb(start, target).apply {
            duration = 400
            addUpdateListener {
                topTone = it.animatedValue as Int
                backdrop.setColors(topTone, 0xff0d0d0d.toInt())
            }
            start()
        }
    }

    init {
        lyricBody.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            // Insets and centring padding can settle a layout pass after a resize.
            if (rhythm != null && bottom - top != oldBottom - oldTop) {
                lastAnchor = -1
                lyricScroll.post(::progress)
            }
        }
        lyricScroll.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            // Resizing a Fold pane can reflow the lyrics without changing the viewport height.
            if (bottom - top != oldBottom - oldTop || right - left != oldRight - oldLeft) {
                lyricScroll.setFadingEdgeLength((lyricScroll.height * .16f).toInt())
                if (lyricRows.isNotEmpty()) {
                    padLyrics()
                    phrases = null
                    lastAnchor = -1
                    lyricScroll.post(::progress)
                }
            }
        }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(bar: SeekBar) {
                dragging = true
                seek.emphasize(true)
            }
            override fun onStopTrackingTouch(bar: SeekBar) {
                val length = pc?.duration ?: player?.duration ?: 0
                if (length > 0) seekDisplayed(length * bar.progress / 1000)
                dragging = false
                seek.emphasize(false)
            }
            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                bar.invalidate()
                if (!fromUser) return
                val length = pc?.duration ?: player?.duration ?: 0
                if (length > 0) {
                    val position = length * progress / 1000
                    elapsed.text = timeLabel(position)
                    if (showRemaining) {
                        duration.text = "-${timeLabel((length - position).coerceAtLeast(0))}"
                    }
                    if (!dragging) seekDisplayed(position)
                }
            }
        })
    }

    fun refreshOutput() { outputLabel?.update(pc, force = true) }

    fun retintCoverControls(finished: Boolean) {
        if (finished && heading.isClickable && store.waveTitleOutline) heading.background = ui.waveTitleButton(3)
        val fill = AppAccents.current.fill
        if (finished) toggle.background = ui.touch(fill, 40)
        else (toggle.background as? android.graphics.drawable.GradientDrawable)?.setColor(fill)
        val ink = CoverSwatch.ink(fill)
        if (toggle.tint != ink) {
            toggle.tint = ink
            toggle.invalidate()
        }
        if (like.symbol == Symbol.HEART_FILLED) {
            like.tint = Palette.accent
            like.invalidate()
        }
        if (showingLyrics) {
            if (finished) lyricSwitch.background = ui.touch(Palette.accent, 9)
            else (lyricSwitch.background as? android.graphics.drawable.GradientDrawable)?.setColor(Palette.accent)
        }
        seek.invalidate()
    }

    fun update() {
        val track = activity.displayedTrack() ?: return
        val player = player ?: return
        val changedTrack = currentId != track.id
        if (changedTrack || (showingLyrics && (lyricOffline != store.offline ||
                lyricEdition != Triple(store.profile.value?.uid, track.album?.id, track.duration)))) {
            currentId = track.id
            if (showingLyrics) loadLyrics(track)
            else if (restoreLyrics) {
                restoreLyrics = false
                toggleLyrics()
            }
        }
        val remote = pc
        val context = QueueItems.context(player.currentMediaItem)
        sourceKind.text = if (remote != null) "СЕЙЧАС ИГРАЕТ" else when (context.kind) {
            "radio" -> "РЕКОМЕНДАЦИИ"
            "album" -> if (track.isPodcastEpisode) "ПОДКАСТ" else "АЛЬБОМ"
            "playlist" -> "ПЛЕЙЛИСТ"
            "artist" -> "ИСПОЛНИТЕЛЬ"
            else -> "СЕЙЧАС ИГРАЕТ"
        }
        val shortcut = remote != null || context.homeStation().settingsShortcut
        source.text = if (remote != null) "На компьютере" else if (shortcut) HOME_LABEL else context.name
        source.visibility = if (source.text.isBlank()) View.GONE else View.VISIBLE
        outputLabel?.update(remote)
        val outlined = shortcut && store.waveTitleOutline
        if (heading.isClickable != shortcut || (heading.background != null) != outlined) {
            heading.isClickable = shortcut
            heading.isFocusable = shortcut
            heading.tooltipText = if (remote != null) "Пульт компьютера" else if (shortcut) "Настроить Мою волну" else null
            heading.background = if (outlined) ui.waveTitleButton(3) else null
            heading.setPadding(0, 0, 0, 0)
            heading.requestLayout()
        }
        title.bind(track)
        val album = track.album?.takeIf { it.id.isNotBlank() }
        title.isClickable = album != null
        title.isFocusable = title.isClickable
        title.tooltipText = album?.let { "Открыть альбом «${it.title}»" }
        artistLink.bind(track)
        if (!simple && changedTrack && view.isShown && ValueAnimator.areAnimatorsEnabled()) {
            title.animate().cancel()
            title.translationY = ui.dp(6).toFloat()
            title.alpha = .45f
            title.animate().alpha(1f).translationY(0f).setDuration(210).setInterpolator(DecelerateInterpolator()).start()
        }
        fun neighbor(index: Int) = if (index in 0 until player.mediaItemCount && index != player.currentMediaItemIndex)
            QueueItems.track(player.getMediaItemAt(index)) else null
        val playing = remote?.playing ?: (player.isPlaying || player.playWhenReady && player.playbackState == Player.STATE_BUFFERING)
        bufferRing.buffering = remote == null && player.playWhenReady && player.playbackState == Player.STATE_BUFFERING
        if (simple) art.bind(null, track, null, false)
        else if (remote == null) art.bind(neighbor(player.previousMediaItemIndex), track, neighbor(player.nextMediaItemIndex), playing)
        else art.bind(null, track, remote.upcoming.firstOrNull(), playing)
        like.visibility = if (remote?.canLike == false) View.INVISIBLE else View.VISIBLE
        dislike.visibility = if (remote?.canLike == false || remote?.supportsSelection == false) View.INVISIBLE else View.VISIBLE
        sleepButton.visibility = if (remote == null) View.VISIBLE else View.INVISIBLE
        downloadSlot.visibility = if (remote == null) View.VISIBLE else View.INVISIBLE
        statusRow.visibility = if (remote == null) View.VISIBLE else View.GONE
        activity.setIcon(toggle, if (playing) Symbol.PAUSE else Symbol.PLAY, if (playing) "Пауза" else "Воспроизвести", CoverSwatch.ink(AppAccents.current.fill))
        val liked = remote?.liked ?: (track.id in store.likes.value)
        activity.setIcon(like, if (liked) Symbol.HEART_FILLED else Symbol.HEART,
            if (liked) "Убрать из «Мне нравится»" else "Мне нравится", if (liked) Palette.accent else Palette.text)
        val disliked = remote?.disliked ?: (track.id in store.dislikes.value)
        activity.setIcon(dislike, if (disliked) Symbol.THUMB_DOWN_FILLED else Symbol.THUMB_DOWN,
            if (disliked) "Снять дизлайк" else "Не нравится", if (disliked) Palette.accent else Palette.text)
        val shuffled = remote?.shuffle ?: player.shuffleModeEnabled
        repeat.isEnabled = remote?.supportsSelection != false
        repeat.alpha = if (repeat.isEnabled) 1f else .35f
        shuffle.isEnabled = remote?.supportsSelection ?: (context.wave == null)
        shuffle.alpha = if (shuffle.isEnabled) 1f else .35f
        activity.setIcon(shuffle, Symbol.SHUFFLE, if (shuffled) "Выключить перемешивание" else "Перемешать",
            if (shuffled) Palette.accent else Palette.muted)
        val mode = remote?.repeat ?: player.repeatMode
        activity.setIcon(repeat, if (mode == Player.REPEAT_MODE_ONE) Symbol.REPEAT_ONE else Symbol.REPEAT,
            when (mode) { Player.REPEAT_MODE_ONE -> "Повтор трека"; Player.REPEAT_MODE_ALL -> "Повтор очереди"; else -> "Повтор выключен" },
            if (mode == Player.REPEAT_MODE_OFF) Palette.muted else Palette.accent)
        updateDownload()
        updateSoundButton()
        updateSleepButton()
        updateStatusIcons()
        queueAdapter?.notifyDataSetChanged()
        if (remote == null) side?.update(player) else side?.updateRemote(remote)
        progress()
    }

    fun updateDownload() {
        if (pc != null) return
        val track = activity.displayedTrack() ?: return
        val saved = store.files.has(track)
        val loading = store.files.status.value[track.id]
        val percent = loading?.percent
        if (!saved && percent != null) {
            download.visibility = View.INVISIBLE
            download.isEnabled = false
            downloadRing.visibility = View.VISIBLE
            downloadRing.progress = percent / 100f
            downloadSlot.contentDescription = "Скачивается: $percent%"
            downloadSlot.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        } else {
            downloadRing.visibility = View.GONE
            download.visibility = View.VISIBLE
            download.isEnabled = true
            downloadSlot.contentDescription = null
            downloadSlot.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
            activity.setIcon(download, if (saved) Symbol.CHECK_CIRCLE else Symbol.DOWNLOAD_CIRCLE,
                if (saved) "Удалить загрузку" else "Скачать трек",
                if (saved) Palette.accent else Palette.text)
        }
    }

    fun updateSleepButton() {
        if (pc != null) return
        val active = store.sleepTimer.value.active
        activity.setIcon(sleepButton, Symbol.MOON,
            if (active) "Таймер сна включён" else "Таймер сна",
            if (active) Palette.accent else 0xd9ffffff.toInt())
        sleepButton.background = if (active) ui.touch(0x24ffffff, 22) else ui.touch()
        updateStatusIcons()
    }

    private fun updateStatusIcons() {
        if (pc != null) return
        val track = activity.displayedTrack() ?: return
        val uid = store.profile.value?.uid
        val isCatalog = uid != null && store.allowsCatalog(uid, track.id) && store.versions.isCatalogTrack(track.id)
        val isFck = uid != null && !isCatalog && store.allowsAlternate(uid, track.id) && store.versions.hasFckAudio(track.id)
        val hasLocal = store.personal.hasBundled(track.id) || store.files.hasReplacement(track)
        val hasUncensor = isFck || isCatalog || (!store.versions.hasCatalogLoaded() && track.alternate) || hasLocal
        val uncensored = store.files.playingReplacement(track.id) && player?.playbackState == Player.STATE_READY
        val canSwitch = track.originalAvailable != false && !track.unavailable
        val soundActive = soundIsAdjusted(store.preferences)
        val speed = store.preferences.getFloat("speed", 1f).coerceIn(.5f, 2f)
        val speedChanged = abs(speed - 1f) > 0.001f
        val sleep = store.sleepTimer.value
        val sleepMinutes = SleepTimer.remaining(sleep, SystemClock.elapsedRealtime())?.let { (it + 59_999L) / 60_000L }
        val report = store.files.formatReport(track.id, player)
        val details = report?.label
        val cap = activity.trafficLabel(track.id)
        val sq = SqRouteDisplay.value
        val sig = "$sq:${track.id}:$hasUncensor:$uncensored:$canSwitch:$hasLocal:$soundActive:$speed:$sleepMinutes:${sleep.afterTrack}:$details:$cap"
        if (sig == lastStatusSignature) return
        lastStatusSignature = sig

        updateProfiles(sq)
        statusRow.removeAllViews()
        if (details != null || cap != null) {
            val short = cap ?: (details.orEmpty().substringBefore(" · ").take(14) + if (details?.endsWith("по данным сервиса") == true) "*" else "")
            val color = if (short == "FLAC") Palette.accent else subdued
            val explanation = report?.evidence.orEmpty()
            statusRow.addView(ui.line(short, 10, color, bold = true).apply {
                gravity = Gravity.CENTER
                setPadding(ui.dp(7),0,ui.dp(7),0)
                background = ui.touch(ColorUtils.setAlphaComponent(color, 35), 10)
                contentDescription = "Формат записи. ${details.orEmpty()} $explanation ${cap.orEmpty()}"
                isFocusable = true
                setOnClickListener { activity.showRecordingDetails(track) }
            }, LinearLayout.LayoutParams(-2, ui.dp(20)))
        }
        if (sq != null && sq.effective().active) {
            val active = sq.enabled && !sq.pure
            val color = if (active) Palette.accent else subdued
            statusRow.addView(ui.line(sq.label(), 10, color, bold = true).apply {
                setPadding(ui.dp(6),0,ui.dp(6),0)
                background = ui.touch(ColorUtils.setAlphaComponent(color, 35), 10)
                gravity = Gravity.CENTER
                contentDescription = listOfNotNull("Сцена SQ", sq.name, sq.label(),
                    sq.scene?.takeIf { it.hasLevels }?.levelsText()).joinToString(" · ")
                setOnClickListener { activity.editDelay() }
            }, LinearLayout.LayoutParams(-2, ui.dp(20)).apply { marginStart = ui.dp(3) })
        }
        if (!hasUncensor && !soundActive && !sleep.active) return

        val accentBg = ColorUtils.setAlphaComponent(Palette.accent, 46)
        val dimBg = 0x1fffffff
        val dimTint = 0xa6ffffff.toInt()
        fun addPill(symbol: Symbol, text: String?, active: Boolean, enabled: Boolean = true, label: String, click: () -> Unit) {
            val tint = if (active) Palette.accent else dimTint
            val pill = ui.row().apply {
                gravity = Gravity.CENTER
                setPadding(ui.dp(7), 0, ui.dp(7), 0)
                background = if (enabled) ui.touch(if (active) accentBg else dimBg, 10)
                else ui.shape(if (active) accentBg else dimBg, 10)
                contentDescription = label
                isEnabled = enabled
                isFocusable = enabled
                if (enabled) pressFeedback(.92f)
                addView(IconView(activity, symbol, tint).apply { iconSize = 11 },
                    LinearLayout.LayoutParams(ui.dp(12), ui.dp(12)))
                if (!text.isNullOrEmpty()) {
                    addView(ui.line(text, 10, tint, bold = true).apply {
                        fontFeatureSettings = "tnum"
                    }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = ui.dp(3) })
                }
                if (enabled) setOnClickListener { click() }
            }
            statusRow.addView(pill, LinearLayout.LayoutParams(-2, ui.dp(20)).apply {
                if (statusRow.childCount > 0) marginStart = ui.dp(6)
            })
        }

        if (hasUncensor) {
            val labelText = when {
                !uncensored -> "Версия Яндекса"
                isCatalog -> "Каталог Tune"
                else -> "Версия без цензуры"
            }
            addPill(
                if (uncensored) Symbol.UNLOCK else Symbol.LOCK,
                null,
                active = uncensored,
                enabled = canSwitch || hasLocal,
                label = labelText,
            ) {
                if (hasLocal) {
                    activity.chooseVersion(track)
                } else {
                    store.files.selectVersion(track, if (uncensored) "original" else "alternate")
                    activity.reloadVersion(track.id)
                    updateStatusIcons()
                }
            }
        }
        if (soundActive) {
            val speedLabel = if (speedChanged) {
                NumberFormat.getNumberInstance(Locale.forLanguageTag("ru")).apply {
                    maximumFractionDigits = 2
                }.format(speed) + "×"
            } else null
            addPill(Symbol.SETTINGS, speedLabel, active = true,
                label = "Настройки звука", click = ::showSound)
        }
        if (sleep.active) {
            val sleepLabel = if (sleepMinutes != null) "$sleepMinutes мин" else "До конца"
            addPill(Symbol.MOON, sleepLabel, active = true,
                label = "Таймер сна. $sleepLabel", click = ::sleepTimer)
        }
    }

    fun progress() {
        val player = player ?: return
        val remote = pc
        outputLabel?.update(remote)
        val clockPosition = remote?.estimatedPosition(SystemClock.elapsedRealtime()) ?: player.currentPosition
        val running = remote?.playing ?: player.isPlaying
        val speed = if (remote != null) 1f else player.playbackParameters.speed
        val length = remote?.duration ?: player.duration.takeIf { it > 0 } ?: activity.displayedTrack()?.duration ?: 0
        val currentPos = clockPosition.coerceIn(0, length.coerceAtLeast(0))
        val total = if (showRemaining && length > 0) "-${timeLabel((length - currentPos).coerceAtLeast(0))}" else timeLabel(length)
        if (!dragging && duration.text != total) duration.text = total
        seek.isEnabled = length > 0 && (remote != null || player.isCurrentMediaItemSeekable)
        seek.setPlaying(length > 0 && running)
        if (!dragging) {
            val position = timeLabel(clockPosition)
            if (elapsed.text != position) elapsed.text = position
            seek.progress = if (length > 0) (clockPosition * 1000 / length).toInt().coerceIn(0, 1000) else 0
            val buffered = if (remote != null) 0 else if (length > 0) (player.bufferedPosition * 1000 / length).toInt().coerceIn(0, 1000) else 0
            if (seek.secondaryProgress != buffered) {
                seek.secondaryProgress = buffered
                seek.invalidate()
            }
        }
        val clock = SystemClock.elapsedRealtime()
        if (clock >= nextFormatCheck) {
            nextFormatCheck = clock + 800L
            updateStatusIcons()
        }
        if (!showingLyrics) return
        val id = currentId ?: return
        val uid = store.profile.value?.uid ?: return
        val binding = store.files.playingLyricsRecording(uid, id)
        val actualLength = remote?.duration ?: player.duration
        if ((binding != null && lyricBinding != binding) ||
            (actualLength > 0 && (lyricMediaLength == 0L || lyricsDurationChanged(actualLength, lyricMediaLength)))) {
            activity.displayedTrack()?.takeIf { it.id == id }?.let(::loadLyrics)
            return
        }
        if (!timedLyrics) return
        val now = clockPosition - rhythmShift
        rhythm?.let { plan ->
            if (remote == null && rhythmBpm == 0 && running) {
                val bpm = BeatClock.bpm()
                val ago = BeatClock.lastBeatAgoMs()
                if (bpm in 65..180 && ago != null) {
                    // Lock one grid per song so small BPM variations cannot make words jump.
                    rhythmBpm = bpm
                    rhythmBeatAt = clockPosition - (ago * speed).toLong()
                    lyrics = plan.timeline(bpm, rhythmBeatAt, includeWords = false)
                    updateRhythmLabel()
                }
            }
        }
        val rawIndex = lyrics.lineAt(now)
        val index = if (running && rhythm == null)
            lyrics.visualLine(now, rawIndex, speed) else rawIndex
        rhythm?.let { plan ->
            // Recognition, seeking and long presses always use the precise source row.
            activeLine = index
            followPhrase(plan, if (listening) plan.liveLine(lyrics, index, now, running) else index)
            return
        }
        if (index != activeLine) {
            lyricRows.getOrNull(activeLine)?.let { highlight(it, false) }
            activeLine = index
            lyricRows.getOrNull(index)?.let { highlight(it, true) }
        }
        val anchor = index.coerceAtLeast(0)
        centerLyrics(anchor, anchor)
    }

    private fun followPhrase(plan: RhythmLyrics, index: Int) {
        if (lyricScroll.height <= 0 || lyricRows.size != plan.plain.size ||
            lyricRows.isEmpty() || lyricRows.first().height == 0) return
        val blocks = phrases ?: plan.phrases(
            visualLines = { lyricRows[it].lineCount },
            fits = { first, last ->
                lyricRows[last].bottom - lyricRows[first].top <= lyricScroll.height * .82f
            }
        ).also { groups ->
            phrases = groups
            // Close the gap inside a phrase without merging touch targets or shifting its centre.
            val gap = ui.dp(if (geometry.short) 4 else 9)
            groups.forEachIndexed { i, group ->
                lyricRows[i].translationY = if (group.isEmpty()) 0f else
                    ((group.first + group.last) * .5f - i) * gap
            }
        }
        val current = blocks.getOrNull(index) ?: IntRange.EMPTY
        if (current != activePhrase) fadePhrase(current)
        if (!current.isEmpty()) {
            centerLyrics(current.first, current.last)
        } else if (index < 0 || lastAnchor < 0 || recenterLyrics) {
            val anchor = index.coerceAtLeast(0)
            centerLyrics(anchor, anchor)
        }
    }

    private fun fadePhrase(next: IntRange) {
        phraseFade?.cancel()
        val rows = (fadingRows + activePhrase + next).toList()
        fadingRows = rows.toSet()
        activePhrase = next
        // Continue from the visible colour on a seek or a new recognition result.
        val from = FloatArray(rows.size) { ((lyricRows[rows[it]].alpha - .57f) / .43f).coerceIn(0f, 1f) }
        fun draw(fraction: Float) {
            for (i in rows.indices) {
                val target = if (rows[i] in next) 1f else 0f
                val amount = from[i] + (target - from[i]) * fraction
                val row = lyricRows[rows[i]]
                row.alpha = .57f + .43f * amount
                row.scaleX = .97f + .03f * amount
                row.scaleY = row.scaleX
                row.setTextColor(ColorUtils.blendARGB(Color.WHITE, Palette.accent, amount))
            }
            if (fraction >= 1f) fadingRows = emptySet()
        }
        if (!ValueAnimator.areAnimatorsEnabled()) {
            draw(1f)
            return
        }
        phraseFade = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = if (listening) 280L else 480L
            addUpdateListener { draw(it.animatedFraction) }
            start()
        }
    }

    private fun centerLyrics(anchor: Int, end: Int) {
        if ((anchor != lastAnchor || recenterLyrics) && !lyricScroll.isManuallyScrolling && lyricScroll.height > 0) {
            val row = lyricRows[anchor]
            if (row.height == 0) return
            val y = lyricScrollTarget(row.top, lyricRows[end].bottom, lyricScroll.height, lyricBody.height, lyricFocus)
            val jumped = anchor > lastAnchorEnd + 1 || end < lastAnchor - 1
            if (lastAnchor < 0 || jumped || !ValueAnimator.areAnimatorsEnabled()) {
                scrollAnimator?.cancel()
                scrollTargetY = y
                lyricScroll.scrollTo(0, y)
            } else {
                animateLyricsScroll(y)
            }
            lastAnchor = anchor
            lastAnchorEnd = end
            recenterLyrics = false
        }
    }

    private fun animateLyricsScroll(targetY: Int) {
        if (scrollAnimator?.isRunning == true && scrollTargetY == targetY) return
        scrollAnimator?.cancel()
        if (lyricScroll.scrollY == targetY) return
        scrollTargetY = targetY
        scrollAnimator = ValueAnimator.ofInt(lyricScroll.scrollY, targetY).apply {
            duration = if (rhythm != null && !listening) 620L else 360L
            interpolator = PathInterpolator(0.25f, 0.1f, 0.25f, 1f)
            addUpdateListener { lyricScroll.scrollTo(0, it.animatedValue as Int) }
            start()
        }
    }

    private fun highlight(row: TextView, active: Boolean) {
        val alpha = if (active) 1f else .57f
        val scale = if (active) 1f else .97f
        row.setTextColor(if (active) Palette.accent else Color.WHITE)
        if (row.width > 0) {
            row.pivotX = 0f
            row.pivotY = row.height / 2f
        }
        row.animate().cancel()
        if (ValueAnimator.areAnimatorsEnabled()) {
            row.animate()
                .alpha(alpha)
                .scaleX(scale)
                .scaleY(scale)
                .setDuration(260)
                .setInterpolator(DecelerateInterpolator(1.6f))
                .start()
        } else {
            row.alpha = alpha
            row.scaleX = scale
            row.scaleY = scale
        }
    }

    // Keep the original ScrollView attached so that Android can finish the same drag and fling.
    private var reading = false
    private val endReading = Runnable {
        if (lyricScroll.isAttachedToWindow && showingLyrics && reading) exitReading()
    }
    private fun readingTarget(): View = if (side == null) transport else container.getChildAt(0)

    private fun expandLyrics() {
        if (reading || !showingLyrics || lyricRows.isEmpty() || quickScene != null) return
        lyricMotion?.end()
        reading = true
        down.contentDescription = "Вернуться к плееру"
        val target = readingTarget()
        target.animate().cancel()
        target.visibility = View.GONE
        // Changing the width on a tablet rewraps lines. Hold the same row under the finger.
        val scroll = lyricScroll.scrollY
        val row = lyricRows.firstOrNull { it.bottom > scroll } ?: lyricRows.last()
        val oldTop = row.top
        val before = lyricScroll.height
        androidx.core.view.OneShotPreDrawListener.add(lyricScroll) {
            if (reading && row.parent === lyricBody) {
                lyricScroll.scrollBy(0, row.top - oldTop)
                if (before in 1 until lyricScroll.height && ValueAnimator.areAnimatorsEnabled()) {
                    reveal?.cancel()
                    reveal = ValueAnimator.ofInt(before, lyricScroll.height).apply {
                        val clip = android.graphics.Rect(0, 0, lyricScroll.width, before)
                        duration = 180
                        interpolator = DecelerateInterpolator()
                        addUpdateListener {
                            clip.bottom = it.animatedValue as Int
                            lyricScroll.clipBounds = clip
                        }
                        doOnEnd { lyricScroll.clipBounds = null }
                        start()
                    }
                }
            }
        }
    }

    private var reveal: ValueAnimator? = null
    fun exitReading(): Boolean {
        if (!reading) return false
        reading = false
        reveal?.cancel()
        lyricScroll.removeCallbacks(endReading)
        down.contentDescription = "Свернуть плеер"
        val target = readingTarget()
        target.visibility = View.VISIBLE
        target.alpha = 1f
        if (ValueAnimator.areAnimatorsEnabled() && target.isAttachedToWindow) {
            target.alpha = 0f
            target.animate().alpha(1f).setDuration(150).start()
        }
        lyricScroll.resetManualScroll()
        // The narrow pane rewraps lines. Sample the player again after layout, even on pause.
        val rows = lyricRows
        androidx.core.view.OneShotPreDrawListener.add(lyricScroll) {
            if (showingLyrics && !reading && rows === lyricRows && timedLyrics) {
                recenterLyrics = true
                lastAnchor = -1
                progress()
            }
        }
        return true
    }

    private fun toggleLyrics() {
        if (sceneOpen) {
            activity.setPlayerLayout(this, tune = false, lyrics = true)
            return
        }
        exitReading()
        val track = activity.displayedTrack() ?: return
        showingLyrics = !showingLyrics
        view.keepScreenOn = showingLyrics
        lyricMotion?.let { motion -> lyricMotion = null; motion.cancel() }
        if (side != null) {
            side.showLyrics(showingLyrics)
            if (!showingLyrics) clearLyrics()
        } else if (!backgroundOnly && ValueAnimator.areAnimatorsEnabled()) {
            val wasArtHidden = art.visibility != View.VISIBLE
            val wasLyricsHidden = lyricPane.visibility != View.VISIBLE
            art.visibility = View.VISIBLE
            lyricPane.visibility = View.VISIBLE
            if (showingLyrics && wasLyricsHidden) lyricPane.alpha = 0f
            if (!showingLyrics && wasArtHidden) {
                art.alpha = 0f
                art.scaleX = .92f
                art.scaleY = .92f
            }
            lyricMotion = AnimatorSet().apply {
                playTogether(
                    ObjectAnimator.ofFloat(art, View.ALPHA, if (showingLyrics) 0f else 1f),
                    ObjectAnimator.ofFloat(art, View.SCALE_X, if (showingLyrics) .92f else 1f),
                    ObjectAnimator.ofFloat(art, View.SCALE_Y, if (showingLyrics) .92f else 1f),
                    ObjectAnimator.ofFloat(lyricPane, View.ALPHA, if (showingLyrics) 1f else 0f),
                )
                duration = 250
                interpolator = DecelerateInterpolator(1.3f)
                doOnEnd { if (lyricMotion === it) finishLyricsTransition() }
            }.also { it.start() }
        } else finishLyricsTransition()
        val ink = if (showingLyrics) Palette.background else Palette.text
        lyricButton.tint = ink
        lyricButton.invalidate()
        lyricLabel.setTextColor(ink)
        lyricSwitch.isSelected = showingLyrics
        lyricSwitch.background = ui.touch(if (showingLyrics) Palette.accent else 0x18ffffff, 9)
        lyricSwitch.contentDescription = when {
            !showingLyrics -> "Текст песни"
            side != null -> "Показать очередь"
            backgroundOnly -> "Показать фон"
            else -> "Показать обложку"
        }
        if (showingLyrics) loadLyrics(track)
        else lyricJob?.cancel()
    }

    private fun finishLyricsTransition() {
        lyricPane.visibility = if (showingLyrics && quickScene == null) View.VISIBLE else View.GONE
        lyricPane.alpha = if (showingLyrics) 1f else 0f
        art.visibility = if (showingLyrics || backgroundOnly || quickScene != null) View.INVISIBLE else View.VISIBLE
        art.alpha = if (showingLyrics) 0f else 1f
        art.scaleX = 1f
        art.scaleY = 1f
        if (!showingLyrics) clearLyrics()
    }

    private fun clearLyrics() {
        exitReading()
        clearReview()
        syncMenu = null
        sharedVersion = 0L
        syncDialog?.dismiss()
        syncDialog = null
        sharedJob?.cancel()
        sharedJob = null
        if (!showingLyrics || previewFor?.second != currentId) previewFor = null
        stopRhythm()
        lyricJob?.cancel()
        scrollAnimator?.cancel()
        scrollAnimator = null
        scrollTargetY = -1
        lyrics = emptyList()
        lyricRows = emptyList()
        timedLyrics = false
        lyricBinding = null
        lyricEdition = null
        lyricMediaLength = 0L
        activeLine = -1
        lastAnchor = -1
        recenterLyrics = false
        lyricBody.animate().cancel()
        lyricBody.alpha = 1f
        lyricBody.removeAllViews()
        lyricStatus.removeAllViews()
        lyricBody.gravity = Gravity.TOP or Gravity.START
        lyricScroll.isFillViewport = false
        lyricBody.setPadding(0, 0, 0, 0)
        lyricScroll.scrollTo(0, 0)
        lyricScroll.resetManualScroll()
    }

    fun refreshLyrics(track: Track) {
        if (showingLyrics) activity.displayedTrack()?.takeIf {
            it.id == track.id && it.album?.id == track.album?.id && it.duration == track.duration
        }?.let(::loadLyrics)
    }

    fun previewLyricDraft(track: Track, base: Long?) {
        val uid = store.profile.value?.uid ?: return
        if (showingLyrics && currentId == track.id) {
            previewFor = uid to track.id
            previewBase = base
        }
    }

    fun checkedLrc(track: Track, text: String): String? {
        val plan = rhythm ?: return null
        val uid = store.profile.value?.uid ?: return null
        if (!showingLyrics || currentId != track.id || track.id != activity.displayedTrack()?.id ||
            store.files.playingLyricsRecording(uid, track.id) != lyricBinding ||
            lyricBinding?.edition == AudioEdition.LOCAL || abs(plan.duration - track.duration) > 2500) return null
        return SharedLyricDraft.checkedLrc(text, plan, lyrics, 0L)
    }

    fun hasSyncControls(track: Track) = showingLyrics && currentId == track.id && syncMenu != null

    fun showSyncControls(track: Track) {
        if (hasSyncControls(track)) syncMenu?.invoke()
    }

    private fun clearReview() {
        reviewBar?.let { lyricStatus.removeView(it) }
        reviewBar = null
        rhythmInset(0)
    }

    private fun reviewDraft(track: Track, uid: String) {
        if (previewFor != (uid to track.id) || !activity.canPublishLyrics(track)) return
        val bar = ui.row()
        reviewBar = bar
        fun valid() = showingLyrics && reviewBar === bar && bar.isAttachedToWindow && currentId == track.id &&
            store.profile.value?.uid == uid && activity.displayedTrack()?.id == track.id
        fun finish() {
            previewFor = null
            clearReview()
            padLyrics()
            recenterLyrics = true
            lyricScroll.post { progress() }
        }
        val done = ui.button("Готово") { finish() }
        val publish = ui.button("Сохранить у всех", true) {}.apply {
            contentDescription = "Сохранить у всех. Подтверждаю право на публикацию"
        }
        fun busy(value: Boolean) {
            publish.isEnabled = !value
            done.isEnabled = true
            publish.text = if (value) "Сохраняем…" else "Сохранить у всех"
        }
        publish.setOnClickListener {
            if (!valid()) return@setOnClickListener
            busy(true)
            activity.action(onError = { busy(false); activity.toast(it) }) {
                val draft = store.lyricDraft(track, uid)
                busy(false)
                if (!valid() || draft == null) return@action
                activity.confirmSharedLyrics(track, draft, draft, ::valid, ::busy, base = previewBase ?: 0L,
                    status = { publish.text = it }) {
                    finish()
                    refreshLyrics(track)
                }
            }
        }
        bar.addView(publish, ui.weight().apply { marginEnd = ui.dp(8) })
        bar.addView(done)
        lyricStatus.addView(bar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        bar.addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
            if (reviewBar === bar) rhythmInset(bottom - top)
        }
        rhythmInset(ui.dp(48))
    }

    private fun loadLyrics(track: Track) = requestLyrics(track, retry = false)

    private fun retryLyrics(track: Track) {
        val current = activity.displayedTrack()?.takeIf { it.id == track.id } ?: return
        if (showingLyrics) requestLyrics(current, retry = true)
    }

    private fun requestLyrics(track: Track, retry: Boolean, published: LyricsText? = null) {
        clearLyrics()
        val uid = store.profile.value?.uid ?: return
        lyricBinding = store.files.playingLyricsRecording(uid, track.id)
        lyricEdition = Triple(uid, track.album?.id, track.duration)
        lyricOffline = store.offline
        lyricMediaLength = pc?.duration ?: player?.duration?.takeIf { it > 0 } ?: 0L
        lyricStatus.addView(ProgressBar(activity).apply {
            contentDescription = "Загружается текст песни"
            indeterminateTintList = ColorStateList.valueOf(Palette.accent)
        }, FrameLayout.LayoutParams(ui.dp(27), ui.dp(27), Gravity.CENTER))
        var previous = LyricsText()
        fun current() = showingLyrics && currentId == track.id && uid == store.profile.value?.uid &&
            lyricOffline == store.offline && activity.displayedTrack()?.let {
                it.id == track.id && it.album?.id == track.album?.id && it.duration == track.duration
            } == true
        fun editing() = syncDialog?.isShowing == true || (rhythm?.anchorCount ?: 0) > 0
        sharedJob = activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    kotlinx.coroutines.delay(10_000L)
                    if (!current() || !view.isAttachedToWindow) return@repeatOnLifecycle
                    if (store.offline || previous.source == LyricsSource.LOCAL || lyricJob?.isActive == true || editing()) continue
                    val fresh = try { store.refreshSharedLyrics(track, previous) }
                        catch (cancel: CancellationException) { throw cancel }
                        catch (_: Exception) { null }
                    if (fresh != null && current() && !editing() && !store.hasOwnLyrics(track) &&
                        store.files.playingLyricsRecording(uid, track.id) == lyricBinding) {
                        requestLyrics(track, retry = false, published = fresh.takeIf { it.lines.isNotEmpty() })
                        return@repeatOnLifecycle
                    }
                }
            }
        }
        lyricJob = activity.action(onError = { if (current()) emptyLyrics(track, failed = true) }) {
            val text = published ?: store.playingLyrics.load(track, lyricMediaLength, retry)
            if (!current()) return@action
            if (store.files.playingLyricsRecording(uid, track.id) != lyricBinding) {
                if (retry) retryLyrics(track) else refreshLyrics(track)
                return@action
            }
            val display = withContext(Dispatchers.Default) { text.displayLyrics() }
            if (!current()) return@action
            previous = text
            sharedVersion = text.version
            val lines = display.lines
            if (lines.isEmpty()) {
                emptyLyrics(track)
                return@action
            }
            val recordingMs = lyricMediaLength.takeIf { it > 0 } ?: track.duration
            val plan = if (display.timing == LyricsTiming.PLAIN) withContext(Dispatchers.Default) {
                RhythmLyrics.create(lines, recordingMs, shared = text.source == LyricsSource.COMMUNITY)
            } else null
            if (!current()) return@action
            lyricStatus.removeAllViews()
            timedLyrics = display.timing != LyricsTiming.PLAIN
            lyrics = lines
            if (text.source == LyricsSource.LOCAL && store.hasOwnLyrics(track)) reviewDraft(track, uid)
            else previewFor = null
            if (plan != null) syncMenu = { offerSync(track, plan) }
            lyricRows = lines.map { line ->
                ui.text(line.text.ifEmpty { "♪" }, geometry.typeSize, Color.WHITE, bold = true).apply {
                    typeface = ui.lyrics
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    alpha = if (timedLyrics) .57f else 1f
                    pivotX = 0f
                    scaleX = if (timedLyrics) .97f else 1f
                    scaleY = if (timedLyrics) .97f else 1f
                    hyphenationFrequency = Layout.HYPHENATION_FREQUENCY_NONE
                    setLineSpacing(ui.dp(2).toFloat(), 1f)
                    setPadding(ui.dp(4), ui.dp(6), ui.dp(4), ui.dp(6))
                    line.position?.takeIf { timedLyrics }?.let { time ->
                        background = null
                        setOnClickListener {
                            exitReading()
                            lyricScroll.resetManualScroll()
                            seekDisplayed(time)
                            progress()
                        }
                    }
                    lyricBody.addView(this, ui.full().apply { bottomMargin = ui.dp(if (geometry.short) 4 else 10) })
                }
            }
            fun addCredit(label: String, size: Int, color: Int, margin: Int) {
                lyricBody.addView(ui.text(label, size, color).apply {
                    gravity = Gravity.CENTER
                    setPadding(ui.dp(24), 0, ui.dp(24), 0)
                }, ui.full().apply { topMargin = ui.dp(margin) })
            }
            val hasAuthors = text.authors.isNotEmpty()
            if (hasAuthors) addCredit("Авторы: ${text.authors.joinToString(", ")}", 14, 0x8cffffff.toInt(), 14)
            if (text.source != LyricsSource.YANDEX && text.source != LyricsSource.LOCAL &&
                text.source != LyricsSource.COMMUNITY) {
                text.source?.label?.let { label ->
                    addCredit(label, 13, 0x66ffffff, if (hasAuthors) 6 else 14)
                }
            }
            padLyrics()
            if (ValueAnimator.areAnimatorsEnabled()) {
                lyricBody.animate().cancel()
                lyricBody.alpha = 0f
                lyricBody.animate().alpha(1f).setDuration(220).start()
            }
            // progress() may rebind the same song once Media3 reports its
            // recording or duration. Never start the old guide on the new rows.
            val renderedRows = lyricRows
            progress()
            lyricScroll.post {
                if (lyricRows !== renderedRows || !showingLyrics || currentId != track.id ||
                    !lyricScroll.isAttachedToWindow) return@post
                if (plan != null && !BuildConfig.IS_WATCH && store.preferences.getBoolean("syncWords",true) &&
                    store.profile.value?.uid == uid) startRhythm(track, plan, recognize = true)
                progress()
            }
        }
    }

    private fun offerSync(track: Track, plan: RhythmLyrics) {
        if (!showingLyrics || currentId != track.id || !lyricScroll.isAttachedToWindow) return
        val controls = ui.column().apply { setPadding(ui.dp(16), ui.dp(18), ui.dp(16), ui.dp(18)) }
        val sheet = activity.bottomSheet(controls, dark = true)
        syncDialog?.dismiss()
        syncDialog = sheet
        controls.addView(ui.text("Синхронизация", 19, Color.WHITE, bold = true), ui.full())
        fun start(voice: Boolean) {
            sheet.dismiss()
            store.preferences.edit().putBoolean("syncWords", voice).apply()
            startRhythm(track, plan, recognize = voice)
        }
        if (!BuildConfig.IS_WATCH) controls.addView(ui.button("По голосу", true) {
            start(true)
        }, ui.full().apply { topMargin = ui.dp(10) })
        controls.addView(ui.button("По ритму") { start(false) }, ui.full().apply { topMargin = ui.dp(8) })
        if (!store.offline) controls.addView(ui.button("Повторить поиск синхронизации") {
            sheet.dismiss()
            retryLyrics(track)
        }, ui.full().apply { topMargin = ui.dp(8) })
        sheet.show()
        sheet.window?.setLayout(minOf(ui.dp(540), activity.resources.displayMetrics.widthPixels), -2)
    }

    private fun startRhythm(track: Track, plan: RhythmLyrics, recognize: Boolean = false) {
        val id = track.id
        if (timedLyrics || !showingLyrics || currentId != id || !lyricScroll.isAttachedToWindow ||
            lyricRows.size != plan.plain.size) return
        wordJob?.cancel()
        listening = recognize && PhoneWordSync.installed(activity, plan)
        rhythm = plan
        BeatClock.setEnabled(id)
        lyrics = plan.timeline(includeWords = false)
        timedLyrics = true
        lyricScroll.resetManualScroll()
        val hint = ui.text("Удерживайте строку, когда она звучит", 12, subdued).apply {
            gravity = Gravity.CENTER
        }
        val edits = ui.row().apply { gravity = Gravity.CENTER_VERTICAL }
        val count = ui.text("", 12, subdued)
        val undo = ui.button("Отменить") {}.apply {
            setPadding(ui.dp(8), 0, ui.dp(8), 0)
            textSize = 13f
            background = ui.touch()
        }
        fun applyMarks() {
            lyrics = plan.timeline(rhythmBpm, rhythmBeatAt, includeWords = false)
            hint.visibility = if (plan.anchorCount == 0) View.VISIBLE else View.GONE
            edits.visibility = if (plan.anchorCount == 0) View.GONE else View.VISIBLE
            count.text = "Меток · " + plan.anchorCount
            undo.visibility = if (plan.canUndo) View.VISIBLE else View.GONE
            lyricScroll.resetManualScroll()
            recenterLyrics = true
            updateRhythmLabel()
            progress()
        }
        var savedMarks: VocalMarks? = null
        if (recognize) wordJob = activity.lifecycleScope.launch {
            try {
                if (!PhoneWordSync.installed(activity, plan)) {
                    val network = activity.getSystemService(android.net.ConnectivityManager::class.java)
                    fun restricted() = store.offline || network?.activeNetwork == null ||
                        (store.trafficLimit != null && network.isActiveNetworkMetered)
                    var retry = true
                    while (true) {
                        if (!store.preferences.getBoolean("syncWords", true)) return@launch
                        if (restricted()) {
                            rhythmLabel?.text = "Ожидаем сеть"
                            kotlinx.coroutines.delay(5_000L)
                            continue
                        }
                        rhythmLabel?.text = "Загрузка модели…"
                        try {
                            PhoneWordSync.ensure(store, plan)
                            break
                        } catch (e: java.io.IOException) {
                            if (!retry || !restricted()) throw e
                            retry = false
                        }
                    }
                }
                if (rhythm !== plan || !showingLyrics || currentId != id ||
                    !store.preferences.getBoolean("syncWords", true)) return@launch
                listening = true
                updateRhythmLabel()
                activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    VocalSync.listen(store, id, lyricBinding, plan, { activeLine }, {
                        if (showingLyrics && rhythm === plan && activity.displayedTrack()?.id == id) applyMarks()
                    }, { savedMarks = it }, preview = { line, block ->
                        if (showingLyrics && rhythm === plan && activity.displayedTrack()?.id == id) {
                            plan.preview(line, block)
                            progress()
                        }
                    }) { line, time ->
                        if (showingLyrics && rhythm === plan && activity.displayedTrack()?.id == id &&
                            plan.detected(line, time)) {
                            lyrics = plan.timeline(rhythmBpm, rhythmBeatAt, includeWords = false)
                            updateRhythmLabel()
                            progress()
                            true
                        } else false
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Throwable) {
                if (e !is Exception && e !is LinkageError) throw e
                listening = false
                updateRhythmLabel()
                activity.toast("Распознавание недоступно. Оставлена подсветка по ритму.")
            }
        }
        edits.visibility = View.GONE
        edits.addView(count, ui.weight())
        undo.setOnClickListener {
            plan.undo()
            applyMarks()
        }
        edits.addView(undo)
        edits.addView(ui.button("Сбросить") {
            plan.reset()
            savedMarks?.save(plan)
            rhythmShift = 0L
            applyMarks()
        }.apply {
            setPadding(ui.dp(8), 0, ui.dp(8), 0)
            textSize = 13f
            background = ui.touch()
        })
        lyricRows.forEachIndexed { index, row ->
            row.alpha = .57f
            row.scaleX = .97f
            row.scaleY = .97f
            if (plan.canAnchor(index)) row.setOnLongClickListener {
                val current = player
                if (current != null && rhythm === plan && showingLyrics && activity.displayedTrack()?.id == id) {
                    val position = pc?.estimatedPosition(SystemClock.elapsedRealtime()) ?: current.currentPosition
                    if (plan.anchor(index, position - rhythmShift)) {
                        applyMarks()
                    } else {
                        activity.toast("Время не подходит для этой строки. Проверьте сдвиг и соседние метки.")
                    }
                }
                true
            }
            row.setOnClickListener {
                val at = lyrics.getOrNull(index)?.position ?: return@setOnClickListener
                plan.clearPreview()
                exitReading()
                lyricScroll.resetManualScroll()
                seekDisplayed((at + rhythmShift).coerceIn(0L, plan.duration))
                progress()
            }
        }
        fun adjust(symbol: String, label: String, step: Long) = ui.button(symbol) {
            val limit = minOf(60_000L, plan.duration / 2)
            plan.clearPreview()
            rhythmShift = (rhythmShift + step).coerceIn(-limit, limit)
            updateRhythmLabel()
            lyricScroll.resetManualScroll()
            recenterLyrics = true
            progress()
        }.apply {
            contentDescription = label
            tooltipText = label
            setPadding(0, 0, 0, 0)
            textSize = 21f
            background = ui.touch()
        }
        val controls = ui.row().apply {
            gravity = Gravity.CENTER_VERTICAL
            val label = ui.text("Примерно", 13, Palette.accent, bold = true)
            rhythmLabel = label
            addView(label, ui.weight())
            addView(adjust("−", "Показать текст на полсекунды раньше", -500L), ui.dp(46), ui.dp(48))
            addView(adjust("+", "Показать текст на полсекунды позже", 500L), ui.dp(46), ui.dp(48))
            addView(ui.icon(Symbol.CLOSE, "Отключить примерную подсветку") {
                syncDialog?.dismiss()
                store.preferences.edit().putBoolean("syncWords",false).apply()
                stopRhythm()
                syncMenu = { offerSync(track, plan) }
                padLyrics()
                lyricScroll.scrollTo(0, 0)
            })
        }
        updateRhythmLabel()
        // The listening surface stays free of editing controls. Access them via the track menu.
        val options by lazy(LazyThreadSafetyMode.NONE) {
            val tools = ui.column().apply {
                setPadding(ui.dp(16), ui.dp(10), ui.dp(16), ui.dp(16))
                addView(controls, ui.full())
                addView(hint, ui.full().apply { bottomMargin = ui.dp(6) })
                addView(edits, ui.full())
            }
            val sheet = activity.bottomSheet(tools, dark = true)
            val voiceButton = ui.button("По голосу") {
                sheet.dismiss()
                store.preferences.edit().putBoolean("syncWords",true).apply()
                stopRhythm()
                startRhythm(track, plan, recognize = true)
            }
            tools.addView(voiceButton, ui.full())
            val shared = sharedVersion > 0 && plan.sharedKey != null && activity.canPublishLyrics(track)
            val scope = if (shared) android.widget.CheckBox(activity).apply {
                setTextColor(Color.WHITE)
                text = "Для всех · Публиковать проверенные метки по «Готово»"
                isChecked = true
                tools.addView(this, ui.full())
            } else null
            val done = ui.button("Готово", true) {}
            done.setOnClickListener {
                if (scope?.isChecked != true || plan.checkedCount == 0) {
                    sheet.dismiss()
                    return@setOnClickListener
                }
                if (!activity.canPublishLyrics(track) || store.hasOwnLyrics(track)) {
                    activity.toast("Изменился доступ или выбрана личная запись")
                    return@setOnClickListener
                }
                val raw = plan.plain.joinToString("\n") { it.text }
                val checked = checkedLrc(track,raw)
                if (checked == null) {
                    activity.toast("Слишком мало проверенных строк. Поставьте метки или откройте редактор текста")
                    return@setOnClickListener
                }
                activity.confirmSharedLyrics(track,checked,null,
                    active = { sheet.isShowing && rhythm === plan && activity.displayedTrack()?.id == track.id },
                    busy = { done.isEnabled = !it; if (!it) done.text = "Готово" },
                    base = sharedVersion, status = { done.text = it }) {
                    sheet.dismiss()
                    refreshLyrics(track)
                }
            }
            tools.addView(done, ui.full().apply { topMargin = ui.dp(8) })
            sheet.setOnShowListener {
                voiceButton.visibility = if (!recognize || wordJob?.isActive != true) View.VISIBLE else View.GONE
            }
            sheet
        }
        syncMenu = {
            syncDialog?.dismiss()
            val sheet = options
            syncDialog = sheet
            sheet.show()
            sheet.window?.setLayout(minOf(ui.dp(540), activity.resources.displayMetrics.widthPixels), -2)
        }
        padLyrics()
        lyricScroll.post { progress() }
    }

    private fun rhythmInset(height: Int) {
        val params = lyricScroll.layoutParams as FrameLayout.LayoutParams
        if (params.topMargin != height) {
            params.topMargin = height
            lyricScroll.layoutParams = params
        }
    }

    private fun updateRhythmLabel() {
        val shift = String.format(Locale.forLanguageTag("ru"), "%+.1f с", rhythmShift / 1000.0)
        val bpm = if (rhythmBpm > 0) " · $rhythmBpm BPM" else ""
        val title = if (listening) "Строк · ${rhythm?.detectedCount ?: 0}" else "По ритму"
        rhythmLabel?.text = "$title\n$shift$bpm"
    }

    private fun stopRhythm() {
        wordJob?.cancel()
        wordJob = null
        listening = false
        val plan = rhythm ?: return
        BeatClock.setEnabled(null)
        plan.reset()
        rhythm = null
        phraseFade?.cancel()
        phraseFade = null
        fadingRows = emptySet()
        phrases = null
        activePhrase = IntRange.EMPTY
        rhythmBpm = 0
        rhythmBeatAt = null
        rhythmShift = 0L
        rhythmLabel = null
        scrollAnimator?.cancel()
        if (reviewBar == null) rhythmInset(0)
        lyrics = plan.plain
        timedLyrics = false
        activeLine = -1
        lastAnchor = -1
        lyricScroll.resetManualScroll()
        lyricRows.forEach { row ->
            row.animate().cancel()
            row.translationY = 0f
            row.setTextColor(Color.WHITE)
            row.alpha = 1f
            row.scaleX = 1f
            row.scaleY = 1f
            row.setOnClickListener(null)
            row.setOnLongClickListener(null)
            row.isLongClickable = false
            row.isClickable = false
        }
    }

    private fun padLyrics() {
        val fade = (lyricScroll.height * .16f).toInt()
        val padding = maxOf(ui.dp(24), fade)
        lyricScroll.setFadingEdgeLength(fade)
        val target = if (timedLyrics) lyricFocus else padding
        lyricBody.setPadding(0, target, 0, if (timedLyrics) lyricScroll.height - target else padding)
    }

    private fun automaticLyrics(track: Track, sync: Boolean) = ui.column().apply {
        gravity = Gravity.CENTER
        addView(ui.text("LRCLIB выключен. Если включить поиск, сервис получит название песни и имена исполнителей.", 14, subdued).apply {
            gravity = Gravity.CENTER
            setPadding(ui.dp(10), 0, ui.dp(10), ui.dp(10))
        }, ui.full())
        val label = if (sync) "Искать синхронизацию в LRCLIB" else "Включить LRCLIB и найти текст"
        addView(ui.button(label, primary = !sync) {
            if (showingLyrics && activity.displayedTrack()?.id == track.id) {
                store.externalLyrics.enableAutomatic(track)
                retryLyrics(track)
            }
        }, LinearLayout.LayoutParams(-2, -2))
    }

    private fun emptyLyrics(track: Track, failed: Boolean = false) {
        if (!showingLyrics || activity.displayedTrack()?.id != track.id) return
        lyricStatus.removeAllViews()
        if (carMode) {
            lyricBody.removeAllViews()
            lyricBody.gravity = Gravity.CENTER
            lyricScroll.isFillViewport = true
            lyricBody.addView(ui.button("Текст не найден · Повторить") { retryLyrics(track) })
            return
        }
        // The text pane can be as short as the remaining space above the
        // controls on the Fold. Use the same scroll target for actions and text.
        lyricScroll.isFillViewport = true
        lyricScroll.setFadingEdgeLength(ui.dp(6))
        lyricBody.gravity = Gravity.CENTER
        lyricBody.setPadding(ui.dp(6), ui.dp(6), ui.dp(6), ui.dp(6))
        val offline = store.offline
        val personal = PersonalSongs.imported(track.id)
        val offer = store.externalLyrics.canOffer(track)
        val catalogOnly = AlternateVersions.isSyntheticTrackId(track.id)
        val external = store.externalLyrics.hasSources
        val genius = if (offline) null else geniusSearchUrl(track)
        val heading = when {
            offline -> "Текст не сохранён"
            personal || track.uploaded -> "Добавьте текст с телефона"
            catalogOnly && !external && offer -> "Включите поиск текста"
            failed -> "Текст не загрузился"
            else -> "Текст не найден"
        }
        lyricBody.addView(ui.text(heading, 18, Color.WHITE, bold = true).apply {
            gravity = Gravity.CENTER
        }, ui.full().apply { bottomMargin = ui.dp(10) })
        lyricBody.addView(ui.button("Вставить текст", primary = true) {
            activity.editLyrics(track, fromPlayer = true)
        }, ui.full().apply { bottomMargin = ui.dp(8) })
        if (offer) lyricBody.addView(automaticLyrics(track, sync = false), ui.full())
        if (!offline && !personal && !track.uploaded && !track.isPodcastEpisode) {
            val gap = ui.dp(10)
            lyricBody.addView(ui.text("Текст песни в заявку не попадёт.", 14, subdued).apply {
                gravity = Gravity.CENTER
            }, ui.full().apply { bottomMargin = gap })
            lyricBody.addView(ui.button("Сообщить · Нет текста") { activity.reportTrack(track, true, "Нет текста") }, ui.full())
            if (!offer && !external && lyricsQuery(track) != null) {
                lyricBody.addView(ui.text("Для поиска в LRCLIB включите его в настройках текста.",14,subdued).apply {
                    gravity = Gravity.CENTER
                },ui.full().apply { topMargin = gap })
            }
            if (!catalogOnly || external) {
                val label = if (external) "Повторить" else "Повторить в Яндексе"
                lyricBody.addView(ui.button(label) { retryLyrics(track) }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = gap })
            }
        }
        val options = ui.row().apply {
            gravity = Gravity.CENTER
            fun option(label: String, description: String, click: () -> Unit) {
                addView(ui.button(label, click = click).apply {
                    contentDescription = description
                    setPadding(ui.dp(6), ui.dp(8), ui.dp(6), ui.dp(8))
                    setTextColor(Color.WHITE)
                    background = ui.touch(0x20ffffff, 16)
                }, ui.weight().apply { marginStart = ui.dp(3); marginEnd = ui.dp(3) })
            }
            if (genius != null) option("Genius ↗", "Найти текст на Genius в браузере") {
                if (!store.offline) activity.browser(genius)
            }
            option("Файл LRC / TXT", "Добавить текст с телефона") { activity.chooseLyrics(track) }
        }
        lyricBody.addView(options, ui.full().apply { topMargin = ui.dp(10) })
    }

    private inner class LyricsScroll : ScrollView(activity) {
        private var startX = 0f
        private var startY = 0f
        private val slop = ViewConfiguration.get(activity).scaledTouchSlop
        private var moving = false
        private var lastTouch = -3_000L
        val isManuallyScrolling get() = reading || moving || android.os.SystemClock.uptimeMillis() - lastTouch < 3_000

        fun resetManualScroll() { moving = false; lastTouch = -3_000 }

        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    removeCallbacks(endReading)
                    startX = event.rawX
                    startY = event.rawY
                }
                MotionEvent.ACTION_MOVE -> if (!moving && PlayerSwipe.readingGesture(
                    event.rawX - startX, event.rawY - startY, slop, event.pointerCount, lyricRows.isNotEmpty()
                )) {
                    moving = true
                    scrollAnimator?.cancel()
                    expandLyrics()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (moving) {
                        lastTouch = android.os.SystemClock.uptimeMillis()
                        recenterLyrics = true
                    }
                    moving = false
                    // A second drag or a long hold restarts the full idle interval.
                    removeCallbacks(endReading)
                    if (reading) postDelayed(endReading, READING_IDLE_MS)
                }
            }
            return super.dispatchTouchEvent(event)
        }
    }
    private fun toggleDownload() {
        val track = activity.displayedTrack() ?: return
        activity.action {
            if (store.files.has(track)) {
                store.files.remove(track)
                activity.toast("Загрузка удалена")
            } else {
                store.files.enqueue(listOf(track))
                activity.toast("Трек добавлен в загрузки")
            }
            update()
        }
    }

    private fun showTrackActions() {
        if (pc != null) return activity.pcRemotePanel()
        val track = activity.displayedTrack() ?: return
        activity.trackMenu(track, onScene = ::showScene)
    }

    private fun showSound() {
        if (pc != null) return activity.pcRemotePanel()
        dialog?.dismiss()
        dialog = SoundSheet(activity).show {
            dialog = null
            updateSoundButton()
        }
    }

    private fun updateSoundButton() {
        if (pc != null) {
            activity.setIcon(soundButton, Symbol.OUTPUT, "Пульт компьютера", Palette.accent)
            return
        }
        val active = soundIsAdjusted(store.preferences)
        activity.setIcon(soundButton, Symbol.SETTINGS, "Настройки звука",
            if (active) Palette.accent else 0xd9ffffff.toInt())
        soundButton.background = if (active) ui.touch(0x24ffffff, 22) else ui.touch()
        updateStatusIcons()
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun skip(symbol: Symbol, label: String, step: Long, click: () -> Unit) = ui.icon(symbol, label, click = click).apply {
        val seekMore = object : Runnable {
            override fun run() {
                val player = player ?: return
                val remote = pc
                if (remote != null || player.duration > 0 && player.isCurrentMediaItemSeekable) {
                    seekDisplayed(((remote?.position ?: player.currentPosition) + step).coerceIn(0L, remote?.duration ?: player.duration))
                }
                if (isPressed) postDelayed(this, 230)
            }
        }
        setOnLongClickListener {
            seekMore.run()
            true
        }
        setOnTouchListener { _, event ->
            if (event.actionMasked in setOf(MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL)) removeCallbacks(seekMore)
            false
        }
        addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) = Unit
            override fun onViewDetachedFromWindow(view: View) { removeCallbacks(seekMore) }
        })
    }

    private inner class PlayerSurface : FrameLayout(activity) {
        private var downX = 0f
        private var downY = 0f
        private var dragOriginX = 0f
        private var dragOriginY = 0f
        private var drag: PlayerDrag? = null
        private var startsInLyrics = false
        private var allowHold = false
        private var multiplePointers = false
        private var downTrack: String? = null
        private var downIndex = -1
        private var velocity: VelocityTracker? = null
        private val location = IntArray(2)
        private val slop = ViewConfiguration.get(activity).scaledTouchSlop

        override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
            super.onLayout(changed, left, top, right, bottom)
            if (!geometry.sideBySide || reading || !showingLyrics || lyricScroll.height == 0 || seek.height == 0) return
            // Both columns have finished laying out, including the toolbar and system insets.
            getLocationInWindow(location)
            val surfaceTop = location[1]
            lyricScroll.getLocationInWindow(location)
            val viewportTop = location[1] - surfaceTop
            seek.getLocationInWindow(location)
            val focus = lyricFocusY(lyricScroll.height, viewportTop, height, location[1] - surfaceTop + seek.height / 2)
            if (focus == sideFocusY) return
            sideFocusY = focus
            if (timedLyrics && lyricRows.isNotEmpty()) {
                padLyrics()
                lastAnchor = -1
                lyricScroll.post(::progress)
            }
        }

        private fun startedIn(child: View): Boolean {
            if (!child.isShown) return false
            child.getLocationOnScreen(location)
            return downX >= location[0] && downX < location[0] + child.width &&
                downY >= location[1] && downY < location[1] + child.height
        }

        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            val action = event.actionMasked
            if (action == MotionEvent.ACTION_DOWN) {
                velocity?.recycle()
                velocity = VelocityTracker.obtain()
                downX = event.rawX
                downY = event.rawY
                dragOriginX = 0f
                dragOriginY = 0f
                downTrack = currentId
                downIndex = player?.currentMediaItemIndex ?: -1
                multiplePointers = false
                startsInLyrics = showingLyrics && startedIn(lyricScroll)
                // Hold a lyric to calibrate it, or hold a long credit before scrolling its names.
                allowHold = startsInLyrics || (artistLink.overflows && startedIn(artistLink))
                drag = if (quickScene?.let(::startedIn) == true || PlayerSwipe.childOnly(startedIn(seek), side?.root?.let(::startedIn) == true, startsInLyrics))
                    PlayerDrag.CHILD else null
            }
            val worldX = event.rawX - event.x
            val worldY = event.rawY - event.y
            event.offsetLocation(worldX, worldY)
            velocity?.addMovement(event)
            event.offsetLocation(-worldX, -worldY)
            val dx = event.rawX - downX
            val dy = event.rawY - downY
            if (action == MotionEvent.ACTION_POINTER_DOWN) {
                multiplePointers = true
                if (drag == null) drag = PlayerDrag.CHILD
            }
            if (drag == null && action == MotionEvent.ACTION_MOVE) {
                val held = allowHold && event.eventTime - event.downTime >= ViewConfiguration.getLongPressTimeout()
                val canDismiss = (startedIn(toolbar) || !layout.canScrollVertically(-1)) &&
                    !reading && (!startsInLyrics || (lyricRows.isEmpty() && side == null && !lyricScroll.canScrollVertically(-1)))
                drag = PlayerSwipe.axis(dx, dy, slop, held, canDismiss)
                if (drag == PlayerDrag.HORIZONTAL || drag == PlayerDrag.VERTICAL) {
                    // Cancel the original click/long press once. Only this surface commits a track change.
                    val cancel = MotionEvent.obtain(event).apply { this.action = MotionEvent.ACTION_CANCEL }
                    super.dispatchTouchEvent(cancel)
                    cancel.recycle()
                    animate().cancel()
                    if (drag == PlayerDrag.HORIZONTAL) {
                        dragOriginX = dx.coerceIn(-slop.toFloat(), slop.toFloat())
                        if (art.isShown) art.startDrag()
                        if (showingLyrics) lyricScroll.animate().cancel()
                    } else {
                        dragOriginY = dy
                    }
                }
            }
            val handled = when (drag) {
                PlayerDrag.VERTICAL, PlayerDrag.HORIZONTAL -> {
                    if (action == MotionEvent.ACTION_MOVE) {
                        if (drag == PlayerDrag.VERTICAL) {
                            translationY = (dy - dragOriginY).coerceAtLeast(0f)
                            setSurfaceCornerRadius(if (translationY > 0f) ui.dp(36).toFloat() else 0f)
                        } else if (!multiplePointers) {
                            val distance = dx - dragOriginX
                            if (art.isShown) art.drag(distance)
                            if (showingLyrics && ValueAnimator.areAnimatorsEnabled()) {
                                val limit = lyricScroll.width * .13f
                                lyricScroll.translationX = (distance * .32f).coerceIn(-limit, limit)
                            }
                        }
                    }
                    if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) settle(action, dx, dy)
                    true
                }
                else -> super.dispatchTouchEvent(event)
            }
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                velocity?.recycle()
                velocity = null
                drag = null
            }
            return handled
        }

        private fun setSurfaceCornerRadius(radius: Float) {
            if (backdrop.cornerRadius != radius) {
                backdrop.cornerRadius = radius
                clipToOutline = radius > 0f
                invalidateOutline()
            }
        }

        private fun settle(action: Int, dx: Float, dy: Float) {
            val complete = action == MotionEvent.ACTION_UP && !multiplePointers
            val moveY = dy - dragOriginY
            velocity?.computeCurrentVelocity(1000)
            if (drag == PlayerDrag.VERTICAL) {
                val projected = moveY + (velocity?.yVelocity ?: 0f).coerceAtLeast(0f) * .18f
                if (complete && (moveY > minOf(ui.dp(118).toFloat(), height * .25f) ||
                        (moveY > ui.dp(20) && projected > ui.dp(190)))) {
                    setSurfaceCornerRadius(ui.dp(36).toFloat())
                    activity.closePlayer(animate = true)
                } else animate().translationY(0f).setDuration(220).withEndAction {
                    if (translationY == 0f) setSurfaceCornerRadius(0f)
                }.start()
            } else {
                if (lyricScroll.translationX != 0f) {
                    lyricScroll.animate().translationX(0f).setDuration(150).start()
                }
                val sameItem = downTrack == currentId && downIndex == (player?.currentMediaItemIndex ?: -1)
                val direction = PlayerSwipe.direction(dx, velocity?.xVelocity ?: 0f,
                    resources.displayMetrics.density, complete && sameItem)
                if (direction == 0) {
                    if (art.isShown) art.settle()
                    return
                }
                val change = { activity.skipDisplayed(direction > 0) }
                if (art.isShown) art.finishDrag(direction, change) else change()
            }
        }

        override fun onDetachedFromWindow() {
            velocity?.recycle()
            velocity = null
            lyricScroll.removeCallbacks(endReading)
            lyricScroll.animate().cancel()
            lyricScroll.translationX = 0f
            super.onDetachedFromWindow()
        }
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun showQueue() {
        pc?.let { remote ->
            dialog?.dismiss()
            val body = ui.column().apply { setPadding(ui.dp(18), ui.dp(16), ui.dp(18), ui.dp(22)) }
            val sheet = activity.bottomSheet(body, dark = true)
            body.addView(ui.text("Далее на ПК", 21, bold = true))
            if (remote.upcoming.isEmpty()) body.addView(ui.text("Нет следующих треков", 15))
            remote.upcoming.forEachIndexed { index, track ->
                body.addView(ui.column().apply {
                    setPadding(0, ui.dp(12), 0, ui.dp(12))
                    addView(ui.line(track.title, 16, bold = true))
                    addView(ui.line(track.artistText, 14, subdued))
                    setOnClickListener {
                        if (!store.pcRemote.jump(remote.trackId, index + 1, track.id)) activity.toast("Очередь на ПК изменилась")
                        sheet.dismiss()
                    }
                })
            }
            dialog = sheet
            sheet.show()
            return
        }
        val player = player ?: return
        dialog?.dismiss()
        val body = ui.column()
        val list = PlaylistTrackList(activity, ui, headerOffset = 0).apply {
            divider = null
            selector = ColorDrawable(Color.TRANSPARENT)
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        var editing = false
        var syncQueueActions: () -> Unit = {}
        val slop = ViewConfiguration.get(activity).scaledTouchSlop
        lateinit var adapter: BaseAdapter
        adapter = object : BaseAdapter() {
            override fun notifyDataSetChanged() {
                super.notifyDataSetChanged()
                syncQueueActions()
            }
            override fun getCount() = player.mediaItemCount
            override fun getItem(position: Int) = QueueItems.track(player.getMediaItemAt(position))
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val track = getItem(position) ?: return View(activity)
                val current = position == player.currentMediaItemIndex
                val row = ui.row().apply {
                    minimumHeight = ui.dp(58)
                    setPadding(ui.dp(16), 0, ui.dp(if (editing) 10 else 14), 0)
                    background = ui.touch()
                    addView(ui.art(track.cover, 100, corner = 8), LinearLayout.LayoutParams(ui.dp(46), ui.dp(46)))
                    addView(ui.column().apply {
                        setPadding(ui.dp(12), 0, ui.dp(6), 0)
                        addView(TrackTitle(ui, 16, badgeSize = 13, onDark = true).apply {
                            bind(track)
                            label.setTextColor(if (current) Palette.accent else Palette.text)
                        }, ui.full())
                        addView(ui.space(3)); addView(ui.line(track.artistText, 14, Palette.muted))
                    }, ui.weight())
                    if (editing) {
                        if (!current) addView(ui.icon(Symbol.MINUS_CIRCLE, "Убрать из очереди", 0xffff6a65.toInt()) {
                            if (position in 0 until player.mediaItemCount && position != player.currentMediaItemIndex) {
                                player.removeMediaItem(position)
                                adapter.notifyDataSetChanged()
                            }
                        }.apply { iconSize = 18 }, LinearLayout.LayoutParams(ui.dp(38), ui.dp(42)))
                        else addView(View(activity), LinearLayout.LayoutParams(ui.dp(38), ui.dp(42)))
                    } else {
                        if (current) addView(PlayingBars(activity, Palette.accent).apply {
                            running = player.isPlaying || (player.playWhenReady && player.playbackState == Player.STATE_BUFFERING)
                        },
                            LinearLayout.LayoutParams(ui.dp(18), ui.dp(18)).apply { marginStart = ui.dp(6) })
                        addView(ui.icon(Symbol.MORE, "Действия с треком «${track.title}»") {
                            if (position in 0 until player.mediaItemCount && player.getMediaItemAt(position).mediaId == track.id)
                                activity.trackMenu(track)
                            else activity.toast("Очередь обновилась")
                        }, LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)))
                        setOnClickListener { player.seekToDefaultPosition(position); player.play() }
                        setOnLongClickListener { queueMenu(position); true }
                    }
                }
                if (editing) {
                    val dragHandle = IconView(activity, Symbol.REORDER, Palette.muted).apply {
                        iconSize = 20
                        contentDescription = "Переместить «${track.title}»"
                        var startY = 0f
                        var moved = false
                        setOnTouchListener { handle, event ->
                            when (event.actionMasked) {
                                MotionEvent.ACTION_DOWN -> {
                                    startY = event.rawY
                                    moved = false
                                    handle.parent.requestDisallowInterceptTouchEvent(true)
                                    handle.isPressed = true
                                }
                                MotionEvent.ACTION_MOVE -> if (!moved && kotlin.math.abs(event.rawY - startY) > slop) {
                                    moved = true
                                    handle.isPressed = false
                                    val last = (player.mediaItemCount - 1).coerceAtLeast(0)
                                    if (list.lift(row, event.rawX, position, last) { from, to ->
                                            if (from in 0 until player.mediaItemCount &&
                                                to in 0 until player.mediaItemCount && from != to
                                            ) {
                                                player.moveMediaItem(from, to)
                                                adapter.notifyDataSetChanged()
                                            }
                                        }
                                    ) {
                                        handle.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                    }
                                    handle.parent.requestDisallowInterceptTouchEvent(false)
                                }
                                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                                    handle.isPressed = false
                                    handle.parent.requestDisallowInterceptTouchEvent(false)
                                }
                            }
                            true
                        }
                    }
                    row.addView(dragHandle, LinearLayout.LayoutParams(ui.dp(40), ui.dp(44)))
                }
                if (position < player.currentMediaItemIndex) row.alpha = .5f
                if (position != player.currentMediaItemIndex + 1) return row
                val isWave = QueueItems.context(player.currentMediaItem).kind == "radio"
                return ui.column().apply {
                    addView(ui.text(if (isWave) "ДАЛЕЕ В ВОЛНЕ" else "ДАЛЕЕ", 12, Palette.muted, bold = true).apply {
                        letterSpacing = .06f
                        setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(6))
                    }, ui.full())
                    addView(row, ui.full())
                }
            }
        }
        queueAdapter = adapter
        list.adapter = adapter
        val height = minOf(380, activity.resources.configuration.screenHeightDp - 200).coerceAtLeast(140)
        val sheet = activity.bottomSheet(body, dark = true)
        val queueTitle = QueueItems.context(player.currentMediaItem).name.ifBlank { "Очередь" }
        val editButton = ui.line("Изменить", 14, Palette.text, bold = true).apply {
            gravity = Gravity.CENTER
            setPadding(ui.dp(14), 0, ui.dp(14), 0)
            background = ui.glassTouch(18)
            isFocusable = true
            pressFeedback(.94f)
            setOnClickListener {
                editing = !editing
                if (!editing) list.clearDrag()
                text = if (editing) "Готово" else "Изменить"
                setTextColor(if (editing) Color.BLACK else Palette.text)
                background = if (editing) ui.touch(Palette.accent, 18) else ui.glassTouch(18)
                adapter.notifyDataSetChanged()
            }
        }
        body.addView(FrameLayout(activity).apply {
            addView(ui.line(queueTitle, 17, bold = true).apply { gravity = Gravity.CENTER },
                FrameLayout.LayoutParams(-1, -1).apply { marginStart = ui.dp(106); marginEnd = ui.dp(60) })
            addView(editButton, FrameLayout.LayoutParams(-2, ui.dp(36), Gravity.START or Gravity.CENTER_VERTICAL).apply {
                marginStart = ui.dp(12)
            })
            addView(ui.glassCircleIcon(Symbol.CLOSE, "Закрыть", sizeDp = 36, iconDp = 15) { sheet.dismiss() },
                FrameLayout.LayoutParams(ui.dp(36), ui.dp(36), Gravity.END or Gravity.CENTER_VERTICAL).apply {
                    marginEnd = ui.dp(12)
                })
        }, ui.full(52))
        body.addView(list, ui.full(height))
        fun queuePill(symbol: Symbol, title: String, click: () -> Unit) = ui.row().apply {
            gravity = Gravity.CENTER
            background = ui.glassTouch(23)
            pressFeedback(.95f)
            isFocusable = true
            addView(IconView(activity, symbol, Palette.text).apply { iconSize = 18 },
                LinearLayout.LayoutParams(ui.dp(19), ui.dp(19)).apply { marginEnd = ui.dp(8) })
            addView(ui.line(title, 15, Palette.text, bold = true))
            setOnClickListener { click() }
        }
        val saveButton = queuePill(Symbol.PLAYLIST_ADD, "В плейлист") {
            val tracks = (0 until player.mediaItemCount).mapNotNull { QueueItems.track(player.getMediaItemAt(it)) }
            val defaultTitle = QueueItems.context(player.currentMediaItem).name.ifBlank { "Очередь" }
            activity.input("Сохранить очередь", defaultTitle, "Название плейлиста") { title ->
                activity.action {
                    val uid = store.requireUser().uid
                    val playlist = store.online { createPlaylist(uid, title) }
                    store.changeLocalPlaylist(playlist)
                    store.editPlaylistTracks(playlist, tracks)
                    activity.toast("Очередь сохранена")
                }
            }
        }
        val clearButton = queuePill(Symbol.CLOSE, "Очистить") {
            val from = player.currentMediaItemIndex + 1
            if (from < player.mediaItemCount) {
                player.removeMediaItems(from, player.mediaItemCount)
                adapter.notifyDataSetChanged()
            }
        }
        syncQueueActions = {
            val hasUpcoming = player.currentMediaItemIndex + 1 < player.mediaItemCount
            clearButton.isEnabled = hasUpcoming
            clearButton.alpha = if (hasUpcoming) 1f else .4f
        }
        syncQueueActions()
        body.addView(ui.row().apply {
            setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(12))
            addView(saveButton, LinearLayout.LayoutParams(0, ui.dp(46), 1f).apply { marginEnd = ui.dp(10) })
            addView(clearButton, LinearLayout.LayoutParams(0, ui.dp(46), 1f))
        }, ui.full())
        sheet.show()
        sheet.window?.setLayout(-1, -2)
        dialog = sheet
        list.setSelectionFromTop(player.currentMediaItemIndex.coerceAtLeast(0), (ui.dp(height) / 2 - ui.dp(29)).coerceAtLeast(0))
        sheet.setOnDismissListener {
            list.clearDrag()
            queueAdapter = null
            if (dialog == sheet) dialog = null
        }
    }

    private fun queueMenu(position: Int) {
        val player = player ?: return
        if (position !in 0 until player.mediaItemCount) return
        val track = QueueItems.track(player.getMediaItemAt(position)) ?: return
        val commands = buildList<Pair<String, Int?>> {
            if (position > 0) add("Выше" to position - 1)
            if (position < player.mediaItemCount - 1) add("Ниже" to position + 1)
            if (position != player.currentMediaItemIndex) add("Убрать из очереди" to null)
        }
        if (commands.isEmpty()) return
        activity.choose(track.title, commands.map { it.first }) { index ->
            if (position !in 0 until player.mediaItemCount || player.getMediaItemAt(position).mediaId != track.id) {
                activity.toast("Очередь обновилась")
                return@choose
            }
            val target = commands[index].second
            if (target == null) player.removeMediaItem(position)
            else if (target in 0 until player.mediaItemCount) player.moveMediaItem(position, target)
        }
    }

    private fun sleepTimer() {
        dialog?.dismiss()
        dialog = SleepSheet(activity).show { closed ->
            if (dialog === closed) dialog = null
            updateSleepButton()
        }
    }

    fun dismiss() {
        lyricScroll.removeCallbacks(endReading)
        reveal?.cancel()
        quickScene?.let { stage.removeView(it) }
        quickScene = null
        syncDialog?.dismiss()
        sharedJob?.cancel()
        stopRhythm()
        bufferRing.buffering = false
        lyricJob?.cancel()
        lyricMotion?.let { motion -> lyricMotion = null; motion.cancel() }
        scrollAnimator?.cancel()
        toneAnimator?.cancel()
        seek.stopMotion()
        dialog?.dismiss()
    }
}
