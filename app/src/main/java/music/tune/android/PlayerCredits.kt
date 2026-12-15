package music.tune.android

import android.annotation.SuppressLint
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout

internal data class PlayerCredits(val names: String, val destinations: List<Card>) {
    companion object {
        fun from(artists: List<Card>): PlayerCredits {
            val visible = artists.mapNotNull { artist ->
                val name = artist.title.trim().replace('\n', ' ').replace('\r', ' ')
                if (name.isEmpty()) null else artist.copy(title = name)
            }
            return PlayerCredits(
                names = visible.joinToString(", ") { it.title },
                destinations = visible.filter { it.id.isNotBlank() }.distinctBy { it.id }
            )
        }
    }
}

/**
 * The viewport fills the current metadata column. Its child always measures to
 * the natural width of the names and chevron together, even on a narrow cover
 * display. Updating the track also discards any in-flight fling on the old one.
 */
@SuppressLint("ViewConstructor")
internal class PlayerArtistLink(
    private val ui: TuneUi,
    private val geometry: PlayerGeometry,
    private val ink: Int,
    private val open: (Track) -> Unit
) : FrameLayout(ui.context) {
    private var trackId: String? = null
    private var artists: List<Card> = emptyList()
    private var scroller: HorizontalScrollView? = null

    val overflows: Boolean get() = scroller?.let {
        it.canScrollHorizontally(-1) || it.canScrollHorizontally(1)
    } == true

    fun bind(track: Track) {
        if (trackId == track.id && artists == track.artists) return
        trackId = track.id
        artists = track.artists
        val credits = PlayerCredits.from(artists)
        removeAllViews()
        scroller = null
        visibility = if (credits.names.isBlank()) View.GONE else View.VISIBLE
        if (visibility == View.GONE) return

        val row = ui.row().apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            minimumHeight = ui.dp(if (geometry.short) 28 else 34)
            val ratings = if (geometry.controlsWidth < 332) 84 else 96
            val chevron = if (credits.destinations.isEmpty()) 0 else 18
            val budget = ui.dp(geometry.controlsWidth - geometry.inset * 2 - ratings - chevron - 4)
            val size = if (geometry.compact) 15 else 16
            addView(ui.text(credits.names, size, ink).apply {
                typeface = ui.display
                // Keep pairs readable on the narrow Fold. Retain the natural-width
                // scroller for a longer cast, including very large system fonts.
                val full = paint.measureText(credits.names)
                if (full > budget && full * 13f / size < budget) {
                    setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, textSize * budget / full)
                } else if (full > budget && artists.size == 2 && credits.names.contains(", ")) {
                    text = credits.names.replaceFirst(", ", ",\n")
                    setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, if (geometry.compact) 13f else 14f)
                    maxLines = 2
                }
                ellipsize = null
            }, LinearLayout.LayoutParams(-2, -2))
            if (credits.destinations.isNotEmpty()) {
                addView(IconView(context, Symbol.CHEVRON_RIGHT, ink).apply {
                    iconSize = 14
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, LinearLayout.LayoutParams(ui.dp(16), ui.dp(18)).apply { marginStart = ui.dp(2) })
                tooltipText = if (credits.destinations.size == 1) "Перейти к исполнителю" else "Выбрать исполнителя"
                isFocusable = true
                contentDescription = credits.names
                setOnClickListener { open(track.copy(artists = credits.destinations)) }
            }
        }
        val strip = HorizontalScrollView(context).apply {
            isFillViewport = false
            isHorizontalScrollBarEnabled = false
            isHorizontalFadingEdgeEnabled = true
            setFadingEdgeLength(ui.dp(12))
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(row, FrameLayout.LayoutParams(-2, -2))
        }
        scroller = strip
        addView(strip, LayoutParams(-1, -2))
    }
}
