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
internal data class SqDevice(val key:String,val name:String,val delay:Int?,val enabled:Boolean,val pure:Boolean,val scene:SqMix?=null,
    val bank:SqBank=SqBank(),val legacyTest:Boolean=false) {
    fun effective():SqMix = if(!enabled || pure) SqMix() else
        (scene ?: SqMix()).copy(delay=delay ?: 0)
    fun label() = when {
        !enabled -> if (scene?.hasLevels == true || (scene?.balance ?: 0) != 0) "SQ выкл." else "Δ выкл."
        pure -> if (scene?.hasLevels == true || (scene?.balance ?: 0) != 0) "SQ пауза" else "Δ пауза"
        scene?.hasImages == true -> "SQ " + listOfNotNull("LC".takeIf { scene.lcShift != 0 },
            "RC".takeIf { scene.rcShift != 0 }).joinToString("/") + if ((delay ?: 0) == 0) "" else " · " + offsetText(delay ?: 0)
        scene?.hasLevels == true -> if ((delay ?: 0) == 0) "SQ L/R" else "L/R · " + offsetText(delay ?: 0)
        scene != null && scene.balance != 0 -> "SQ · " + SqImageScale.label(scene.balance)
        scene?.active==true && delay==0 -> "SQ · EQ"
        else -> offsetText(delay ?: 0)
    }
}
// A neutral slot must not hide the way back to another saved correction.
private val SqDevice.showProfiles get() = !pure && bank.slots.any { it.mix.active }

internal object SqRouteDisplay { @Volatile var value:SqDevice? = null }
internal data class SqRoute(val id:String, val name:String, val manual:Boolean = false) {
    fun key(uid:String) = "sq3."+digest(uid)+"."+digest(id)
    companion object {
        // A head unit may have a fixed amplifier but no selectable media route.
        // Never alias the speaker, a named USB device or another account.
        val local = SqRoute("local:unidentified", BUILTIN_PROFILE)
        val ambiguous = SqRoute("multiple:outputs", "Несколько аудиовыходов")

        fun named(type:Int,raw:String): SqRoute? {
            val label=raw.trim().take(80).takeIf{it.isNotBlank() && it.none(Char::isISOControl)} ?: return null
            return SqRoute("named:$type:$label",label,true)
        }
    }
}

internal const val BUILTIN_PROFILE = "Без подключений"

// Older head units expose their built-in amplifier as a bus or a line output.
// Keep the original route ID so saved SQ banks survive the upgrade.
internal fun SqRoute.builtIn(car: Boolean): Boolean = id == "speaker" || id == SqRoute.local.id ||
    (car && when (id) {
        "wired:${AudioDeviceInfo.TYPE_BUS}", "wired:${AudioDeviceInfo.TYPE_LINE_ANALOG}",
        "wired:${AudioDeviceInfo.TYPE_LINE_DIGITAL}" -> true
        else -> false
    })

internal fun MusicStore.sqRoute(): SqRoute {
    val route = detectedSqRoute() ?: SqRoute.local
    val car = preferences.getBoolean(CarDisplay.ENABLED, false)
    if (!route.builtIn(car)) return route
    // Never transfer the built-in profile to an unidentified Bluetooth sink.
    if (bluetoothOutput() != null) return SqRoute.ambiguous
    return if (car && route.name != BUILTIN_PROFILE) route.copy(name = BUILTIN_PROFILE) else route
}

private fun MusicStore.detectedSqRoute(): SqRoute? = runCatching {
        val playing = PlayingOutputs.current()
        if (playing?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) return SqRoute("speaker","Встроенный выход")
        if(Build.VERSION.SDK_INT>=34) {
            val outputs = MediaRouter2.getInstance(context).systemController.selectedRoutes
            if (outputs.size > 1) return SqRoute.ambiguous
            val r=outputs.singleOrNull() ?: return null
            if (playing != null && isBluetoothSink(playing.type) != isBluetoothSink(r.type))
                return SqRoute.ambiguous
            if (playing != null && isBluetoothSink(playing.type)) {
                val resolved = selectBluetoothOutput(playing.type, playing.productName?.toString(),
                    BluetoothOutput(r.name.toString(), r.id, r.name.toString()))
                if (resolved?.id != r.id) return SqRoute.ambiguous
            }
            val rid=when(r.type) {
                MediaRoute2Info.TYPE_BUILTIN_SPEAKER -> "speaker"
                MediaRoute2Info.TYPE_WIRED_HEADPHONES, MediaRoute2Info.TYPE_WIRED_HEADSET -> "wired:" + r.type
                MediaRoute2Info.TYPE_BLUETOOTH_A2DP, MediaRoute2Info.TYPE_BLE_HEADSET, MediaRoute2Info.TYPE_USB_DEVICE,
                MediaRoute2Info.TYPE_USB_HEADSET, MediaRoute2Info.TYPE_HEARING_AID -> {
                    if (r.id.substringAfterLast(':') in listOf("DEFAULT_ROUTE","DEVICE_ROUTE","BLUETOOTH_ROUTE",""))
                        return SqRoute.named(r.type,r.name.toString())
                    "${r.type}:${r.id}:${r.name}"
                }
                else -> return SqRoute.named(r.type,r.name.toString())
            }
            SqRoute(rid,r.name.toString())
        } else {
            val outs=context.getSystemService(AudioManager::class.java)?.getDevices(AudioManager.GET_DEVICES_OUTPUTS) ?: return null
            val external = outs.filter { (playing == null || it.id == playing.id) && it.type !in listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
                AudioDeviceInfo.TYPE_BUILTIN_EARPIECE,AudioDeviceInfo.TYPE_TELEPHONY) }
            when {
                playing != null && isBluetoothSink(playing.type) && external.isEmpty() -> SqRoute.ambiguous
                external.isEmpty() && outs.any { it.type==AudioDeviceInfo.TYPE_BUILTIN_SPEAKER } ->
                    SqRoute("speaker","Встроенный выход")
                external.size==1 && external[0].type in listOf(AudioDeviceInfo.TYPE_BUS,
                    AudioDeviceInfo.TYPE_LINE_ANALOG, AudioDeviceInfo.TYPE_LINE_DIGITAL,
                    AudioDeviceInfo.TYPE_WIRED_HEADPHONES,AudioDeviceInfo.TYPE_WIRED_HEADSET) ->
                    SqRoute("wired:" + external[0].type,"Проводной выход")
                external.size==1 -> SqRoute.named(external[0].type,external[0].productName.toString())
                external.size > 1 && external.any { isBluetoothSink(it.type) ||
                    it.type == AudioDeviceInfo.TYPE_USB_DEVICE || it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES || it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET } -> SqRoute.ambiguous
                else -> return null
            }
        }
    }.getOrNull()

internal fun MusicStore.linkSqRoute(uid:String, route:SqRoute, enabled:Boolean):Boolean {
    if (!route.manual || uid!=profile.value?.uid || localRole()==null || sqRoute()!=route) return false
    val key=route.key(uid)
    preferences.edit().putBoolean("$key.linked",enabled).putString("$key.name",route.name).apply()
    val next=sqDevice()
    SqScene.restore(next?.effective() ?: SqMix(),true)
    SqRouteDisplay.value=next?.takeIf{it.showProfiles}
    return true
}

internal fun MusicStore.sqResetNames(device: SqDevice):List<String> {
    val prefix=device.key.substringBeforeLast('.')+"."
    val saved=preferences.all
    val keys=saved.keys.filter { it.startsWith(prefix) && it.substringAfter(prefix).length ==
        device.key.substringAfter(prefix).length && saved[it] is String }.toMutableSet()
    keys.add(device.key)
    return keys.sorted().mapIndexed { i,k ->
        if (k==device.key) device.name+" (сейчас)"
        else (saved["$k.name"] as? String)?.takeIf(String::isNotBlank) ?: "Ранее сохранённый выход ${i+1}"
    }
}

// The service, Studio and the player query the same route. Do not decode three
// profiles and their EQ arrays on every tick while the serialized bank is unchanged.
private object SqBankReader {
    private var last:String? = null
    private var bank:SqBank? = null
    @Synchronized fun read(value:String):SqBank? {
        if (value != last) {
            bank = SqBank.parse(value)
            last = value
        }
        return bank
    }
}
internal fun MusicStore.sqDevice(): SqDevice? {
    val uid=profile.value?.uid ?: return null
    if (localRole()==null) return null
    val route=sqRoute()
    if (route == SqRoute.ambiguous) return null
    val (id,name)=route
    val old="delay2."+digest("$uid:$id")
    val prefix="sq3."+digest(uid)+"."
    val key=prefix+digest(id)
    val prefs=preferences
    if(route.manual && !prefs.getBoolean("$key.linked",false)) return null
    val raw=prefs.getString(key,null)
    var legacyTest=false
    val bank=if(raw!=null) SqBankReader.read(raw) ?: return null else {
        val delay=prefs.getInt(old,2000).takeIf { it in -1000..1000 }
        val scene=SqMix.decode(prefs.getString("$old.scene",null))
        if (prefs.getBoolean(prefix+"reset",false) || (delay==null && scene==null)) SqBank()
        else {
            legacyTest=scene?.position!=null || scene?.invertRight==true
            // Keep the old scene as a rollback copy. Reset masks even disconnected routes.
            SqBank.migrate(scene,delay,prefs.getBoolean("$old.on",true)).also {
                prefs.edit().putString(key,it.encode()).putString("$key.old",old).putString("$key.name",name)
                    .putBoolean("$key.notice",legacyTest).apply()
            }
        }
    }
    val slot=bank.selected
    return SqDevice(key,name,slot.mix.delay,slot.enabled,prefs.getBoolean("pureAudio",false),slot.mix,bank,
        legacyTest || prefs.getBoolean("$key.notice",false))
}
internal fun MusicStore.saveSqBank(device:SqDevice, bank:SqBank, all:Boolean=false):Boolean {
    val current=sqDevice() ?: return false
    if (current.key!=device.key || current.pure || current.bank!=device.bank) return false
    val edit=preferences.edit()
    if (all) {
        val prefix=current.key.substringBeforeLast('.')+"."
        preferences.all.forEach { (key,value) ->
            if (key.startsWith(prefix)) {
                if (key.endsWith(".old") && value is String && value.startsWith("delay2."))
                    edit.remove(value).remove("$value.scene").remove("$value.on")
                edit.remove(key)
            }
        }
        edit.putBoolean(prefix+"reset",true)
    } else edit.putString(current.key,bank.encode()).putString("${current.key}.name",current.name)
    edit.apply()
    val next=current.copy(bank=bank,scene=bank.selected.mix,delay=bank.selected.mix.delay,enabled=bank.selected.enabled)
    SqScene.restore(next.effective(),true)
    SqRouteDisplay.value=next.takeIf{it.showProfiles}
    return true
}
internal fun MusicStore.saveDelay(device:SqDevice, value:Int?, on:Boolean):Boolean {
    val profile=device.bank.selected
    val next=if(value==null) SqProfile.initial(device.bank.active)
        else profile.copy(mix=profile.mix.copy(delay=value.coerceIn(-1000,1000)),enabled=on)
    return saveSqBank(device,device.bank.save(next))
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
    override fun onAudioDevicesAdded(addedDevices:Array<out AudioDeviceInfo>) = devicesChanged()
    override fun onAudioDevicesRemoved(removedDevices:Array<out AudioDeviceInfo>) = devicesChanged()
    private fun devicesChanged() {
        update()
        if (!BuildConfig.IS_WATCH) PlayingOutputs.changes.value += 1
    }
    override fun run(){
        if (!running) return
        update()
        handler.postDelayed(this,1500)
    }
    fun update(force:Boolean=false) {
        if(!running)return
        val next=store.sqDevice()
        if(next==device && !force)return
        val old=device
        device=next
        SqRouteDisplay.value=next?.takeIf{it.showProfiles}
        SqScene.restore(next?.effective() ?: SqMix(),force || next?.key!=old?.key)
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
    d.scene?.takeIf { it.hasImages }?.let {
        root.addView(ui.text("LC · " + SqImageScale.label(it.lcShift) + "\nRC · " + SqImageScale.label(it.rcShift),15,Palette.accent,true))
    }
    d.scene?.takeIf { it.hasLevels }?.let { root.addView(ui.text(it.levelsText(), 15, Palette.accent, true)) }
    d.scene?.takeIf { it.balance != 0 }?.let { root.addView(ui.text("По громкости · " + SqImageScale.label(it.balance), 15, Palette.accent, true)) }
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
    if (Build.VERSION.SDK_INT < 34) return "Выход · ${route.name}"
    when(route.type){
        MediaRoute2Info.TYPE_BLUETOOTH_A2DP -> "Выход · Bluetooth A2DP · ${route.name}"
        MediaRoute2Info.TYPE_BLE_HEADSET -> "Выход · Bluetooth LE · ${route.name}"
        else -> "Выход · ${route.name}"
    }
}.getOrNull()
