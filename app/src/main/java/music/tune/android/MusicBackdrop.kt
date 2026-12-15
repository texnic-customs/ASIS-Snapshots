package music.tune.android

import android.content.Context
import android.content.SharedPreferences
import android.view.View
import android.widget.FrameLayout

/** Keep the image when motion changes, and suspend the covered scene during playback. */
internal class MusicBackdrop(context: Context, private val prefs: SharedPreferences) :
    FrameLayout(context), SharedPreferences.OnSharedPreferenceChangeListener {
    private var effects: ThemeEffectsView? = null
    var bottomSpace = (resources.displayMetrics.density * 148).toInt()
        set(value) {
            field = value
            effects?.dockInsetPx = value
        }
    var covered = false
        set(value) {
            field = value
            effects?.covered = value
        }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        addView(AsisThemes.background(context, prefs), LayoutParams(-1, -1))
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        prefs.registerOnSharedPreferenceChangeListener(this)
        sync()
    }

    override fun onDetachedFromWindow() {
        prefs.unregisterOnSharedPreferenceChangeListener(this)
        super.onDetachedFromWindow()
    }

    override fun onSharedPreferenceChanged(shared: SharedPreferences, key: String?) {
        if (key == null || key == AsisThemes.KEY || key == AsisThemes.KEY_MOTION) sync()
    }

    private fun sync() {
        effects?.let { removeView(it) }
        effects = null
        val id = AsisThemes.selected(prefs)
        if (id == AsisThemes.STANDARD) return
        effects = ThemeEffectsView(context, id, AsisThemes.motion(prefs)).also {
            it.dockInsetPx = bottomSpace
            it.covered = covered
            addView(it, LayoutParams(-1, -1))
        }
    }
}

internal fun View.decorateForWinter(prefs: SharedPreferences) {
    if (AsisThemes.selected(prefs) != "winter") return
    val tree = WinterTreeDrawable(context)
    overlay.add(tree)
    addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        val size = minOf(width / 3, height / 3, tree.intrinsicHeight)
        val right = width - width / 16
        val top = height / 20
        tree.setBounds(right - size, top, right, top + size)
    }
}
