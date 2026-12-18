package music.tune.android

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ReleaseDateTest {
    @Test fun exactEditionWithoutUtcShift() {
        val album=JSONObject().put("id","2").put("title","Версия").put("type","single")
            .put("releaseDate","2026-05-15T00:01:00+12:00").put("subtitle","Артист · 2026").put("year",2026)
        assertEquals("Артист · 15 мая 2026",Card.album(album)!!.subtitle)
        assertEquals("29 февраля 2024",editionDate(album.put("releaseDate","2024-02-29T23:59:00-11:00")))
        assertEquals("2026",editionDate(album.put("releaseDate","2023-02-29")))
        assertEquals("декабрь 2025",editionDate(album.put("releaseDate","2025-12")))
        assertEquals("2025",editionDate(album.put("releaseDate","2025")))
        assertNull(editionDate(JSONObject()))
    }
}
