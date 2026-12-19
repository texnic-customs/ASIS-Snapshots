package music.tune.android

import android.content.Context
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.BitmapDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Switch
import androidx.core.graphics.ColorUtils
import coil.imageLoader
import coil.request.CachePolicy
import coil.request.Disposable
import coil.request.ImageRequest
import coil.size.Precision
import coil.size.Scale

internal data class AsisTheme(
    val id: String,
    val name: String,
    val accent: Int,
    val focusX: Float = .5f,
    val focusY: Float = .5f,
)

internal object AsisThemes {
    const val STANDARD = "standard"
    const val KEY = "asisTheme"
    const val KEY_MOTION = "asisThemeMotion"
    const val KEY_DIM = "asisThemeDim"

    val all = listOf(
        AsisTheme(STANDARD, "Стандартная", 0xffff2885.toInt()),
        AsisTheme("eclipse", "Красная луна", 0xffff2885.toInt(), .65f, .15f),
        AsisTheme("winter", "Новый год", 0xff9de9ff.toInt(), .66f, .42f),
        AsisTheme("orbit", "Лунный кот", 0xffffce77.toInt(), .5f, .27f),
        AsisTheme("akane", "Аканэ Курокава", 0xffbb91ff.toInt(), .73f, .34f),
        AsisTheme("sakura", "Ночная сакура", 0xffff97be.toInt(), .68f, .45f),
        AsisTheme("aquarium", "Aquarium", 0xff87f8df.toInt(), .40f, .50f),
        AsisTheme("freeze", "Everything Will Freeze", 0xffdddddd.toInt(), .50f, .42f),
        AsisTheme("kokou", "Kokou no Sousei", 0xffbdccda.toInt(), .50f, .38f),
        AsisTheme("knights", "Night of Knights", 0xffff5379.toInt(), .75f, .25f),
    )

    fun find(id: String?) = all.firstOrNull { it.id == id } ?: all.first()
    fun current(prefs: SharedPreferences) = find(prefs.getString(KEY, STANDARD))
    fun selected(prefs: SharedPreferences) = current(prefs).id
    fun motion(prefs: SharedPreferences) = prefs.getBoolean(KEY_MOTION, true)
    fun dim(prefs: SharedPreferences) = prefs.getInt(KEY_DIM, 50).coerceIn(0, 100)

    fun select(prefs: SharedPreferences, id: String) =
        prefs.edit().putString(KEY, find(id).id).apply()

    fun setMotion(prefs: SharedPreferences, enabled: Boolean) =
        prefs.edit().putBoolean(KEY_MOTION, enabled).apply()

    fun setDim(prefs: SharedPreferences, value: Int) =
        prefs.edit().putInt(KEY_DIM, value.coerceIn(0, 100)).apply()

    fun background(context: Context, prefs: SharedPreferences): View =
        ThemeArtwork(context, current(prefs), prefs)

    fun gallery(ui: TuneUi, prefs: SharedPreferences, onThemeSelected: (String) -> Unit) =
        ThemeGallery(ui, prefs, onThemeSelected)
}

// Shift the crimson sky toward the ASIS accent without tinting the neutral highlights.
internal fun AsisTheme.artworkFilter() = if (id == "eclipse") ColorMatrixColorFilter(floatArrayOf(
    1f, 0f, 0f, 0f, 5f,
    .12f, .88f, 0f, 0f, 1f,
    .46f, 0f, .54f, 0f, 9f,
    0f, 0f, 0f, 1f, 0f,
)) else null

/** The app's Coil cache is shared across screens. Cards never request a full-size image. */
private class ThemeArtwork(
    context: Context,
    private var theme: AsisTheme,
    private val prefs: SharedPreferences? = null,
) : View(context), SharedPreferences.OnSharedPreferenceChangeListener {
    private val preview = prefs == null
    private val bounds = RectF()
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val shade = Paint()
    private var image: Bitmap? = null
    private var request: Disposable? = null
    private var shadePercent = if (prefs == null) 0 else AsisThemes.dim(prefs)

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        prefs?.let {
            it.registerOnSharedPreferenceChangeListener(this)
            theme = AsisThemes.current(it)
            setDim(AsisThemes.dim(it))
        }
        load()
    }

    override fun onDetachedFromWindow() {
        prefs?.unregisterOnSharedPreferenceChangeListener(this)
        request?.dispose()
        request = null
        image = null
        super.onDetachedFromWindow()
    }

    override fun onSharedPreferenceChanged(prefs: SharedPreferences, key: String?) {
        if (key == null || key == AsisThemes.KEY_DIM) setDim(AsisThemes.dim(prefs))
        if (key == null || key == AsisThemes.KEY) {
            val next = AsisThemes.current(prefs)
            if (next != theme) {
                theme = next
                load()
            }
        }
    }

    private fun load() {
        request?.dispose()
        request = null
        image = null
        invalidate()
        val id = theme.id
        paint.colorFilter = theme.artworkFilter()
        if (id == AsisThemes.STANDARD) return
        val app = context.applicationContext
        val size = if (preview) 512 else 1920
        val builder = ImageRequest.Builder(app)
            .data("file:///android_asset/themes/$id.webp")
            .size(size).scale(Scale.FIT)
            .precision(if (preview) Precision.EXACT else Precision.INEXACT)
            .allowHardware(false)
            .memoryCacheKey("asis-theme/$id/$size")
            .diskCachePolicy(CachePolicy.DISABLED)
            .networkCachePolicy(CachePolicy.DISABLED)
            .target(onSuccess = { drawable ->
                if (isAttachedToWindow && theme.id == id) {
                    image = (drawable as? BitmapDrawable)?.bitmap
                    crop()
                    invalidate()
                }
            })
        request = app.imageLoader.enqueue(builder.build())
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        crop()
        gradient()
    }

    private fun crop() {
        val bitmap = image ?: return
        val w = width.toFloat()
        val h = height.toFloat()
        val scale = maxOf(w / bitmap.width, h / bitmap.height)
        val sw = maxOf(w, bitmap.width * scale)
        val sh = maxOf(h, bitmap.height * scale)
        val left = (w * .5f - sw * theme.focusX).coerceIn(w - sw, 0f)
        val top = (h * .42f - sh * theme.focusY).coerceIn(h - sh, 0f)
        bounds.set(left, top, left + sw, top + sh)
    }

    fun setDim(value: Int) {
        if (shadePercent == value) return
        shadePercent = value
        gradient()
        invalidate()
    }

    private fun gradient() {
        if (height <= 0) return
        fun black(base: Int) = Color.argb(base + (255 - base) * shadePercent / 100, 0, 0, 0)
        val colors = if (preview) {
            intArrayOf(black(24), black(0), black(220))
        } else {
            intArrayOf(black(125), black(16), black(180))
        }
        shade.shader = LinearGradient(0f, 0f, 0f, height.toFloat(), colors,
            floatArrayOf(0f, if (preview) .52f else .38f, 1f), Shader.TileMode.CLAMP)
    }

    override fun onDraw(canvas: Canvas) {
        if (theme.id == AsisThemes.STANDARD) return
        val bitmap = image
        if (bitmap == null) canvas.drawColor(ColorUtils.blendARGB(Color.BLACK, theme.accent, .18f))
        else canvas.drawBitmap(bitmap, null, bounds, paint)
        canvas.drawPaint(shade)
    }
}

internal class ThemeGallery(
    private val ui: TuneUi,
    private val prefs: SharedPreferences,
    onThemeSelected: (String) -> Unit,
) : LinearLayout(ui.context), SharedPreferences.OnSharedPreferenceChangeListener {
    private val strip = ui.row()
    private val scroll = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        clipToPadding = false
        setPadding(ui.dp(16), 0, ui.dp(16), 0)
        addView(strip)
    }
    private val cards: List<ThemeCard> = AsisThemes.all.map { theme ->
        ThemeCard(ui, theme).apply {
            setOnClickListener {
                if (theme.id != AsisThemes.selected(prefs)) {
                    AsisThemes.select(prefs, theme.id)
                    onThemeSelected(theme.id)
                }
                previewMotion(AsisThemes.motion(prefs))
            }
        }
    }
    private val motion = Switch(context).apply {
        contentDescription = "Движение фона"
        thumbTintList = ColorStateList.valueOf(Color.WHITE)
        trackTintList = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(ui.palette.accent, ui.palette.line)
        )
        setOnCheckedChangeListener { _, enabled ->
            if (enabled != AsisThemes.motion(prefs)) {
                AsisThemes.setMotion(prefs, enabled)
                cards.firstOrNull { it.isSelected }?.previewMotion(enabled)
            }
        }
    }
    private val value = ui.line("", 15, ui.palette.accentText, true).apply {
        fontFeatureSettings = "tnum"
    }
    val dim = SeekBar(context).apply {
        max = 100
        contentDescription = "Затемнение фона"
        progressTintList = ColorStateList.valueOf(ui.palette.accent)
        thumbTintList = progressTintList
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            private var dragging = false
            override fun onStartTrackingTouch(bar: SeekBar) { dragging = true }
            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                value.text = "$progress%"
                if (!fromUser) return
                if (dragging) cards.firstOrNull { it.isSelected }?.previewDim(progress)
                else AsisThemes.setDim(prefs, progress)
            }
            override fun onStopTrackingTouch(bar: SeekBar) {
                dragging = false
                AsisThemes.setDim(prefs, bar.progress)
            }
        })
    }
    private val controls = ui.column().apply {
        addView(ui.row().apply {
            setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(12))
            minimumHeight = ui.dp(54)
            addView(ui.text("Движение фона", 16), ui.weight())
            addView(motion)
            setOnClickListener { motion.toggle() }
        }, ui.full())
        addView(ui.row().apply {
            setPadding(ui.dp(16), 0, ui.dp(16), 0)
            addView(ui.text("Затемнение", 16), ui.weight())
            addView(value)
        }, ui.full())
        addView(dim, ui.full(48))
    }

    init {
        orientation = VERTICAL
        setPadding(0, ui.dp(14), 0, ui.dp(10))
        cards.forEachIndexed { index, card ->
            strip.addView(card, LayoutParams(ui.dp(148), ui.dp(172)).apply {
                if (index > 0) marginStart = ui.dp(10)
            })
        }
        addView(scroll, ui.full())
        addView(controls, ui.full())
        sync()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        prefs.registerOnSharedPreferenceChangeListener(this)
        sync()
        scroll.post {
            val active = cards.firstOrNull { it.isSelected } ?: return@post
            scroll.scrollTo(active.left + (active.width - scroll.width) / 2 + scroll.paddingLeft, 0)
        }
    }

    override fun onDetachedFromWindow() {
        prefs.unregisterOnSharedPreferenceChangeListener(this)
        super.onDetachedFromWindow()
    }

    override fun onSharedPreferenceChanged(prefs: SharedPreferences, key: String?) {
        when (key) {
            null, AsisThemes.KEY, AsisThemes.KEY_MOTION, AsisThemes.KEY_DIM -> sync()
        }
    }

    private fun sync() {
        val id = AsisThemes.selected(prefs)
        val shade = AsisThemes.dim(prefs)
        cards.forEach {
            val active = it.theme.id == id
            it.highlight(active)
            it.previewDim(if (active) shade else 0)
        }
        controls.visibility = if (id == AsisThemes.STANDARD) GONE else VISIBLE
        motion.isChecked = AsisThemes.motion(prefs)
        dim.progress = shade
        value.text = "${dim.progress}%"
    }
}

private class ThemeCard(private val ui: TuneUi, val theme: AsisTheme) : FrameLayout(ui.context) {
    private val art = if (theme.id == AsisThemes.STANDARD) null else ThemeArtwork(context, theme)
    private var effects: ThemeEffectsView? = null
    private val stopPreview = Runnable {
        effects?.let { removeView(it) }
        effects = null
    }
    private val check = IconView(context, Symbol.CHECK, Color.BLACK).apply {
        iconSize = 16
        background = ui.shape(ui.palette.accent, 16)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    init {
        background = ui.shape(Color.BLACK, 16)
        clipToOutline = true
        isFocusable = true
        contentDescription = theme.name
        if (art != null) {
            addView(art, LayoutParams(-1, -1))
        } else {
            addView(ImageView(context).apply {
                setImageResource(R.drawable.asis_mono)
                setColorFilter(ui.palette.accent)
            }, LayoutParams(ui.dp(112), ui.dp(112), Gravity.CENTER).apply {
                bottomMargin = ui.dp(25)
            })
        }
        addView(ui.text(theme.name, 16, Color.WHITE, true).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(ui.dp(12), 0, ui.dp(12), ui.dp(13))
            setShadowLayer(ui.dp(5).toFloat(), 0f, 1f, Color.BLACK)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LayoutParams(-1, -2, Gravity.BOTTOM))
        addView(check, LayoutParams(ui.dp(26), ui.dp(26), Gravity.END or Gravity.TOP).apply {
            topMargin = ui.dp(10)
            marginEnd = ui.dp(10)
        })
    }

    fun previewDim(percent: Int) { art?.setDim(percent) }

    // Use the same particles as the full scene, briefly and only for a tapped card.
    fun previewMotion(enabled: Boolean) {
        removeCallbacks(stopPreview)
        stopPreview.run()
        if (!enabled || !isSelected || art == null || !isShown ||
            (context as? MainActivity)?.playbackMotion?.enabled != true) return
        effects = ThemeEffectsView(context, theme.id, motion = true).also {
            it.dockInsetPx = 0
            addView(it, 1, LayoutParams(-1, -1))
        }
        postDelayed(stopPreview, 3_500L)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(stopPreview)
        stopPreview.run()
        super.onDetachedFromWindow()
    }

    fun highlight(active: Boolean) {
        if (isSelected == active && foreground != null) return
        if (!active && effects != null) previewMotion(false)
        isSelected = active
        check.visibility = if (active) VISIBLE else INVISIBLE
        foreground = ui.shape(Color.TRANSPARENT, 16).apply {
            if (active) setStroke(ui.dp(2), ui.palette.accent)
            else setStroke(ui.dp(1), 0x30ffffff)
        }
    }
}
