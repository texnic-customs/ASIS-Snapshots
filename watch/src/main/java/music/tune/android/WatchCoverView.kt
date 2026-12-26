package music.tune.android

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.widget.ImageView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import coil.ImageLoader
import coil.imageLoader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Coil's connectivity snapshot can lag when Wear switches between its phone proxy, Wi-Fi
 * and LTE. Let this request use the route provided by the OS, with a bounded retry. */
internal class WatchCoverView(context: Context, private val tone: (Int) -> Unit) : ImageView(context) {
    private val store = (context.applicationContext as TuneApp).store
    private var artwork: WatchArtwork? = null
    private var sizePx = 200
    private var loaded = false
    private var loading: Job? = null

    companion object {
        private var singleton: ImageLoader? = null
        fun loader(app: Context): ImageLoader {
            return singleton ?: app.imageLoader.newBuilder().networkObserverEnabled(false)
                .build().also { singleton = it }
        }
    }

    fun bind(value: WatchArtwork?, size: Int) {
        if (artwork == value && sizePx == size && (loaded || loading?.isActive == true)) return
        loading?.cancel()
        artwork = value
        sizePx = size
        loaded = false
        scaleType = ScaleType.FIT_CENTER
        setImageResource(R.drawable.asis_wordmark)
        if (isAttachedToWindow) load()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!loaded) load()
    }

    override fun onDetachedFromWindow() {
        loading?.cancel()
        loading = null
        super.onDetachedFromWindow()
    }

    private fun load() {
        val expected = artwork ?: return
        if (expected.preview == null && expected.sources().isEmpty()) return
        val owner = findViewTreeLifecycleOwner() ?: return
        val loader = loader(context.applicationContext)
        loading = owner.lifecycleScope.launch {
            owner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                if (loaded) return@repeatOnLifecycle
                for (waitMs in longArrayOf(0, 1_500, 6_000)) {
                    if (waitMs > 0) {
                        if (store.offline || expected.preview != null) break
                        delay(waitMs)
                    }
                    val bitmap = try {
                        loadWatchCover(store, loader, expected, sizePx)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) { null } ?: continue
                    if (!isAttachedToWindow || artwork != expected) return@repeatOnLifecycle
                    scaleType = ScaleType.CENTER_CROP
                    setImageBitmap(bitmap)
                    loaded = true
                    tone(averageTone(bitmap))
                    break
                }
            }
        }
    }

    private fun averageTone(bitmap: Bitmap): Int {
        var red = 0
        var green = 0
        var blue = 0
        for (y in 1..9 step 2) for (x in 1..9 step 2) {
            val color = bitmap.getPixel(x * bitmap.width / 10, y * bitmap.height / 10)
            red += Color.red(color)
            green += Color.green(color)
            blue += Color.blue(color)
        }
        val hsv = FloatArray(3)
        Color.RGBToHSV(red / 25, green / 25, blue / 25, hsv)
        hsv[1] = (hsv[1] * 1.15f).coerceAtMost(.7f)
        hsv[2] = hsv[2].coerceIn(.3f, .46f)
        return Color.HSVToColor(hsv)
    }
}
