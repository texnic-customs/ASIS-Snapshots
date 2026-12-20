package music.tune.android

import android.os.Build
import android.view.Window
import android.view.WindowManager
import androidx.core.view.WindowCompat

// Some head units expose a newer SDK number than the window implementation.
// Keep the system defaults for unsupported styling. Secure flags stay mandatory.
internal fun configurePlayerWindow(window: Window) {
    webStep { WindowCompat.setDecorFitsSystemWindows(window, false) }
    if (Build.VERSION.SDK_INT >= 28) webStep {
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= 30) {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
    }
    if (Build.VERSION.SDK_INT >= 29) webStep {
        window.isStatusBarContrastEnforced = false
        window.isNavigationBarContrastEnforced = false
    }
}
