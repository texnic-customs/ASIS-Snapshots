package music.tune.android

import android.animation.ValueAnimator
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import androidx.core.content.ContextCompat

/** Battery saver can suppress ValueAnimator even with a nonzero user animation scale.
 * The seek indicator uses its own clock, with a slower cadence while saving power. */
internal fun progressFrameDelay(started: Boolean, scaleEnabled: Boolean, saving: Boolean, animatorsEnabled: Boolean): Long =
    when {
        !started || !scaleEnabled -> 0L
        saving -> 48L
        !animatorsEnabled -> 0L
        else -> 25L
    }

internal class PlaybackMotion(private val context: Context) {
    private val power = context.getSystemService(PowerManager::class.java)
    private val views = mutableSetOf<View>()
    private var started = false
    private var scaleEnabled = false
    private var saving = false
    val progressDelayMs: Long
        get() = progressFrameDelay(started, scaleEnabled, saving, ValueAnimator.areAnimatorsEnabled())
    var enabled = false
        private set

    private val powerChanges = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = refresh()
    }
    private val scaleChanges = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) = refresh()
    }

    fun start() {
        if (started) return
        started = true
        ContextCompat.registerReceiver(context, powerChanges, IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED)
        context.contentResolver.registerContentObserver(
            Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, scaleChanges,
        )
        refresh()
    }

    fun stop() {
        if (!started) return
        started = false
        context.unregisterReceiver(powerChanges)
        context.contentResolver.unregisterContentObserver(scaleChanges)
        refresh()
    }

    fun observe(view: View, ownLifecycle: Boolean = false) {
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) {
                if (ownLifecycle) start()
                views.add(view)
                view.invalidate()
            }

            override fun onViewDetachedFromWindow(view: View) {
                views.remove(view)
                if (ownLifecycle) stop()
            }
        })
    }

    private fun refresh() {
        val saver = started && power.isPowerSaveMode
        val animate = started &&
            Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f
        if (animate == scaleEnabled && saver == saving) return
        scaleEnabled = animate
        saving = saver
        enabled = animate && !saver
        for (view in views) view.invalidate()
    }

    companion object {
        // The watch has no phone activity. Bind its observer to the progress view itself.
        fun forProgress(view: View): PlaybackMotion {
            val shared = (view.context as? MainActivity)?.playbackMotion
            return (shared ?: PlaybackMotion(view.context)).also { it.observe(view, ownLifecycle = shared == null) }
        }
    }
}
