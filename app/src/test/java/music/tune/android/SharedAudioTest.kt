package music.tune.android
import org.junit.Test
import org.junit.Assert.*
import java.io.File

class SharedAudioTest {
    @Test fun sharedSongsAreSearchableWithNoPersonalFiles() {
        val assets = File("src/main/assets")
        val catalog = SharedAudio.parse(File(assets, "asis-library.json").readText(), File(assets, "library210.pub").readBytes())
        fun find(q: String, local: List<Track> = emptyList()) = PersonalSongs.sharedSearch(q, local, catalog.tracks::get)
        val now = find("сейчас").single()
        assertEquals(PersonalSongs.SHARED_NOW, now.id)
        assertTrue(AlternateVersions.isSyntheticTrackId(now.id))
        assertNull(now.publicLink())
        assertTrue(now.cover.orEmpty().contains(".a.26642964-"))
        assertEquals(now.album?.cover,now.cover)
        assertTrue(find("4 утра в Лондоне").single().cover.orEmpty().contains(".a.41355581-"))
        assertFalse(PersonalSongs.personalId(now.id))
        assertEquals(now, find("newlightchild").single())
        assertEquals(now, find("Нью Лайт Чайлд сейчас").single())
        assertEquals(PersonalSongs.LONDON, find("4 утра в Лондоне").single().id)
        assertEquals(PersonalSongs.CIRCUS, find("na Circus").single().id)
        assertTrue(find("сейчас", listOf(PersonalSongs.now)).isEmpty())
        assertTrue(PersonalSongs.sharedSearch("сейчас", emptyList()) { null }.isEmpty())
        assertTrue(PersonalSongs.sharedSearch("сейчас", emptyList()) { catalog.tracks[it]?.copy(album="5") }.isEmpty())
        assertTrue(find("Other Singer").isEmpty())
        assertTrue(find("").isEmpty())
        val results = SearchResults(listOf(PersonalSongs.london, now), emptyList(), null, false)
        assertEquals(now, SearchAliases.preferPersonal("сейчас", results).tracks.first())
    }

    @Test fun signedBundleAndTamper(){
        val assets=File("src/main/assets")
        val key=File(assets,"library210.pub").readBytes()
        val raw=File(assets,"asis-library.json").readText()
        val song=SharedAudio.parse(raw,key).tracks.getValue("143970958")
        assertEquals("38638490",song.album)
        assertTrue(song.url.endsWith(".mp3"))
        assertTrue(runCatching{SharedAudio.parse(raw.replace("143970958","143970959"),key)}.isFailure)
    }

    @Test fun matchingAlbumInsertsOnlyMissingTracksAndPreservesDiscs() {
        val album=Card(Kind.ALBUM,"26642964","IN MY DNA",cover="album")
        val song=PersonalSongs.now.copy(id=PersonalSongs.SHARED_NOW,cover=null)
        val before=MusicPage(album,listOf(song.copy(id="1",title="Song A"),song.copy(id="2",title="Song B")),disks=listOf(1,1))
        val after=before.withLibrarySongs(listOf(song,song,PersonalSongs.circus))
        assertEquals(listOf("1","2",PersonalSongs.SHARED_NOW),after.tracks.map { it.id })
        assertEquals("album",after.tracks.last().cover)
        assertEquals(listOf(1,2),after.disks)
        assertEquals(3,after.card.trackCount)
        assertEquals(3,after.withLibrarySongs(listOf(song)).tracks.size)
        val local=MusicPage(album,listOf(PersonalSongs.now)).withLibrarySongs(listOf(song))
        assertEquals(listOf(PersonalSongs.NOW),local.tracks.map { it.id })
    }

    @Test fun coversAreBoundToPublicAlbumOrLibraryOnly() {
        val album="26642964"
        val path="music-avatars.music.yandex.net/get-music-content/9837803/eb558b41.a.26642964-1/%%"
        assertEquals(path,SharedAudio.albumCover(album,"https://"+path))
        assertNull(SharedAudio.albumCover("10",path))
        assertNull(SharedAudio.albumCover(album,"file:///secret"))
        assertNull(SharedAudio.albumCover(album,path+"?token=test"))
        val hash="a".repeat(64)
        val url=SharedAudio.artwork(org.json.JSONObject().put("picture",hash),"0")!!
        assertEquals(SharedAudio.BASE+"cover-"+hash+".jpg",url)
        assertEquals(url,watchArtwork(url))
        assertNull(watchArtwork(url+"?secret=1"))
        val entry=SharedAudio.Entry("0","",AudioPin("123",hash,4096),90000,url,"Tester","Track")
        val track=PersonalSongs.sharedTrack("123"){entry}!!
        assertNull(track.album)
        assertEquals(url,track.cover)
        assertEquals("Track",track.title)
    }
}
