package music.tune.android

import android.media.MediaRouter2
import android.media.MediaRouter
import android.media.MediaRoute2Info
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

internal fun MusicStore.bluetoothOutput(): BluetoothOutput? {
    if (BuildConfig.IS_WATCH) return null
    // Older Android exposes the selected route type but no stable profile ID.
    if (Build.VERSION.SDK_INT < 30) return optional {
        val route = context.getSystemService(MediaRouter::class.java)
            ?.getSelectedRoute(MediaRouter.ROUTE_TYPE_LIVE_AUDIO) ?: return@optional null
        if (route.deviceType != MediaRouter.RouteInfo.DEVICE_TYPE_BLUETOOTH) return@optional null
        BluetoothOutput(outputLabel(route.name.toString()) ?: "Bluetooth", "", "")
    }
    return optional {
        val route = MediaRouter2.getInstance(context).systemController.selectedRoutes.singleOrNull()
            ?: return@optional null
        if (route.type !in listOf(MediaRoute2Info.TYPE_BLUETOOTH_A2DP, MediaRoute2Info.TYPE_BLE_HEADSET,
                MediaRoute2Info.TYPE_HEARING_AID)) return@optional null
        BluetoothOutput(outputLabel(route.name.toString()) ?: "Bluetooth", route.id, route.name.toString())
    }
}

internal fun MusicStore.tasteRoute(uid: String): String? {
    if (Build.VERSION.SDK_INT < 30 || profile.value?.uid != uid ||
        !preferences.getBoolean("deviceTaste:"+digest(uid),false)) return null
    return bluetoothOutput()?.profileKey(uid)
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

@android.annotation.TargetApi(30)
internal fun MusicStore.tasteRouteName() = bluetoothOutput()?.name ?: "Bluetooth"
