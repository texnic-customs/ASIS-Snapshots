package music.tune.android

import org.junit.Assert.*
import org.junit.Test

class HomeStationTest {
    @Test fun onlyThePersonalWaveTitleIsASettingsShortcut() {
        assertTrue(PlayContext("radio", HOME_SEED, HOME_LABEL).homeStation().settingsShortcut)
        assertTrue(PlayContext("radio", HOME_SEED, name = "").homeStation().settingsShortcut)
        assertFalse(PlayContext("radio", "artist:5", HOME_LABEL).homeStation().settingsShortcut)
        assertFalse(PlayContext("playlist", "1:2", HOME_LABEL).homeStation().settingsShortcut)
        assertFalse(PlayContext("radio", HOME_SEED, "Встряхнуть волну").homeStation().settingsShortcut)
        assertFalse(PlayContext().homeStation(false).settingsShortcut)
    }

    @Test fun noTrackAndMain() {
        assertEquals(HomeStation("Главная", false, false), PlayContext().homeStation())
        for (key in listOf(HOME_SEED, null))
            assertEquals(HomeStation("Моя волна", true, false), PlayContext("radio", key, HOME_LABEL).homeStation())
    }
    @Test fun searchShowsSongAndReturnWithoutExposingTheQuery() {
        val fromSearch = HomeStation("Из поиска", true, true)
        assertEquals(fromSearch, PlayContext("search", "private query", "Поиск").homeStation(hasTrack = true))
        assertEquals(fromSearch, PlayContext("search", null, "Подкасты").homeStation(hasTrack = true))
        assertEquals("Из поиска", stationHeading(fromSearch.title, narrow = true))
    }
    @Test fun aTrackWithoutRadioMetadataStillHasFullHomeControls() {
        assertEquals(HomeStation("Сейчас играет", true, true), PlayContext().homeStation(hasTrack = true))
        assertEquals(HomeStation("Сейчас играет", true, true), PlayContext(name = HOME_LABEL).homeStation(hasTrack = true))
        assertEquals(HomeStation("Плейлист", true, true), PlayContext("playlist", "1:2").homeStation(hasTrack = true))
        for (title in listOf("Очередь", "История", "Скачанные треки", "С другого устройства")) {
            assertEquals(HomeStation(title, true, true), PlayContext(name = title).homeStation(hasTrack = true))
        }
    }
    @Test fun emptyPlaybackWinsOverStaleSourceMetadata() {
        for (kind in listOf("search", "radio", "album", "artist", "playlist", "various")) {
            assertEquals(HomeStation("Главная", false, false),
                PlayContext(kind, "old", "Old source").homeStation(hasTrack = false))
        }
    }
    @Test fun modeIsIndependentOfThePlayingArtist() {
        assertEquals(HomeStation("Хочется электроники", true, true),
            PlayContext("radio", "genre:electronics,mood:night", "Хочется электроники").homeStation())
        assertEquals(HomeStation("YASMI", true, true),
            PlayContext("radio", "artist:5", "Волна по исполнителю YASMI").homeStation())
        assertEquals("YASMI", PlayContext("artist", "5", "YASMI").homeStation().title)
        assertEquals("Suspense", PlayContext("radio", "album:33", "Волна по альбому «Suspense»").homeStation().title)
    }
    @Test fun sameSeedDifferentMode() {
        assertTrue(PlayContext("radio", HOME_SEED, "Встряхнуть волну").homeStation().canReturn)
        assertFalse(PlayContext("radio", HOME_SEED, "Назад к привычному").homeStation().canReturn)
        assertTrue(isHomeReturn(" Назад к привычному! "))
        assertFalse(isHomeReturn("Настроить волну"))
    }
    @Test fun stationIds() {
        assertEquals(listOf("artist:5","genre:6"), Card(Kind.WAVE, "artist:5,genre:6", "Рок").stationSeeds())
        assertEquals(listOf("mood:5"), Card(Kind.WAVE, "opaque", "Рок", seeds=listOf("mood:5")).stationSeeds())
    }
}
