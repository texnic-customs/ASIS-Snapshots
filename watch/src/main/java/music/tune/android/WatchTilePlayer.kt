package music.tune.android

import android.graphics.Bitmap
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** The system tile launches this matching, focusable view for rotary and touch-ring input. */
internal class WatchTilePlayer(
    private val host: WatchActivity,
    private val open: () -> Unit,
    changeDevice: () -> Unit,
    control: (WatchFace.Action) -> Unit
) : FrameLayout(host) {
    private val store = (host.application as TuneApp).store
    private val image = ImageView(host).apply { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }
    private var art: WatchArtwork? = null
    private var cover: Bitmap? = null
    private var decode: Job? = null
    private var song: WatchPhoneState? = null
    private var phone = false
    private var hint = ""
    private var role: BezelRole? = null
    private var hasAccount = false
    private var seeking = false

    private data class Area(val view: View, val x:Int,val y:Int,val w:Int,val h:Int)
    private val areas = mutableListOf<Area>()
    private fun hit(label:String,x:Int,y:Int,w:Int,h:Int, action:()->Unit) = View(host).apply {
        contentDescription = label
        isFocusable = true
        setOnClickListener { action() }
        areas += Area(this,x,y,w,h)
    }
    private val main = hit("Открыть плеер",68,41,76,64,open)
    private val title = hit("Плеер",96,89,164,32,open)
    private val heart = hit("Мне нравится",133,41,54,64) { control(WatchFace.Action.LIKE) }
    private val prev = hit("Предыдущий трек",47,129,48,44) { control(WatchFace.Action.PREVIOUS) }
    private val play = hit("Играть",96,129,50,44) { control(WatchFace.Action.TOGGLE) }
    private val next = hit("Следующий трек",145,129,48,44) { control(WatchFace.Action.NEXT) }
    private val mode = hit("Где играет",96,166,90,34,changeDevice)
    private val idle = hit("Открыть ASIS",96,81,154,134,open)
    init {
        isFocusableInTouchMode = true
        addView(image)
        areas.forEach { addView(it.view) }
    }

    override fun onLayout(changed:Boolean, l:Int,t:Int,r:Int,b:Int) {
        val scale = minOf(width,height)/192f
        val edge = (96*scale).roundToInt()
        image.layout(width/2-edge,height/2-edge,width/2+edge,height/2+edge)
        for ((view,x,y,w,h) in areas) {
            val left = (width/2f + scale*(x-96-w/2f)).roundToInt()
            val top = (height/2f + scale*(y-96-h/2f)).roundToInt()
            view.layout(left,top,left+(w*scale).roundToInt(),top+(h*scale).roundToInt())
        }
    }

    fun render(s:WatchFace.State, id:String?, volume:Int?, active:BezelRole, signedIn:Boolean) {
        val current = if(id.isNullOrBlank() || s.title.isBlank()) null else
            WatchPhoneState(s.title,s.artist,null,s.playing,s.liked,s.positionMs/1000*1000,
                s.durationMs,id,volume)
        if (role==active && current==song && art==s.cover && phone==s.phone &&
            hasAccount==signedIn && hint==s.hint && seeking==s.scrubbing) return
        phone = s.phone
        song = current
        hasAccount = signedIn
        hint = s.hint
        role = active
        seeking = s.scrubbing
        if (art!=s.cover) {
            decode?.cancel()
            cover = null
            art = s.cover
            s.cover?.let { expected ->
                decode = host.lifecycleScope.launch {
                    val result = loadWatchCover(store,WatchCoverView.loader(host.applicationContext),expected,160)
                    if (art==expected && result!=null) {
                        cover = result
                        paintCard()
                    }
                }
            }
        }
        listOf(main,title,heart,prev,play,next).forEach { it.visibility = if (current==null) GONE else VISIBLE }
        idle.visibility = if (current==null) VISIBLE else GONE
        mode.visibility = if (signedIn) VISIBLE else GONE
        mode.contentDescription = if(phone) "Управлять часами" else "Управлять телефоном"
        title.contentDescription = listOfNotNull(s.title,s.artist,timeLabel(s.positionMs),volume?.let { "Громкость $it%" }).joinToString(", ")
        heart.contentDescription = if (s.liked) "Убрать из любимых" else "Мне нравится"
        play.contentDescription = if (s.playing) "Пауза" else "Играть"
        paintCard()
    }

    private fun paintCard() {
        image.setImageBitmap(TileArtwork.draw(song,cover,hint.ifBlank { "Открыть ASIS" },phone,hasAccount,role,seeking))
    }
    override fun onDetachedFromWindow() {
        decode?.cancel()
        super.onDetachedFromWindow()
    }
}

