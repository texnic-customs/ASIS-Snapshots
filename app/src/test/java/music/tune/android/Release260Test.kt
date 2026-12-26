package music.tune.android

import org.junit.Test
import org.junit.Assert.*
import java.nio.ByteBuffer
import java.nio.ByteOrder

class Release260Test {
    @Test fun shareAndOpenCards() {
        val links = TrackLinks("asis-music.pages.dev")
        assertNull(links.shareCard(Card(Kind.PLAYLIST,"12","Mix",owner="tune-catalog")))
        assertNull(links.canonical("asis://card/users/tune-catalog/playlists/12"))
        for ((card,path) in listOf(
            Card(Kind.ALBUM,"23","Music") to "album/23",
            Card(Kind.ARTIST,"23","Artist") to "artist/23",
            Card(Kind.PLAYLIST,"12","Mix",owner="test-1") to "users/test-1/playlists/12"
        )) {
            val url="https://asis-music.pages.dev/c/" + path
            assertEquals(url,links.shareCard(card))
            assertEquals(card.url,links.extract("ASIS " + url))
            assertEquals(card.url,links.canonical("asis://card/" + path))
        }
        for (path in listOf("album/0","artist/01","artist/1?next=x","users/../playlists/3","artist/1%2F2","users/a/b/playlists/2"))
            assertNull(links.canonical("asis://card/" + path))
    }

    @Test fun searchOnlyForPublicSongs() {
        val song=Track("25","Title")
        val src=PlayContext("search","Title")
        assertTrue(AfterTrack.fromSearch(src,song))
        assertFalse(AfterTrack.fromSearch(src.copy(kind="album"),song))
        assertFalse(AfterTrack.fromSearch(src,song.copy(mediaType="podcast_episode")))
        assertFalse(AfterTrack.fromSearch(src,song.copy(id="local")))
        assertEquals(listOf("26"),AfterTrack("25").recommendations(listOf(song,song.copy(id="26"),song.copy(id="26"))).map { it.id })
    }

    @Test fun boostRampsAndLimitsStereo() {
        val effect=OutputBoost()
        val pcm=ByteBuffer.allocate(8000*4).order(ByteOrder.nativeOrder())
        repeat(8000) { pcm.putShort(2000).putShort(-2000) }
        pcm.flip()
        effect.process(pcm,48000,2,false)
        assertEquals(2000,pcm.getShort(0).toInt())
        effect.process(pcm,48000,2,true)
        assertEquals(0,pcm.position())
        assertTrue(pcm.getShort(0).toInt() in 2000..2001)
        assertEquals(4000,pcm.getShort(31000).toInt())
        pcm.putShort(0,32767).putShort(2,-32768).putShort(4,0)
        effect.process(pcm,48000,2,true)
        assertTrue(pcm.getShort(0).toInt() in 30000..32766)
        assertTrue(pcm.getShort(2).toInt() in -32767..-30000)
        assertEquals(0,pcm.getShort(4).toInt())
        effect.process(pcm,48000,2,false)
        val before=pcm.array().copyOf()
        effect.process(pcm,48000,2,false)
        assertArrayEquals(before,pcm.array())
    }
}
