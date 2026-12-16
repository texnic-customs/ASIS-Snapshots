package music.tune.android

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class WaveRoomTest {
    @Test fun invitationIsNotPlayableBeforeAcceptance() {
        val draft = WaveRoom.parse(JSONObject("""{"id":"room_1-2","status":"DRAFT"}"""))!!
        assertEquals("Моя волна на двоих", draft.name)
        assertEquals("https://music.yandex.ru/multivibe/room_1-2", draft.link)
        assertFalse(draft.canListen)
        assertNull(WaveRoom.parse(JSONObject("""{"id":"bad/room"}""")))
    }

    @Test fun onlyEnabledRoomsWithAStationCanPlay() {
        val data = JSONObject("""{"id":"a1","owner":{"name":"Аня"},"members":[{"name":"Аня"},{"name":"Маша"}],"status":"ENABLED"}""")
        assertFalse(WaveRoom.parse(data)!!.canListen)
        for (value in listOf("""{"seeds":["user:test"]}""", """{"wave":{"seeds":["user:test"]}}""")) {
            val room = WaveRoom.parse(data.put("wave", JSONObject(value)))!!
            assertEquals(listOf("Аня","Маша"), room.people)
            assertEquals(listOf("user:test"), room.seeds)
            assertTrue(room.canListen)
            assertFalse(room.copy(status="DISABLED").canListen)
        }
    }
}
