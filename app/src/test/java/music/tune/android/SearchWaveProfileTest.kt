package music.tune.android

import org.junit.Assert.*
import org.junit.Test

/** Network-free fixtures use the same search merge, track snapshot, ranking and history as playback. */
class SearchWaveProfileTest {
    private fun song(id: Int, artist: Int, title: String = "Вредно") = Track(
        id.toString(), title, listOf(Card(Kind.ARTIST, artist.toString(), "Артист $artist")),
        album = Card(Kind.ALBUM, (id + 100).toString(), "Альбом $id"), duration = 180_000L
    )

    @Test fun bestAndListKeepTheEditionAndExcludeOnlyTheSelectedIdFromTheStation() {
        val selected = song(25, 3)
        val other = song(26, 4)
        val result = mergeSearchResults("Вредно", listOf(other, selected), emptyList(),
            SearchBest.Song(selected), false, emptyList(), emptyList())
        val best = (result.best as SearchBest.Song).track
        val row = result.tracks.single { it.fullId == best.fullId }
        for (track in listOf(best, row)) {
            val seed = requireNotNull(Track.parse(track.stored()))
            assertEquals("25:125", seed.fullId)
            assertEquals("3", seed.artists.single().id)
            assertTrue(AfterTrack.fromSearch(PlayContext("search", "Вредно", "Поиск"), seed))
            val pending = AfterTrack(seed.id)
            assertTrue(pending.requestNext())
            val station = WaveTuning.rank(listOf(seed, other, other, song(27, 5).copy(unavailable=true)),
                emptyList(), WavePreferences())
            val ready = pending.recommendations(station)
            assertEquals(listOf(other.fullId), ready.map { it.fullId })
            assertEquals(AfterTrack.Action.NEXT, pending.finish(ready.isNotEmpty()))
            assertEquals(AfterTrack.Action.KEEP, pending.finish(true))
        }
    }

    @Test fun ineligibleResultsAndExplicitQueuesNeverStartAnAutomaticStation() {
        val song = song(25, 3)
        for (kind in listOf("album", "playlist", "radio", "various")) {
            assertFalse(AfterTrack.fromSearch(PlayContext(kind, song.id), song))
        }
        val search = PlayContext("search", song.title)
        for (item in listOf(song.copy(uploaded = true), song.copy(id = "820000000000033"),
            song.copy(id = PersonalSongs.SHARED_NOW), song.copy(album = song.album!!.copy(releaseType = "podcast")))) {
            assertFalse(AfterTrack.fromSearch(search, item))
        }
    }

    @Test fun returningFromSearchCannotReuseBuiltinSuggestionsOnAnotherOutputOrAccount() {
        val key = WaveReturn.Key("owner", emptySet(), "tuning", localTasteKey("owner"), false,
            setOf("28"), true, true, false, "catalog")
        val bluetooth = BluetoothOutput("Buds", "bt:1", "Buds").profileKey(key.uid)
        fun saved() = WaveReturn().apply {
            started("session", key)
            leave(PlayContext("radio", HOME_SEED, HOME_LABEL, "session"), 100L) {
                listOf(song(25, 1), song(26, 2), song(27, 3), song(28, 4))
            }
            played("25")
        }
        val ready = saved().take(key, 150L, "26") { true }
        assertEquals(listOf("27"), ready?.tracks?.map { it.id })
        assertNotNull(bluetooth)
        for (changed in listOf(key.copy(route = bluetooth), key.copy(route = null),
            key.copy(uid = "other", route = localTasteKey("other")), key.copy(hidden = emptySet()))) {
            val state = saved()
            assertNull(state.take(changed, 150L, "26") { true })
            assertNull(state.take(key, 151L, "26") { true })
        }
    }

    @Test fun persistedBuiltinAndHeadphoneHistoriesRankTheSameRecommendationsIndependently() {
        val local = localTasteKey("a")
        val buds = requireNotNull(BluetoothOutput("Buds", "bt:2", "Buds").profileKey("a"))
        val history = mapOf(
            local to WaveLearning().append(song(10, 2), WaveSignal.COMPLETED, 100L).encode(),
            buds to WaveLearning().append(song(11, 2), WaveSignal.SKIPPED, 100L).encode()
        )
        val prefs = WavePreferences.read(WavePreferences(spacing=false, smart=true).encode())
        fun first(key: String) = WaveTuning.rank(listOf(song(21, 1), song(22, 2)), emptyList(), prefs,
            acoustic = WaveLearning.read(history.getValue(key), 101L)::score).first().id
        assertEquals("22", first(local))
        assertEquals("21", first(buds))
        assertEquals("22", first(local))
        assertFalse(history.containsKey(localTasteKey("b")))
    }
}
