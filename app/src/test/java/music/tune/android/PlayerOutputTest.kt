package music.tune.android

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PlayerOutputTest {
    @Test fun fixedProfileIsIsolatedFromOtherAccountsAndBluetooth() {
        assertNotEquals(localTasteKey("a"), localTasteKey("b"))
        assertNotEquals(localTasteKey("a"), BluetoothOutput("Car", "bt:1", "Car").profileKey("a"))
        assertEquals(2, localTasteKey("a").count { it == ':' })
        assertTrue(SqRoute.local.builtIn(true))
        assertTrue(SqRoute("speaker", "Phone").builtIn(false))
        assertTrue(SqRoute("wired:21", "Bus").builtIn(true))
        assertFalse(SqRoute("wired:21", "Bus").builtIn(false))
        assertFalse(SqRoute("wired:3", "Headphones").builtIn(true))
        assertFalse(SqRoute.ambiguous.builtIn(true))
        assertFalse(SqRoute.named(8, "Car")!!.builtIn(true))
    }

    @Test fun staleDeviceIdentityCannotColorTheNewSink() {
        val old = BluetoothOutput("Buds", "bt:1", "Buds")
        val changed = selectBluetoothOutput(8, "Car", old)!!
        assertEquals("Car", changed.name)
        assertNull(changed.profileKey("owner"))
        val synced = selectBluetoothOutput(8, "Car", BluetoothOutput("Car", "bt:2", "Car"))!!
        assertNotNull(synced.profileKey("owner"))
        assertNotEquals(old.profileKey("owner"), synced.profileKey("owner"))
        assertNull(selectBluetoothOutput(2, "Phone", synced))
    }

    @Test fun activeMediaPortTakesPriorityAndCannotInventAnIdentity() {
        val route = BluetoothOutput("Bluetooth", "system:123", "Bluetooth")
        val buds = selectBluetoothOutput(8, "Galaxy Buds4 Pro", route)!!
        assertEquals("Galaxy Buds4 Pro", buds.name)
        assertEquals(route.profileKey("a"), buds.profileKey("a"))
        assertNull(selectBluetoothOutput(2, "Phone", route))
        assertEquals(route, selectBluetoothOutput(null, null, route))
        for (port in listOf(8, 23, 26, 27, 30)) {
            val actual = selectBluetoothOutput(port, "Car", null)!!
            assertEquals("Car", actual.name)
            assertNull(actual.profileKey("a"))
            assertEquals("Bluetooth", selectBluetoothOutput(port, "AA:BB:CC:DD:EE:FF", null)?.name)
        }
    }

    @Test fun brokenOemRoutingDoesNotAbortPlayerCreation() {
        assertNull(readRoute<String> { throw NoSuchMethodError("MediaRouter2") })
        assertNull(readRoute<String> { throw SecurityException("permission") })
        assertNull(readRoute<String> { throw NoClassDefFoundError("android.media.MediaRouter2") })
        assertEquals("ok", readRoute { "ok" })
    }
    @Test fun oldRemoteDoesNotSubstituteThePhonesOutput() {
        val packet = JSONObject().put("duration", 90).put("trackId", "7")
            .put("title", "Song").put("artist", "Artist").put("playing", true)
            .put("liked", false).put("canLike", true).put("position", 0).put("volume", 42)
        val old = PcRemoteProtocol.state(packet)
        assertNull(old.bluetoothName)
        assertNull(old.waveProfile)
        assertNull(old.sqProfile)
        val next = PcRemoteProtocol.state(packet.put("bluetoothName", "Buds")
            .put("waveProfile", "Поездка").put("sqProfile", "Водитель"))
        assertFalse(old.sameDisplay(next))
        assertEquals("Buds", next.bluetoothName)
        assertEquals("Поездка", next.waveProfile)
        assertEquals("Водитель", next.sqProfile)
        assertFalse(next.sameDisplay(next.copy(sqProfile = "Другой")))
        assertNull(next.withSnapshot(old).bluetoothName)
        assertNull(PcRemoteProtocol.state(packet.put("bluetoothName","BT 12:34:56:78:90:ab")).bluetoothName)
        assertNull(PcRemoteProtocol.state(packet.put("bluetoothName",JSONObject.NULL)).bluetoothName)
    }

    @Test fun genericRouteIsNotBoundByNameAndLegacyKeysRemainStable() {
        val device = BluetoothOutput("Buds", "bt:stable", "Buds")
        val uid = "1"
        assertEquals("routeTaste:"+digest(uid)+":"+digest("1:bt:stable:Buds"), device.profileKey(uid))
        assertNotEquals(device.profileKey(uid), device.copy(id="bt:other").profileKey(uid))
        assertNotEquals(device.profileKey(uid), device.profileKey("2"))
        assertNull(device.copy(id="system:BLUETOOTH_ROUTE").profileKey(uid))
        assertNull(outputLabel("AA-BB-CC-04-FE-F1"))
        assertNull(outputLabel("Test\nSecond line"))
    }

    @Test fun learningStatePrecedesSavedName() {
        val prefs = WavePreferences(smart = true)
        assertEquals("Обучение отключено", prefs.copy(enabled=false).profileDescription("Машина"))
        assertEquals("Реакции не учитываются", prefs.copy(learn=false).profileDescription("Машина"))
        assertEquals("Общий профиль", prefs.copy(smart=false).profileDescription("Машина"))
        assertEquals("Общий профиль", prefs.profileDescription(null))
        assertEquals("Машина", prefs.profileDescription("Машина"))
    }
}
