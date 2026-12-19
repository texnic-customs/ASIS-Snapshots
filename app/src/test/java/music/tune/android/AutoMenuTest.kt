package music.tune.android

import org.junit.Assert.*
import org.junit.Test

class AutoMenuTest {
    private fun card(id: String, owner: String) =
        Card(Kind.PLAYLIST, id, "Плейлист $id", owner = owner)

    @Test fun rootPicksCompactOnlyForSmallLimits() {
        assertEquals(AutoMenu.COMPACT, AutoMenu.root(1))
        assertEquals(AutoMenu.COMPACT, AutoMenu.root(2))
        assertEquals(AutoMenu.COMPACT, AutoMenu.root(3))
        assertEquals(AutoMenu.ROOT, AutoMenu.root(4))
        assertEquals(AutoMenu.ROOT, AutoMenu.root(0))
        assertEquals(AutoMenu.ROOT, AutoMenu.root(-1))
        assertEquals(AutoMenu.ROOT, AutoMenu.root(Int.MAX_VALUE))
    }

    @Test fun tabsAreDistinctBrowsableEntries() {
        assertEquals(4, AutoMenu.tabs.size)
        assertEquals(AutoMenu.tabs.size, AutoMenu.tabs.map { it.id }.distinct().size)
        assertTrue(AutoMenu.tabs.all { it.folder })
        assertTrue(AutoMenu.tabs.all { it.id.isNotBlank() && it.icon.isNotBlank() })
        assertEquals(AutoMenu.tabs.map { it.id }, AutoMenu.tabs.map { AutoMenu.entries[it.id]?.id })
    }

    @Test fun entryIdsAreGloballyUnique() {
        val all = AutoMenu.tabs + AutoMenu.collection + AutoMenu.local + AutoMenu.actions
        assertEquals(all.size, all.map { it.id }.distinct().size)
        assertEquals(all.size, AutoMenu.entries.size)
        assertTrue(AutoMenu.actions.all { !it.folder })
        assertTrue((AutoMenu.tabs + AutoMenu.collection + AutoMenu.local).all { it.folder })
        assertEquals(
            AutoMenu.tabs.map { it.id } + AutoMenu.collection.map { it.id } +
                AutoMenu.local.map { it.id } + AutoMenu.actions.map { it.id },
            AutoMenu.entries.values.map { it.id }
        )
    }

    @Test fun shortcutsRespectOnlineAndOffline() {
        assertEquals(listOf(AutoMenu.WAVE), AutoMenu.shortcuts(false, false, false, false))
        assertEquals(listOf(AutoMenu.RESUME, AutoMenu.WAVE), AutoMenu.shortcuts(true, false, false, false))
        assertEquals(
            listOf(AutoMenu.RESUME, AutoMenu.WAVE, AutoMenu.RANDOM_LIKES),
            AutoMenu.shortcuts(true, true, false, false)
        )
        assertEquals(
            listOf(AutoMenu.WAVE, AutoMenu.RANDOM_LIKES),
            AutoMenu.shortcuts(false, true, false, false)
        )
        assertEquals(
            listOf(AutoMenu.WAVE, AutoMenu.RANDOM_LOCAL),
            AutoMenu.shortcuts(false, false, true, true)
        )
        assertEquals(
            listOf(AutoMenu.WAVE, AutoMenu.RANDOM_LOCAL),
            AutoMenu.shortcuts(false, true, true, true)
        )
        assertEquals(
            listOf(AutoMenu.RANDOM_LOCAL),
            AutoMenu.shortcuts(false, false, true, true).filter { it != AutoMenu.WAVE }
        )
        assertEquals(emptyList<String>(), AutoMenu.shortcuts(false, false, true, false))
    }

    @Test fun voiceMatchesWholeRequestsOnly() {
        assertEquals(AutoMenu.WAVE, AutoMenu.voice("Включи мою волну"))
        assertEquals(AutoMenu.WAVE, AutoMenu.voice("  МОЯ ВОЛНА "))
        assertEquals(AutoMenu.LIKES, AutoMenu.voice("Мои любимые треки"))
        assertEquals(AutoMenu.LIKES, AutoMenu.voice("включи мои треки"))
        assertEquals(AutoMenu.RANDOM_LIKES, AutoMenu.voice("Перемешай любимые"))
        assertEquals(AutoMenu.DOWNLOADS, AutoMenu.voice("Загрузки"))
        assertEquals(AutoMenu.FILES, AutoMenu.voice("  Музыку офлайн  "))
        assertEquals(AutoMenu.PERSONAL, AutoMenu.voice("Личные записи"))
        assertEquals(AutoMenu.RECENT, AutoMenu.voice("Недавно слушал"))
        assertEquals(AutoMenu.RESUME, AutoMenu.voice("Продолжи воспроизведение"))
    }

    @Test fun voiceLeavesSongsSearchable() {
        assertNull(AutoMenu.voice("Трек моя волна"))
        assertNull(AutoMenu.voice("Альбом любимые треки"))
        assertNull(AutoMenu.voice("любимые вперемешку с офлайн"))
        assertNull(AutoMenu.voice("недавний трек"))
        assertNull(AutoMenu.voice("включи"))
        assertEquals(AutoMenu.WAVE, AutoMenu.voice(""))
        assertEquals(AutoMenu.WAVE, AutoMenu.voice("   "))
        assertNull(AutoMenu.voice("Сейчас"))
    }

    @Test fun playlistsDedupByOwnerAndId() {
        val a = card("1", "me")
        val b = card("1", "friend")
        val list = AutoMenu.playlists(listOf(a, a, b), listOf(b, card("2", "me")))
        assertEquals(
            listOf(a to "Мои плейлисты", b to "Мои плейлисты", card("2", "me") to "Сохранённые"),
            list
        )
        assertEquals(listOf(a.id, b.id, card("2", "me").id), list.map { it.first.id })
        assertEquals(2, list.map { it.second }.distinct().size)
    }

    @Test fun playlistIdSeparatesSameIdDifferentOwners() {
        assertNotEquals(AutoMenu.playlistId(card("1", "me")), AutoMenu.playlistId(card("1", "friend")))
        assertEquals(AutoMenu.playlistId(card("1", "me")), AutoMenu.playlistId(card("1", "me")))
        assertTrue(AutoMenu.playlistId(card("1", "me")).startsWith("tune:playlist:"))
    }

    @Test fun playlistsHandleSavedShadowingOwn() {
        val a = card("1", "me")
        assertEquals(listOf(a to "Мои плейлисты"), AutoMenu.playlists(listOf(a), listOf(a)))
        assertEquals(listOf(a to "Сохранённые"), AutoMenu.playlists(emptyList(), listOf(a)))
        assertEquals(emptyList<Pair<Card, String>>(), AutoMenu.playlists(emptyList(), emptyList()))
    }
}
