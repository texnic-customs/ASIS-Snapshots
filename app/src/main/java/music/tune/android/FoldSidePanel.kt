package music.tune.android

import android.animation.ValueAnimator
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import androidx.media3.common.Player

/** On the inner display the cover, transport and current track stay on the left.
 * The queue shares its pane with lyrics, loaded only after explicit selection. */
internal class FoldSidePanel(
    private val activity: MainActivity,
    private val ui: TuneUi,
    private val lyricPane: FrameLayout,
    toggleLyrics: () -> Unit,
    showQueue: () -> Unit,
    hidePanel: () -> Unit
) {
    private var showingLyrics = false
    private val tabs = listOf("Далее", "Текст").mapIndexed { i, label ->
        ui.line(label, 17, bold = true).apply {
            gravity = Gravity.CENTER
            typeface = ui.display
            isFocusable = true
            pressFeedback(.94f)
            setOnClickListener { if ((i == 1) != showingLyrics) toggleLyrics() }
        }
    }
    private val empty = ui.text("В очереди пока нет треков", 16, Palette.muted).apply {
        gravity = Gravity.CENTER
        setPadding(ui.dp(14), 0, ui.dp(14), 0)
    }
    private val adapter = object : BaseAdapter() {
        var rows: List<Pair<Int, Track>> = emptyList()

        override fun getCount() = rows.size
        override fun getItem(position: Int) = rows[position]
        override fun getItemId(position: Int) = getItem(position).first.toLong()
        override fun getView(position: Int, recycled: View?, parent: ViewGroup): View {
            val item = getItem(position)
            val row = recycled?.tag as? NextRow ?: NextRow()
            row.bind(item.first, item.second)
            return row.root
        }
    }
    private val queue = ListView(activity).apply {
        divider = null
        selector = ColorDrawable(Color.TRANSPARENT)
        isVerticalScrollBarEnabled = false
        setPadding(0, ui.dp(4), 0, ui.dp(20))
        clipToPadding = false
        adapter = this@FoldSidePanel.adapter
        emptyView = empty
    }
    private val queueGroup = FrameLayout(activity).apply {
        addView(queue, FrameLayout.LayoutParams(-1, -1))
        addView(empty, FrameLayout.LayoutParams(-1, -1))
    }
    val root = ui.column().apply {
        setPadding(ui.dp(10), 0, ui.dp(14), ui.dp(10))
        addView(ui.row().apply {
            tabs.forEach { addView(it, LinearLayout.LayoutParams(0, ui.dp(40), 1f)) }
            addView(ui.icon(Symbol.QUEUE, "Управлять очередью", click = showQueue).apply {
                iconSize = 21
            }, LinearLayout.LayoutParams(ui.dp(46), ui.dp(46)))
            addView(ui.icon(Symbol.CLOSE, "Скрыть панель «Далее» и «Текст»", click = hidePanel).apply {
                iconSize = 20
                tint = Color.WHITE
            }, LinearLayout.LayoutParams(ui.dp(46), ui.dp(46)))
        }, ui.full(48))
        addView(ui.space(6))
        addView(FrameLayout(activity).apply {
            background = ui.shape(0x63060606, 14)
            clipToOutline = true
            addView(queueGroup, FrameLayout.LayoutParams(-1, -1))
            addView(lyricPane, FrameLayout.LayoutParams(-1, -1))
        }, LinearLayout.LayoutParams(-1, 0, 1f))
        updateTabs()
    }
    private fun updateTabs() {
        tabs.forEachIndexed { i, tab ->
            val selected = (i == 1) == showingLyrics
            tab.isSelected = selected
            tab.setTextColor(if (selected) Palette.accent else 0xcaffffff.toInt())
            tab.background = ui.touch(if (selected) AppAccents.tint(0x17) else Color.TRANSPARENT, 9)
        }
    }

    fun showLyrics(show: Boolean) {
        showingLyrics = show
        updateTabs()
        queueGroup.visibility = if (show) View.GONE else View.VISIBLE
        lyricPane.visibility = if (show) View.VISIBLE else View.GONE
        val incoming = if (show) lyricPane else queueGroup
        incoming.animate().cancel()
        if (ValueAnimator.areAnimatorsEnabled()) {
            incoming.alpha = .1f
            incoming.translationY = ui.dp(6).toFloat()
            incoming.animate().alpha(1f).translationY(0f).setDuration(190).start()
        } else {
            incoming.alpha = 1f
            incoming.translationY = 0f
        }
    }

    private var previousTimeline: androidx.media3.common.Timeline? = null
    private var previousIndex = -1
    private var previousShuffle = false
    private var previousRepeat = Player.REPEAT_MODE_OFF

    fun updateRemote(remote: PcRemoteState) {
        val rows = remote.upcoming.mapIndexed { i, t -> (i + 1) to t }
        if (adapter.rows == rows && previousTimeline == null) return
        previousTimeline = null
        adapter.rows = rows
        empty.text = "На ПК пока нет следующих треков"
        adapter.notifyDataSetChanged()
        queue.setSelection(0)
    }

    fun update(player: Player) {
        val timeline = player.currentTimeline
        val index = player.currentMediaItemIndex
        val shuffle = player.shuffleModeEnabled
        val repeat = player.repeatMode
        if (timeline === previousTimeline && index == previousIndex &&
            shuffle == previousShuffle && repeat == previousRepeat) return
        val changedTrack = index != previousIndex
        previousTimeline = timeline
        previousIndex = index
        previousShuffle = shuffle
        previousRepeat = repeat
        // Mirror Media3 order, including shuffle and wraparound, with no duplicates.
        adapter.rows = buildList {
            var cursor = index
            val seen = mutableSetOf(index)
            while (cursor in 0 until timeline.windowCount && size < 48 && repeat != Player.REPEAT_MODE_ONE) {
                cursor = timeline.getNextWindowIndex(cursor, repeat, shuffle)
                if (cursor !in 0 until player.mediaItemCount || !seen.add(cursor)) break
                QueueItems.track(player.getMediaItemAt(cursor))?.let { add(cursor to it) }
            }
        }
        empty.text = if (repeat == Player.REPEAT_MODE_ONE) "Включён повтор трека" else "В очереди пока нет треков"
        adapter.notifyDataSetChanged()
        if (changedTrack) queue.setSelection(0)
    }

    private inner class NextRow {
        private val cover = ui.art(null, 100, corner = 5)
        private val name = TrackTitle(ui, 15, badgeSize = 12, onDark = true)
        private val artist = ui.line("", 13, 0xbfffffff.toInt())
        private var item: Track? = null
        private var position = -1
        val root = ui.row().apply {
            tag = this@NextRow
            minimumHeight = ui.dp(66)
            setPadding(ui.dp(12), ui.dp(6), 0, ui.dp(6))
            background = ui.touch()
            isFocusable = true
            pressFeedback(.975f)
            addView(cover, LinearLayout.LayoutParams(ui.dp(46), ui.dp(46)))
            addView(ui.column().apply {
                addView(name, ui.full())
                addView(ui.space(3))
                addView(artist, ui.full())
            }, ui.weight().apply { marginStart = ui.dp(12) })
            addView(ui.icon(Symbol.MORE, "Действия с треком") {
                item?.let { activity.trackMenu(it) }
            }.apply { iconSize = 18 })
            setOnClickListener {
                activity.displayedPc?.let { pc ->
                    if (!activity.store.pcRemote.jump(pc.trackId, position, item?.id.orEmpty())) activity.toast("Очередь на ПК изменилась")
                    return@setOnClickListener
                }
                val controller = activity.controller ?: return@setOnClickListener
                if (position in 0 until controller.mediaItemCount && controller.getMediaItemAt(position).mediaId == item?.id) {
                    controller.seekToDefaultPosition(position)
                    controller.play()
                } else update(controller)
            }
        }

        fun bind(index: Int, value: Track) {
            position = index
            item = value
            cover.bind(value.cover, 100)
            name.bind(value)
            artist.text = value.artistText
        }
    }
}
