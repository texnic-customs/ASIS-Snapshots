package music.tune.android

import android.media.MediaRouter2
import android.media.MediaRoute2Info
import android.os.Build

// Use the route selected by the system, never scan neighbouring or paired devices.
internal fun MusicStore.tasteRoute(uid: String): String? {
    if (Build.VERSION.SDK_INT < 30 || BuildConfig.IS_WATCH || profile.value?.uid != uid ||
        !preferences.getBoolean("deviceTaste:"+digest(uid),false)) return null
    return optional {
        val route = MediaRouter2.getInstance(context).systemController.selectedRoutes.singleOrNull()
            ?: return@optional null
        if (route.type !in listOf(MediaRoute2Info.TYPE_BLUETOOTH_A2DP, MediaRoute2Info.TYPE_BLE_HEADSET,
                MediaRoute2Info.TYPE_HEARING_AID)) return@optional null
        "routeTaste:"+digest(uid)+":"+digest(uid+":"+route.id+":"+route.name)
    }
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
