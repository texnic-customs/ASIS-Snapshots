package music.tune.android

import android.animation.ValueAnimator
import android.graphics.Color
import android.graphics.Rect
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.core.view.doOnNextLayout
import androidx.core.widget.doAfterTextChanged

/** The search results are links to live controls, never copies of switches. */
internal class SettingsDirectory(
    private val ui: TuneUi,
    private val expanded: MutableSet<String>,
    private val scroll: ScrollView,
    private val host: LinearLayout,
    private val keyboard: InputMethodManager
) {
    private class Result(val key: PreferenceSearch, val show: () -> Unit)
    private val index = ArrayList<Result>()
    private val results = ui.column()
    private val sheet = ScrollView(ui.context).apply {
        isVerticalScrollBarEnabled = false
        addView(results)
        visibility = View.GONE
    }
    private val field = EditText(ui.context).apply {
        hint = "Поиск по настройкам"
        contentDescription = hint
        textSize = 16f
        setTextColor(ui.palette.text)
        setHintTextColor(ui.palette.muted)
        setSingleLine()
        setPadding(ui.dp(12), 0, ui.dp(8), 0)
        background = ui.shape(ui.palette.panel, 12)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        doAfterTextChanged { filter() }
        setOnEditorActionListener { _, action, _ ->
            if (action != EditorInfo.IME_ACTION_SEARCH) return@setOnEditorActionListener false
            keyboard.hideSoftInputFromWindow(windowToken, 0)
            if (results.childCount == 1) results.getChildAt(0).performClick()
            true
        }
    }
    private val search = ui.row().apply {
        visibility = View.GONE
        setPadding(0, 0, ui.dp(6), 0)
        addView(field, LinearLayout.LayoutParams(0, ui.dp(42), 1f))
        addView(ui.glassCircleIcon(Symbol.CLOSE, "Очистить поиск", 38, 16) {
            if (field.text.isNullOrEmpty()) close() else field.text.clear()
        }, LinearLayout.LayoutParams(ui.dp(38),ui.dp(38)).apply { marginStart = ui.dp(6) })
    }
    private fun openSearch() {
        search.visibility = View.VISIBLE
        sheet.visibility = View.VISIBLE
        scroll.visibility = View.GONE
        headerTitle.visibility = View.GONE
        searchButton.visibility = View.GONE
        filter()
        field.requestFocus()
        field.post { if (field.isShown) keyboard.showSoftInput(field, InputMethodManager.SHOW_IMPLICIT) }
    }
    private lateinit var headerTitle: View
    private val searchButton = ui.glassCircleIcon(Symbol.SEARCH, "Поиск по настройкам", 40, 18, click = ::openSearch)

    fun install(header: FrameLayout) {
        headerTitle = header.getChildAt(0)
        header.addView(searchButton, FrameLayout.LayoutParams(ui.dp(40), ui.dp(40), Gravity.END or Gravity.CENTER_VERTICAL)
            .apply { marginEnd = ui.dp(10) })
        header.addView(search, FrameLayout.LayoutParams(-1, -1).apply { marginStart = ui.dp(56) })
        host.addView(sheet, LinearLayout.LayoutParams(-1, 0, 1f))
    }

    fun bottomPadding(pixels: Int) = results.setPadding(0, ui.dp(6), 0, pixels)

    fun close(): Boolean {
        if (search.visibility != View.VISIBLE) return false
        keyboard.hideSoftInputFromWindow(field.windowToken, 0)
        field.clearFocus()
        sheet.visibility = View.GONE
        search.visibility = View.GONE
        scroll.visibility = View.VISIBLE
        headerTitle.visibility = View.VISIBLE
        searchButton.visibility = View.VISIBLE
        field.text.clear()
        results.removeAllViews()
        return true
    }

    fun showSection(title: String) { index.firstOrNull { it.key.title == title && it.key.section.isEmpty() }?.show?.invoke() }

    fun begin() = index.clear()
    fun finish() { if (sheet.isShown) filter() }

    private fun filter() {
        if (sheet.visibility != View.VISIBLE) return
        val terms = PreferenceSearch.words(field.text.toString())
        val matches = index.mapNotNull { item ->
            val rank = item.key.rank(terms)
            if (rank < 0 || terms.isEmpty() && item.key.section.isNotEmpty()) null else rank to item
        }.sortedBy { it.first }
        results.removeAllViews()
        sheet.scrollTo(0, 0)
        if (matches.isEmpty()) {
            results.addView(ui.text("Ничего не найдено", 16, ui.palette.muted).apply {
                setPadding(ui.dp(22),ui.dp(24),ui.dp(22),ui.dp(12))
                gravity = Gravity.CENTER
            },ui.full())
        }
        for ((_, entry) in matches) {
            results.addView(ui.row().apply {
                minimumHeight = ui.dp(54)
                setPadding(ui.dp(22), ui.dp(10), ui.dp(22), ui.dp(10))
                background = ui.touch()
                isFocusable = true
                val key = entry.key
                addView(ui.column().apply {
                    addView(ui.text(key.title, 16, bold = true))
                    if (key.section.isNotEmpty()) addView(ui.text(key.section, 13, ui.palette.muted))
                },ui.weight())
                addView(IconView(context, Symbol.CHEVRON_RIGHT, ui.palette.muted).apply { iconSize = 15 },
                    LinearLayout.LayoutParams(ui.dp(24),ui.dp(24)))
                setOnClickListener { close(); entry.show() }
            },ui.full())
        }
    }

    private fun reveal(header: View, content: View) {
        scroll.doOnNextLayout {
            if (!content.isShown || !header.isShown) return@doOnNextLayout
            val rect = Rect(0, 0, header.width, header.height)
            scroll.offsetDescendantRectToMyCoords(header, rect)
            val lower = Rect(0, 0, content.width, content.height)
            scroll.offsetDescendantRectToMyCoords(content, lower)
            val viewport = scroll.height - scroll.paddingBottom - ui.dp(12)
            val end = minOf(lower.bottom, rect.top + viewport)
            val target = (end - viewport).coerceAtLeast(0)
            if (target > scroll.scrollY) {
                if (ValueAnimator.areAnimatorsEnabled()) scroll.smoothScrollTo(0, target)
                else scroll.scrollTo(0,target)
            }
        }
        scroll.requestLayout()
    }

    private fun focus(view: View) {
        // Keyboard dismissal can resize the viewport. Measure the target again
        // after expanding its card. Keep the mini player below the result.
        scroll.doOnNextLayout {
            if (!view.isShown) return@doOnNextLayout
            val rect = Rect(0, 0, view.width, view.height)
            scroll.offsetDescendantRectToMyCoords(view, rect)
            val available = (scroll.height - scroll.paddingBottom).coerceAtLeast(ui.dp(120))
            scroll.scrollTo(0, (rect.top - available / 4).coerceAtLeast(0))
            val highlight = ui.shape(ui.palette.accent, 10)
            view.foreground = highlight
            highlight.alpha = 64
            val clear = Runnable { if (view.foreground === highlight) view.foreground = null }
            view.postDelayed(clear, 1200)
            if (ValueAnimator.areAnimatorsEnabled()) ValueAnimator.ofInt(64,0).apply {
                startDelay = 330
                duration = 800
                addUpdateListener { highlight.alpha = it.animatedValue as Int }
                start()
            }
        }
        scroll.requestLayout()
    }

    fun section(title: String, icon: Symbol, summary: String, info: String = "",
                notice: String = "", keywords: String = "", content: SettingsGroup.() -> Unit): View {
        val group = SettingsGroup(ui, "", "").apply(content)
        val card = group.view.apply { setPadding(0, 0, 0, 0) }
        val stack = ui.column().apply { setPadding(ui.dp(16),ui.dp(8),ui.dp(16),0) }
        val panel = ui.column().apply {
            background = ui.shape(if (ui.palette.light) Color.WHITE else ui.palette.panel, 14)
            clipToOutline = true
        }
        val arrow = IconView(ui.context, Symbol.CHEVRON_RIGHT, ui.palette.muted).apply { iconSize = 15 }
        val detail = ui.text(info,14,ui.palette.muted).apply {
            setPadding(ui.dp(16),ui.dp(2),ui.dp(16),ui.dp(14))
            setLineSpacing(ui.dp(2).toFloat(),1f)
            visibility = View.GONE
        }
        val top = ui.row().apply { minimumHeight = ui.dp(64) }
        val heading = ui.row().apply {
            minimumHeight = ui.dp(64)
            setPadding(ui.dp(14),ui.dp(10),ui.dp(10),ui.dp(10))
            addView(IconView(context,icon,ui.palette.accentText).apply { iconSize = 21 },
                LinearLayout.LayoutParams(ui.dp(24),ui.dp(24)).apply { marginEnd = ui.dp(12) })
            addView(ui.column().apply {
                addView(ui.text(title,16,bold=true))
                addView(ui.text(summary,13,ui.palette.muted).apply {
                    maxLines = 2
                    ellipsize = android.text.TextUtils.TruncateAt.END
                })
            },ui.weight())
            isFocusable = true
            background = ui.touch()
        }
        val body = ui.column().apply {
            if (notice.isNotEmpty()) addView(ui.text(notice,13,ui.palette.muted).apply {
                setPadding(ui.dp(16),0,ui.dp(16),ui.dp(10))
            },ui.full())
            addView(card,ui.full())
        }
        fun expand(value: Boolean, animated: Boolean = false) {
            if (value) expanded.add(title) else expanded.remove(title)
            body.visibility = if (value) View.VISIBLE else View.GONE
            heading.contentDescription = title + if (value) ", свернуть" else ", развернуть"
            val target = if (value) 90f else 0f
            arrow.animate().cancel()
            body.animate().cancel()
            if (animated && ValueAnimator.areAnimatorsEnabled()) {
                arrow.animate().rotation(target).setDuration(160).start()
                if (value) {
                    body.alpha = .65f
                    body.translationY = -ui.dp(5).toFloat()
                    body.animate().alpha(1f).translationY(0f).setDuration(180).start()
                }
            } else {
                arrow.rotation = target
                body.alpha = 1f
                body.translationY = 0f
            }
        }
        heading.addView(arrow, LinearLayout.LayoutParams(ui.dp(22),ui.dp(24)))
        heading.setOnClickListener {
            val opening = title !in expanded
            expand(opening, true)
            if (!opening) detail.visibility = View.GONE
            if (opening) reveal(top, body)
        }
        top.addView(heading,ui.weight())
        if (info.isNotBlank()) {
            top.addView(ui.text("ⓘ",20,ui.palette.muted).apply {
                gravity = Gravity.CENTER
                contentDescription = "Подробнее о разделе $title"
                background = ui.touch()
                isFocusable = true
                setOnClickListener {
                    detail.visibility = if (detail.visibility == View.GONE) View.VISIBLE else View.GONE
                    if (detail.visibility == View.VISIBLE) reveal(top, detail)
                }
            },LinearLayout.LayoutParams(ui.dp(48),ui.dp(52)))
        }
        expand(title in expanded)
        panel.addView(top,ui.full())
        panel.addView(detail,ui.full())
        panel.addView(body,ui.full())
        stack.addView(panel,ui.full())
        index += Result(PreferenceSearch(title, "", keywords)) { expand(true); focus(top) }
        group.entries.forEach { row ->
            index += Result(PreferenceSearch(row.title, title, row.keywords)) {
                expand(true)
                focus(row.view)
            }
        }
        return stack
    }
}
