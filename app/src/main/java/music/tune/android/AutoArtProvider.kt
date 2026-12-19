package music.tune.android

import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.PackageManager
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Binder
import android.os.ParcelFileDescriptor
import android.os.Process
import coil.imageLoader
import java.io.FileNotFoundException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Only artwork explicitly offered by a media session. Never resolve a path or URL from a caller. */
internal object AutoArt {
    private const val LIMIT = 1024
    private val byArt = LinkedHashMap<WatchArtwork, Uri>(128, .75f, true)
    private val byUri = mutableMapOf<Uri, WatchArtwork>()
    private var owner: String? = null

    @Synchronized fun reset(uid: String?) {
        owner = uid
        byUri.clear()
        byArt.clear()
    }

    @Synchronized fun uri(uid: String?, art: WatchArtwork?, fallback: String): Uri {
        if (uid == null || uid != owner || art == null || art.sources().isEmpty()) return mediaIcon(fallback)
        byArt[art]?.let { return it }
        if (byArt.size >= LIMIT) byUri.remove(byArt.remove(byArt.keys.first()))
        val uri = Uri.parse("content://${BuildConfig.APPLICATION_ID}.auto.art/${UUID.randomUUID()}")
        byUri[uri] = art
        byArt[art] = uri
        return uri
    }

    @Synchronized fun resolve(uid: String, uri: Uri) = if (uid == owner) byUri[uri] else null
}

class AutoArtProvider : ContentProvider() {
    override fun onCreate() = true

    private fun allowed(): Boolean {
        val ctx = context ?: return false
        val uid = Binder.getCallingUid()
        if (uid == Process.myUid() || uid == Process.SYSTEM_UID ||
            ctx.checkCallingPermission("android.permission.MEDIA_CONTENT_CONTROL") == PackageManager.PERMISSION_GRANTED) return true
        val auto = "com.google.android.projection.gearhead"
        val pm = ctx.packageManager
        return pm.getPackagesForUid(uid)?.contains(auto) == true &&
            pm.checkSignatures(auto, "com.google.android.gms") == PackageManager.SIGNATURE_MATCH
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r" || !allowed()) throw FileNotFoundException()
        val store = (context?.applicationContext as? TuneApp)?.store ?: throw FileNotFoundException()
        val uid = store.profile.value?.uid ?: throw FileNotFoundException()
        val art = AutoArt.resolve(uid, uri) ?: throw FileNotFoundException()
        val (read, write) = ParcelFileDescriptor.createPipe()
        store.scope.launch(Dispatchers.IO) {
            try {
                ParcelFileDescriptor.AutoCloseOutputStream(write).use { output ->
                    val cover = withTimeoutOrNull(5500) { loadWatchCover(store, store.context.imageLoader, art, 384) }
                    if (store.profile.value?.uid == uid && AutoArt.resolve(uid, uri) == art) {
                        val bitmap = cover ?: Bitmap.createBitmap(192, 192, Bitmap.Config.ARGB_8888).also { fallback ->
                            store.context.getDrawable(R.drawable.auto_album)?.apply {
                                setBounds(0, 0, fallback.width, fallback.height)
                                draw(Canvas(fallback))
                            }
                        }
                        bitmap.compress(Bitmap.CompressFormat.JPEG, 88, output)
                    }
                }
            } catch (_: java.io.IOException) { /* Browser scrolled away. */ }
        }
        return read
    }

    override fun getType(uri: Uri) = "image/jpeg"
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
}
