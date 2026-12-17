package music.tune.android

import android.media.*
import android.os.*
import android.view.Gravity
import java.util.Locale
import kotlin.math.abs

internal fun offsetText(n: Int) = when(n) {
    0 -> "0,00 мс"
    else -> (if(n < 0) "L " else "R ") + String.format(Locale.forLanguageTag("ru"), "%.2f мс",abs(n)/100f)
}
internal data class SqDevice(val key:String,val name:String,val delay:Int?,val enabled:Boolean,val pure:Boolean,val scene:SqMix?=null) {
    fun effective():SqMix = if(!enabled || pure) SqMix() else
        (scene ?: SqMix()).copy(delay=delay ?: 0)
    fun label() = when {
        !enabled -> if (scene?.hasLevels == true) "SQ выкл." else "Δ выкл."
        pure -> if (scene?.hasLevels == true) "SQ пауза" else "Δ пауза"
        scene?.hasLevels == true -> if ((delay ?: 0) == 0) "SQ L/R" else "L/R · " + offsetText(delay ?: 0)
        scene?.active==true && delay==0 -> "SQ"
        else -> offsetText(delay ?: 0)
    }
}
internal object SqRouteDisplay { @Volatile var value:SqDevice? = null }
internal fun MusicStore.sqDevice(): SqDevice? {
    val uid=profile.value?.uid ?: return null
    if (localRole()==null) return null
    val (id,name)=runCatching {
        if(Build.VERSION.SDK_INT>=30) {
            val r=MediaRouter2.getInstance(context).systemController.selectedRoutes.singleOrNull() ?: return null
            val rid=when(r.type) {
                MediaRoute2Info.TYPE_BUILTIN_SPEAKER -> "speaker"
                MediaRoute2Info.TYPE_WIRED_HEADPHONES, MediaRoute2Info.TYPE_WIRED_HEADSET -> "wired:" + r.type
                MediaRoute2Info.TYPE_BLUETOOTH_A2DP, MediaRoute2Info.TYPE_BLE_HEADSET, MediaRoute2Info.TYPE_USB_DEVICE,
                MediaRoute2Info.TYPE_USB_HEADSET, MediaRoute2Info.TYPE_HEARING_AID -> {
                    if (r.id.substringAfterLast(':') in listOf("DEFAULT_ROUTE","DEVICE_ROUTE","BLUETOOTH_ROUTE","")) return null
                    "${r.type}:${r.id}:${r.name}"
                }
                else -> return null
            }
            rid to r.name.toString()
        } else {
            val outs=context.getSystemService(AudioManager::class.java)?.getDevices(AudioManager.GET_DEVICES_OUTPUTS) ?: return null
            val external = outs.filter { it.type !in listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
                AudioDeviceInfo.TYPE_BUILTIN_EARPIECE,AudioDeviceInfo.TYPE_TELEPHONY) }
            when {
                external.isEmpty() && outs.any { it.type==AudioDeviceInfo.TYPE_BUILTIN_SPEAKER } ->
                    "speaker" to "Встроенный выход"
                external.size==1 && external[0].type in listOf(AudioDeviceInfo.TYPE_BUS,
                    AudioDeviceInfo.TYPE_LINE_ANALOG, AudioDeviceInfo.TYPE_LINE_DIGITAL,
                    AudioDeviceInfo.TYPE_WIRED_HEADPHONES,AudioDeviceInfo.TYPE_WIRED_HEADSET) ->
                    "wired:" + external[0].type to "Проводной выход"
                else -> return null
            }
        }
    }.getOrNull() ?: return null
    val key="delay2."+digest("$uid:$id")
    return SqDevice(key,name,preferences.getInt(key,2000).takeIf { it in -1000..1000 },
        preferences.getBoolean("$key.on",true),preferences.getBoolean("pureAudio",false),
        SqMix.decode(preferences.getString("$key.scene", null)))
}
internal fun MusicStore.saveScene(device:SqDevice, value:SqMix):Boolean {
    val current=sqDevice() ?: return false
    if (current.key!=device.key || current.pure) return false
    val k=current.key
    preferences.edit().putString("$k.scene",value.encode()).putInt(k,value.delay).putBoolean("$k.on",true).apply()
    SqScene.restore(value,true)
    SqRouteDisplay.value=current.copy(scene=value, delay=value.delay, enabled=true)
    return true
}
internal fun MusicStore.saveDelay(device:SqDevice, value:Int?, on:Boolean):Boolean {
    if(sqDevice()?.key!=device.key) return false
    val k=device.key
    preferences.edit().apply {
        if(value==null) remove(k).remove("$k.on").remove("$k.scene")
        else putInt(k,value.coerceIn(-1000,1000)).putBoolean("$k.on",on)
    }.apply()
    return true
}
internal class DelayMonitor(private val store:MusicStore):AudioDeviceCallback(),Runnable {
    private val handler=Handler(Looper.getMainLooper())
    private var running=false
    private var device:SqDevice?=null
    private val manager=store.context.getSystemService(AudioManager::class.java)
    fun start(){ running=true; manager?.registerAudioDeviceCallback(this,handler);run() }
    fun stop(){
        running=false; manager?.unregisterAudioDeviceCallback(this); handler.removeCallbacks(this)
        SqScene.restore(SqMix(),true); SqRouteDisplay.value=null
    }
    override fun onAudioDevicesAdded(addedDevices:Array<out AudioDeviceInfo>)=update()
    override fun onAudioDevicesRemoved(removedDevices:Array<out AudioDeviceInfo>)=update()
    override fun run(){
        if (!running) return
        update()
        handler.postDelayed(this,1500)
    }
    fun update(force:Boolean=false) {
        if(!running)return
        val next=store.sqDevice()
        if(next==device && !force)return
        device=next
        SqRouteDisplay.value=next?.takeIf{it.delay!=null}
        SqScene.restore(next?.effective() ?: SqMix(),true)
    }
}
internal fun MainActivity.editDelay(){
    val d=store.sqDevice() ?: return
    var value=d.delay ?: return
    val ui=TuneUi(this)
    val root=ui.column().apply { setPadding(ui.dp(20),ui.dp(16),ui.dp(20),ui.dp(20)) }
    lateinit var sheet:android.app.Dialog
    root.addView(ui.text(d.name,20,bold=true))
    d.scene?.let { root.addView(ui.text("Сцена · " + it.describe() + if(it.invertRight) " · Инверсия R" else "",14,Palette.muted)) }
    d.scene?.takeIf { it.hasLevels }?.let { root.addView(ui.text(it.levelsText(), 15, Palette.accent, true)) }
    if(d.pure) root.addView(ui.text("Pure Audio временно отключает обработку",14,Palette.muted))
    val label=ui.text(offsetText(value),22,Palette.accent,true).apply{gravity=Gravity.CENTER}
    root.addView(label,ui.full(56))
    val preview=SqPreview()
    fun adjust(step:Int) {
        if(store.sqDevice()?.key!=d.key){sheet.dismiss();return}
        value=if(step==0)0 else (value+step).coerceIn(-1000,1000)
        label.text=offsetText(value)
        if(!d.pure && d.enabled)preview.apply(d.effective().copy(delay=value))
    }
    root.addView(ui.row().apply {
        for((n,title) in listOf(-1 to "L +0,01",0 to "Сброс",1 to "R +0,01"))
            addView(ui.button(title,click={adjust(n)}),ui.weight())
    })
    fun action(title:String,run:()->Unit){
        root.addView(ui.button(title,click={sheet.dismiss();run()}),ui.full(48).apply{topMargin=ui.dp(8)})
    }
    action("Сохранить"){store.saveDelay(d,value,d.enabled)}
    action(if(d.enabled)"Выключить" else "Включить"){store.saveDelay(d,value,!d.enabled)}
    action("Автозвук"){showHqAudio()}
    action("Забыть настройку"){store.saveDelay(d,null,false)}
    sheet=bottomSheet(root,true)
    sheet.setOnDismissListener{preview.clear()}
}

internal fun MainActivity.currentMusicRoute():String? = runCatching {
    val audio=getSystemService(AudioManager::class.java) ?: return null
    if(audio.mode==AudioManager.MODE_IN_COMMUNICATION || audio.mode==AudioManager.MODE_IN_CALL)
        return "Режим звонка · качество может быть ограничено микрофоном"
    if(Build.VERSION.SDK_INT<30)return null
    val route=MediaRouter2.getInstance(this).systemController.selectedRoutes.singleOrNull() ?: return null
    when(route.type){
        MediaRoute2Info.TYPE_BLUETOOTH_A2DP -> "Выход · Bluetooth A2DP · ${route.name}"
        MediaRoute2Info.TYPE_BLE_HEADSET -> "Выход · Bluetooth LE · ${route.name}"
        else -> "Выход · ${route.name}"
    }
}.getOrNull()
