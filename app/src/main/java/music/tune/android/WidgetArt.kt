package music.tune.android

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.util.LruCache
import androidx.core.graphics.ColorUtils
import java.io.IOException
import kotlin.math.sqrt
import kotlin.random.Random

/** Static artwork for RemoteViews. No account, network, animation or retained Context. */
internal object WidgetArt {
    private const val MAX_PIXELS = 96_000 // At most 375 KiB of ARGB per widget.
    private const val MAX_EDGE = 560

    private data class Key(
        val theme: AsisTheme, val accent: Int, val dim: Int,
        val widthDp: Int, val heightDp: Int, val width: Int, val height: Int,
    )

    // Never recycle an evicted result. A RemoteViews update can still reference it.
    private val backgrounds = object : LruCache<Key, Bitmap>(2 * 1024 * 1024) {
        override fun sizeOf(key: Key, value: Bitmap) = value.allocationByteCount
    }
    private var source: Pair<String, Bitmap?>? = null

    private fun preferences(context: Context) = context.getSharedPreferences("tune", Context.MODE_PRIVATE)

    fun accent(context: Context): Int = accent(preferences(context))

    private fun accent(prefs: SharedPreferences): Int {
        val color = prefs.getInt("appAccent", 0)
        return (AppAccents.choices.firstOrNull { it.color == color } ?: AppAccents.choices.first()).color
    }

    /** Called on the provider's worker. A playback tick should hit the composed image cache. */
    @Synchronized
    fun background(context: Context, widthDp: Int, heightDp: Int): Bitmap? {
        val prefs = preferences(context)
        val theme = AsisThemes.current(prefs)
        val dim = if (theme.id == AsisThemes.STANDARD) 0 else AsisThemes.dim(prefs)
        val w = widthDp.coerceIn(48, 2048)
        val h = heightDp.coerceIn(32, 2048)
        val scale = minOf(context.resources.displayMetrics.density.coerceAtLeast(1f), MAX_EDGE.toFloat() / maxOf(w, h),
            sqrt(MAX_PIXELS.toFloat() / (w * h)))
        val key = Key(theme, accent(prefs), dim, w, h, (w * scale).toInt(), (h * scale).toInt())
        backgrounds.get(key)?.let { return it }
        return try {
            render(context, key).also { backgrounds.put(key, it) }
        } catch (_: OutOfMemoryError) {
            backgrounds.evictAll()
            source = null
            null // Let the layout's solid fallback remain visible.
        }
    }

    /** One bounded decode for the active theme, shared by all widget sizes and dim levels. */
    private fun artwork(context: Context, id: String): Bitmap? {
        if (id == AsisThemes.STANDARD) {
            source = null
            return null
        }
        source?.let { if (it.first == id) return it.second }
        val image = try {
            val path = "themes/$id.webp"
            val opts = BitmapFactory.Options().apply {
                inJustDecodeBounds = true
                inSampleSize = 1
            }
            context.assets.open(path).use { BitmapFactory.decodeStream(it, null, opts) }
            val edge = maxOf(opts.outWidth, opts.outHeight)
            while (edge / opts.inSampleSize > 640) opts.inSampleSize *= 2
            opts.inJustDecodeBounds = false
            opts.inScaled = false
            context.assets.open(path).use { BitmapFactory.decodeStream(it, null, opts) }
        } catch (_: IOException) {
            null
        }
        source = id to image
        return image
    }

    private fun render(context: Context, key: Key): Bitmap {
        val bitmap = Bitmap.createBitmap(key.width, key.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
        val w = key.width.toFloat()
        val h = key.height.toFloat()
        val dp = minOf(w / key.widthDp, h / key.heightDp)
        val radius = minOf(22f * dp, w / 2f, h / 2f)
        fun fill(layer: Shader) {
            paint.shader = layer
            canvas.drawRoundRect(0f, 0f, w, h, radius, radius, paint)
        }

        val art = artwork(context, key.theme.id)
        val clamp = Shader.TileMode.CLAMP
        val tint = if (art == null) key.accent else ColorUtils.blendARGB(key.theme.accent, key.accent, .16f)
        if (art == null) {
            fill(LinearGradient(0f, 0f, w, h, 0xff121318.toInt(), 0xff1d1d24.toInt(), clamp))
        } else {
            // Keep the same focal point as the app and protect the text beside the cover.
            val scale = maxOf(w / art.width, h / art.height)
            val sw = maxOf(w, art.width * scale)
            val sh = maxOf(h, art.height * scale)
            val x = (w * .73f - sw * key.theme.focusX).coerceIn(w - sw, 0f)
            val y = (h * .42f - sh * key.theme.focusY).coerceIn(h - sh, 0f)
            paint.colorFilter = key.theme.artworkFilter()
            fill(BitmapShader(art, clamp, clamp).apply {
                setLocalMatrix(Matrix().apply {
                    setScale(scale, scale)
                    postTranslate(x, y)
                })
            })
            paint.colorFilter = null
            fun shade(alpha: Int) = Color.argb(alpha + (255 - alpha) * key.dim / 100, 3, 5, 12)
            fill(LinearGradient(0f, 0f, w, 0f, intArrayOf(shade(174), shade(145), shade(42), shade(84)),
                floatArrayOf(0f, .4f, .76f, 1f), clamp))
            fill(LinearGradient(0f, 0f, 0f, h, intArrayOf(0x4c000000, 0x09000000, 0x97000000.toInt()),
                floatArrayOf(0f, .36f, 1f), clamp))
        }

        val alpha = if (art == null) 68 else 42 * (100 - key.dim) / 100
        fill(RadialGradient(w * .86f, h * .14f, w * .6f, ColorUtils.setAlphaComponent(tint, alpha),
            ColorUtils.setAlphaComponent(tint, 0), clamp))
        paint.shader = null
        if (key.theme.id == "winter" && key.dim < 100) {
            // Fixed positions keep snow still across changes to playback state.
            val snow = Random(1201)
            repeat((key.widthDp / 10).coerceIn(12, 48)) {
                val x = radius + (w - 2 * radius) * snow.nextFloat()
                val y = (.05f + snow.nextFloat() * .90f) * h
                val opacity = if (x > w * .67f) 150 else 65
                paint.color = Color.argb(opacity * (100 - key.dim) / 100, 232, 249, 255)
                canvas.drawCircle(x, y, dp * (.4f + snow.nextFloat() * .8f), paint)
            }
        }
        return bitmap
    }
}
