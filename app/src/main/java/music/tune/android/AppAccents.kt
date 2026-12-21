package music.tune.android

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.core.graphics.ColorUtils

internal object AppAccents {
    data class Option(val name: String, val color: Int, val paper: Int, val style: Int, val lightStyle: Int, val fill: Int = color)
    val choices = listOf(
        Option("Неон", 0xffFF2885.toInt(), 0xffDB2272.toInt(), R.style.AccentPink, R.style.PaperPink),
        Option("Жёлтый", 0xffFFDB37.toInt(), 0xff87741D.toInt(), R.style.AccentGold, R.style.PaperGold),
        Option("Малина", 0xffFF5067.toInt(), 0xffCF4154.toInt(), R.style.AccentBerry, R.style.PaperBerry),
        Option("Апельсин", 0xffFF983F.toInt(), 0xffA76429.toInt(), R.style.AccentOrange, R.style.PaperOrange),
        Option("Лайм", 0xffC0F556.toInt(), 0xff637E2C.toInt(), R.style.AccentLime, R.style.PaperLime),
        Option("Мята", 0xff48E99B.toInt(), 0xff298357.toInt(), R.style.AccentMint, R.style.PaperMint),
        Option("Бирюза", 0xff53E1DA.toInt(), 0xff2F7F7B.toInt(), R.style.AccentIce, R.style.PaperIce),
        Option("Голубой", 0xff68AFFF.toInt(), 0xff4878AF.toInt(), R.style.AccentBlue, R.style.PaperBlue),
        Option("Сирень", 0xffBC96FF.toInt(), 0xff8167AF.toInt(), R.style.AccentIris, R.style.PaperIris),
        Option("Белый", 0xffF5F5F5.toInt(), 0xff737373.toInt(), R.style.AccentSilver, R.style.PaperSilver),
    )
    @Volatile var current = choices.first()
        private set
    var base = current
        private set
    fun select(color: Int) {
        base = choices.firstOrNull { it.color == color } ?: choices.first()
        current = base
    }
    // Views in dialogs and recycled pages do not belong to the activity root.
    // Keep only weak keys and notify subscribers without rebuilding view trees.
    interface Listener { fun paletteChanged() }
    private val listeners = java.util.WeakHashMap<Listener, Unit>()
    fun observe(listener: Listener) { listeners[listener] = Unit }
    fun show(option: Option) {
        if (option == current) return
        current = option
        for (listener in listeners.keys) listener.paletteChanged()
    }
    fun tint(alpha: Int) = ColorUtils.setAlphaComponent(current.color, alpha)
}

internal fun TuneUi.appearanceSampleBackground(color: Int) = GradientDrawable(GradientDrawable.Orientation.TL_BR,
    intArrayOf(ColorUtils.blendARGB(Color.BLACK, color, .43f), 0xff171418.toInt(), Color.BLACK)
).apply { cornerRadius = dp(17).toFloat() }

internal fun MainActivity.chooseAccent(profile: String? = null, applyColor: (Int) -> Unit) {
    val body = ui.column().apply { setPadding(ui.dp(16), ui.dp(20), ui.dp(16), ui.dp(22)) }
    val sheet = bottomSheet(body)
    val title = ui.line(if (profile == null) "Цвет приложения" else "Цвет устройства", 22, bold = true)
    body.addView(title)
    body.addView(ui.space(16))
    var draft = profile?.let { key ->
        val saved = store.preferences.getInt("$key:color", 0)
        AppAccents.choices.firstOrNull { it.color == saved }
    } ?: AppAccents.base
    val label = ui.line("", 20, Color.WHITE, true)
    val demo = IconView(this, Symbol.PLAY, Color.BLACK).apply { iconSize = 21 }
    val heart = IconView(this, Symbol.HEART_FILLED, draft.color, followAccent = false).apply { iconSize = 26 }
    val sample = TrackScalePreview(ui, TrackScale.from(store.preferences.getString("progressMotion", null)))
    val preview = ui.column().apply {
        setPadding(0, ui.dp(12), 0, ui.dp(6))
        addView(ui.row().apply {
            setPadding(ui.dp(16), 0, ui.dp(14), 0)
            addView(demo, LinearLayout.LayoutParams(ui.dp(40), ui.dp(40)))
            addView(label, ui.weight().apply { marginStart = ui.dp(12) })
            addView(heart, LinearLayout.LayoutParams(ui.dp(36), ui.dp(36)))
        }, ui.full())
        addView(sample, ui.full(32))
    }
    body.addView(preview, ui.full())
    body.addView(ui.space(12))
    val dots = mutableListOf<View>()
    val applyButton = ui.line("Применить", 17, Color.BLACK, true).apply {
        gravity = Gravity.CENTER
        pressFeedback()
        isFocusable = true
        setOnClickListener {
            sheet.dismiss()
            if (profile != null || draft != AppAccents.base) applyColor(draft.color)
        }
    }
    fun refresh() {
        preview.background = ui.appearanceSampleBackground(draft.color)
        sample.accent = draft.color
        demo.background = ui.shape(draft.color, 24, followAccent = false)
        heart.tint = draft.color
        heart.invalidate()
        label.text = draft.name
        applyButton.background = ui.touch(draft.color, 26, followAccent = false)
        dots.forEachIndexed { i, check ->
            check.visibility = if (AppAccents.choices[i] == draft) View.VISIBLE else View.INVISIBLE
            (check.parent as View).isSelected = check.visibility == View.VISIBLE
        }
    }
    for (group in AppAccents.choices.chunked(5)) {
        body.addView(ui.row().apply {
            for (choice in group) {
                addView(FrameLayout(context).apply {
                    val mark = IconView(context, Symbol.CHECK, Color.BLACK).apply { iconSize = 18 }
                    dots += mark
                    addView(View(context).apply {
                        background = ui.shape(choice.color, 22, followAccent = false).apply { setStroke(ui.dp(1), 0x1c808080) }
                    }, FrameLayout.LayoutParams(ui.dp(40), ui.dp(40), Gravity.CENTER))
                    addView(mark, FrameLayout.LayoutParams(ui.dp(30), ui.dp(30), Gravity.CENTER))
                    contentDescription = choice.name
                    isFocusable = true
                    pressFeedback(.88f)
                    setOnClickListener { draft = choice; refresh() }
                }, LinearLayout.LayoutParams(0, ui.dp(56), 1f))
            }
        }, ui.full())
    }
    body.addView(ui.space(14))
    if (profile != null) body.addView(ui.button("Как в приложении") {
        sheet.dismiss()
        applyColor(0)
    }, ui.full(48))
    body.addView(applyButton, ui.full(50))
    refresh()
    sheet.show()
    sheet.window?.setLayout(minOf(resources.displayMetrics.widthPixels, ui.dp(510)), -2)
}
