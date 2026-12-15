package music.tune.android

import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PersonalMusicTest {
    private val assets = File("src/main/assets")
    private val local = PersonalSongs.tracks
    @Test fun localSearchAndStorage() {
        listOf("сейчас", "СЕЙЧАС", "newlightchild", "New Light Child сейчас", "Neon Child сейчас", "неон чайлд").forEach {
            assertEquals(it,PersonalSongs.NOW,PersonalSongs.search(local,it).first().id)
        }
        listOf("4 am in London", "4 утра в Лондоне", "T-FEST", "T fest 4 am").forEach {
            assertEquals(it,PersonalSongs.LONDON,PersonalSongs.search(local,it).first().id)
        }
        assertTrue(PersonalSongs.search(local,"FACE 4 утра").isEmpty())
        assertTrue(PersonalSongs.search(local,"").isEmpty())
        assertTrue(AlternateVersions.isSyntheticTrackId(PersonalSongs.NOW))
        assertFalse(AlternateVersions.isSyntheticTrackId(PersonalSongs.LONDON))
        assertTrue(PersonalSongs.personalId("823456789123456"))
        for (track in local) {
            val copy=Track.parse(track.stored())!!
            assertEquals(track.artistText,copy.artistText)
            assertEquals(track.id,copy.id)
            assertFalse(copy.unavailable)
        }
    }
    @Test fun fullIndexUsesOnlyPinnedSources() {
        fun read(name: String) = JSONObject(File(assets,name).readText())
        val fc=read("fc.json")
        val tune=read("tune.json")
        val list=AlternateVersions.mergeCatalogs(tune,fc)!!
        assertEquals(4245,list.audio.size)
        assertEquals(950,list.audio.keys.count { AlternateVersions.isSyntheticTrackId(it) })
        assertFalse(list.audio.keys.any(PersonalSongs::personalId))
        val pins=AudioPin.read(File(assets,"pins.tsv").readLines())
        assertEquals(4253,pins.size)
        for(index in listOf(list,AlternateVersions.parse(fc),AlternateVersions.parseCatalog(tune))) {
            for ((id,url) in index.audio) {
                assertEquals(id,pins.getValue(url).id)
                assertEquals(index.audioRev.getValue(id),pins.getValue(url).hash)
            }
        }
        assertFalse(list.audio.containsKey("146081953"))
        local.forEach { assertFalse(list.audio.containsKey(it.id)) }
        assertTrue(list.audio.containsKey("106897084"))
        assertTrue(list.audio.containsKey("600000001000064"))
        assertTrue(list.audio.containsKey("50941920"))
        assertTrue(list.audio.containsKey("142512511"))
        assertTrue(list.audio.containsKey("129100862"))
    }
    @Test fun creditsRequireExactCompleteLineup() {
        val rows=File(assets,"catalog.tsv").readLines().map { it.split('\t') }
        val credited=rows.filter { it.size>4 }
        assertEquals(3287,credited.size)
        val tracks=credited.map { AlternateVersions.bundledEntry(it) }
        assertTrue(tracks.all { track -> track.artists.all { it.id.isNotBlank() } })
        assertEquals(3220,tracks.count { it.cover!=null })
        assertEquals(listOf("160970","4623000"),tracks.single { it.id=="129100862" }.artists.map { it.id })
        assertEquals("23300354",tracks.single { it.id=="142512511" }.artists.single().id)
        val row=credited.single { it[0]=="62804782" }
        assertEquals(3,AlternateVersions.bundledEntry(row).artists.size)
        for (broken in listOf(row.dropLast(2), row.dropLast(1), row.dropLast(1)+"mismatch",
            row.toMutableList().apply { this[5]="-1" }, row.toMutableList().apply { this[5]=this[7] })) {
            val fallback=AlternateVersions.bundledEntry(broken)
            assertEquals("",fallback.artists.single().id)
            assertEquals(row[2],fallback.artistText)
        }
        val badCover=row.toMutableList().apply { this[4]="https://other.example/p.jpg" }
        assertNull(AlternateVersions.bundledEntry(badCover).cover)
    }
    @Test fun recoveredTracksKeepExactCreditsAndDistinctAudio() {
        val index = AlternateVersions.parse(JSONObject(File(assets, "fc.json").readText()))
        val pins = AudioPin.read(File(assets, "pins.tsv").readLines())
        val rows = File(assets, "catalog.tsv").readLines().map { it.split('\t') }
        val expected = listOf(
            Triple("69795", "Barry Bonds", listOf("644", "3504")),
            Triple("60441412", "Коля, Коля", listOf("7714432")),
            Triple("60441416", "Ешка", listOf("7714432")),
            Triple("60441417", "Ralph Lauren", listOf("7714432")),
            Triple("60441422", "Фенилэтиламин", listOf("7714432")),
            Triple("121906359", "Больше не фагаю", listOf("9778349", "7227221"))
        )
        for ((id, title, artists) in expected) {
            val track = AlternateVersions.bundledEntry(rows.single { it[0] == id })
            assertEquals(title, track.title)
            assertEquals(artists, track.artists.map { it.id })
            assertNotNull(track.cover)
            assertEquals(track.duration, index.audioDurations.getValue(id))
            val pin = pins.getValue(index.audio.getValue(id))
            assertEquals(id, pin.id)
            assertEquals(1, pins.values.count { it.hash == pin.hash })
        }
        assertTrue(index.audio.getValue("69795").endsWith("/tracks/69795.flac"))
    }
    @Test fun expandedReleasesHaveArtworkArtistLinksAndPinnedAudio() {
        val list=AlternateVersions.parse(JSONObject(File(assets,"fc.json").readText()))
        val indexed=AlternateVersions.resolveSearchableTracks(list,emptyList())
        for ((id,title,artist) in listOf(
            Triple("600000827772936","Hate Love","5330511"),
            Triple("600000000000001","Cherry Bomb","593298"),
            Triple("700000638049684","Русское поле","25776319"),
            Triple("990447539844","Co'n'dorn","755171"),
            Triple("600000827773560","ПРОКЛЯТАЯ ПЕЧАТЬ","5330511")
        )) {
            val t=indexed.getValue(id)
            assertEquals(title,t.album?.title)
            assertEquals(artist,t.artists.first().id)
            assertTrue(AlternateVersions.isSyntheticAlbumId(t.album?.id))
            assertTrue(list.audio.containsKey(id))
            assertNotNull(t.cover)
            assertTrue(id in list.byArtist.getValue(artist).first)
        }
    }
    @Test fun rejectsUnlistedHostsAndBadHashes(){
        val address="https://raw.githubusercontent.com/owner/repo/"+"a".repeat(40)+"/tracks/123"
        assertTrue(AudioPin.allowed(address,false))
        assertFalse(AudioPin.allowed(address.replace("https","http"),false))
        assertFalse(AudioPin.allowed(address.replace(".com/",".com.invalid/"),false))
        assertFalse(AudioPin.allowed(address+"?untrusted=true",false))
        assertFalse(AudioPin.allowed("https://example.org/a",true))
        val uploaded="https://raw.githubusercontent.com/thetunix/FkCensorDataYMM/ad0ee6770028cc765245509e8c7adffdcc544a46/tracks/u1794145089092471"
        assertTrue(AudioPin.allowed(uploaded,false))
        assertFalse(AudioPin.allowed(uploaded.replace("thetunix","other"),false))
        assertFalse(AudioPin.allowed(uploaded.replace("ad0ee","ad0ef"),false))
        for (pin in listOf(
            AudioPin("x","e69de29bb2d1d6434b8b29ae775ad8c2e48c5391",0),
            AudioPin("y","e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",0)
        )){
            assertTrue(pin.verify(0,pin.start()))
            assertFalse(pin.verify(1,pin.start()))
            assertFalse(pin.verify(0,pin.start().apply{update(0x40.toByte())}))
        }
    }
}
