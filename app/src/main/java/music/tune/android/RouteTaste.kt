package music.tune.android

import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaRouter2
import java.lang.ref.WeakReference
import android.media.MediaRouter
import android.os.Build

// Use the route selected by the system, never scan neighbouring or paired devices.
internal data class BluetoothOutput(val name: String, val id: String, val rawName: String) {
    fun profileKey(uid: String): String? {
        if (id.substringAfterLast(':') in listOf("DEFAULT_ROUTE", "DEVICE_ROUTE", "BLUETOOTH_ROUTE", "")) return null
        return "routeTaste:"+digest(uid)+":"+digest(uid+":"+id+":"+rawName)
    }
}

private val hardwareAddress = Regex("(?i)(?:[a-f0-9]{2}[:-]){5}[a-f0-9]{2}")
internal fun outputLabel(text: String): String? = text.trim().take(80).takeIf {
    it.isNotBlank() && it.none(Char::isISOControl) && !hardwareAddress.containsMatchIn(text)
}

// A MediaRouter route can remain "Phone" on vendor builds even during A2DP playback.
// Only observe tracks created by our own two decks. Never enumerate paired devices.
internal object PlayingOutputs {
    private val decks = mutableListOf<WeakReference<AudioTrack>>()
    // AudioDeviceCallback only reports connection changes. Switching between
    // two already connected sinks also changes the audible AudioTrack route.
    val changes = kotlinx.coroutines.flow.MutableStateFlow(0L)
    private val handler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    private val listener by lazy { android.media.AudioRouting.OnRoutingChangedListener { changes.value += 1 } }

    @Synchronized fun register(track: AudioTrack) {
        decks.removeAll { it.get()?.state != AudioTrack.STATE_INITIALIZED }
        decks.add(WeakReference(track))
        if (!BuildConfig.IS_WATCH) readRoute {
            track.addOnRoutingChangedListener(listener, handler)
        }
    }

    fun current(): AudioDeviceInfo? {
        val refs = synchronized(this) { decks.toList() }
        return refs.asReversed().firstNotNullOfOrNull { ref ->
            readRoute {
                val track = ref.get() ?: return@readRoute null
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) track.routedDevice else null
            }
        }
    }
}

// Some head units advertise an Android SDK newer than their media framework.
internal inline fun <T> readRoute(block: () -> T): T? = try {
    optional(block)
} catch (_: LinkageError) {
    null
}

internal fun isBluetoothSink(type: Int) = when (type) {
    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
    AudioDeviceInfo.TYPE_HEARING_AID, AudioDeviceInfo.TYPE_BLE_HEADSET,
    AudioDeviceInfo.TYPE_BLE_SPEAKER, AudioDeviceInfo.TYPE_BLE_BROADCAST -> true
    else -> false
}

internal fun selectBluetoothOutput(routedType: Int?, product: String?, system: BluetoothOutput?): BluetoothOutput? {
    if (routedType == null) return system
    if (!isBluetoothSink(routedType)) return null
    val label = product?.let(::outputLabel)?.takeUnless {
        it.equals("bluetooth", true) || it.equals("bluetooth a2dp", true) || it.equals("unknown", true)
    }
    // A framework port number is transient. Do not manufacture a persistent learning key.
    // A previous device may still be selected in MediaRouter while the new
    // port is already playing. Never apply the previous profile to it.
    val selected = system?.takeIf {
        label == null || it.name.equals(label, true) || it.name.equals("Bluetooth", true)
    }
    return selected?.copy(name = label ?: selected.name) ?: BluetoothOutput(label ?: "Bluetooth", "", "")
}

internal fun MusicStore.bluetoothOutput(): BluetoothOutput? {
    if (BuildConfig.IS_WATCH) return null
    return readRoute { resolveBluetoothOutput() }
}

private fun MusicStore.resolveBluetoothOutput(): BluetoothOutput? {
    val playing = PlayingOutputs.current()
    if (playing != null && !isBluetoothSink(playing.type)) return null
    val system = if (Build.VERSION.SDK_INT >= 30) readRoute {
        val route = MediaRouter2.getInstance(context).systemController.selectedRoutes.singleOrNull()
            ?: return@readRoute null
        // getType only became public in API 34. On 30-33 require confirmation
        // from our routed audio track or the legacy selected media route.
        if (Build.VERSION.SDK_INT >= 34) {
            if (!isBluetoothSink(route.type)) return@readRoute null
        } else if (playing == null && context.getSystemService(MediaRouter::class.java)
                ?.getSelectedRoute(MediaRouter.ROUTE_TYPE_LIVE_AUDIO)?.deviceType != MediaRouter.RouteInfo.DEVICE_TYPE_BLUETOOTH) {
            return@readRoute null
        }
        BluetoothOutput(outputLabel(route.name.toString()) ?: "Bluetooth", route.id, route.name.toString())
    } else null
    val selected = system ?: readRoute {
        val route = context.getSystemService(MediaRouter::class.java)
            ?.getSelectedRoute(MediaRouter.ROUTE_TYPE_LIVE_AUDIO) ?: return@readRoute null
        if (route.deviceType != MediaRouter.RouteInfo.DEVICE_TYPE_BLUETOOTH) return@readRoute null
        BluetoothOutput(outputLabel(route.name.toString()) ?: "Bluetooth", "", "")
    }
    val output = playing ?: if (Build.VERSION.SDK_INT >= 33) readRoute {
        val music = android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_MEDIA)
            .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC).build()
        context.getSystemService(AudioManager::class.java)?.getAudioDevicesForAttributes(music)
            ?.singleOrNull()?.takeIf { isBluetoothSink(it.type) }
    } else null
    return selectBluetoothOutput(output?.type, output?.productName?.toString(), selected)
}

internal fun localTasteKey(uid: String) = "routeTaste:" + digest(uid) + ":local"

internal fun MusicStore.tasteRoute(uid: String): String? {
    if (BuildConfig.IS_WATCH || profile.value?.uid != uid) return null
    val owner = digest(uid)
    val car = preferences.getBoolean(CarDisplay.ENABLED, false)
    val builtin = preferences.getBoolean("fixedTaste:$owner", car)
    val bluetooth = Build.VERSION.SDK_INT >= 30 && preferences.getBoolean("deviceTaste:$owner", false)
    if (!builtin && !bluetooth) return null
    val output = bluetoothOutput()
    // A name alone cannot identify a device. An unrecognised BT route must
    // never receive a vote intended for the permanent amplifier.
    if (output != null) return if (bluetooth) output.profileKey(uid) else null
    return if (builtin && sqRoute().builtIn(car)) localTasteKey(uid) else null
}

internal fun MusicStore.routeHistory(key: String) =
    WaveLearning.read(preferences.getString(key,"[]") ?: "[]",System.currentTimeMillis())

internal fun MusicStore.routeScore(settings: WavePreferences, uid: String): (Track) -> Double {
    val key = if (settings.smart) tasteRoute(uid) else null
    if (key == null) return { 0.0 }
    val history = if (settings.learn) routeHistory(key) else WaveLearning()
    val company = preferences.getBoolean("$key:company",false)
    val hidden = preferences.getStringSet("$key:skip",emptySet()).orEmpty()
    return { track ->
        val energy = if (company) audioProfiles.get(track.id)?.energy ?: 0f else 0f
        if (track.id in hidden) -10.0 else history.score(track) * .75 - (energy-.55f).coerceAtLeast(0f)*6
    }
}

internal fun MusicStore.tasteRouteName(key: String) =
    if (key.endsWith(":local")) BUILTIN_PROFILE else bluetoothOutput()?.name ?: "Bluetooth"
