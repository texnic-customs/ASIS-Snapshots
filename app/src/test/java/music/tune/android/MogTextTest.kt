package music.tune.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MogTextTest {
    private val song = Track("123","Туча",listOf(Card(Kind.ARTIST,"12","Miyagi")),
        duration=184615L,album=Card(Kind.ALBUM,"45","SUSPENSE"))
    private val html = """
        <script type="application/ld+json">[{"@type":"MusicRecording","name":"Туча",
          "byArtist":{"name":"Miyagi"},"inAlbum":{"name":"SUSPENSE"},
          "url":"https://mogtext.com/song/miyagi-tucha/","recordingOf":{"lyrics":{"text":"fragment"}}}]</script>
        <section><pre class="lyrics-text" id="lyrics-pre-original" data-site>[Куплет]
        Раз &amp; два
        Три</pre><div>Промо</div><pre class="lyrics-text" data-site>Четыре &#x266b;
        Пять</pre></section><pre class="lyrics-text" data-site>Посторонняя секция</pre>
    """.trimIndent()

    @Test fun joinsOnlyOriginalBlocksWithoutTurningTeaserIntoText() {
        val result = MogText.parse(song,html)
        assertEquals(LyricsSource.MOGTEXT,result.source)
        assertEquals(listOf("Раз & два","Три","Четыре ♫","Пять"),result.lines.map { it.text })
        assertTrue(result.lines.all { it.position == null })
        assertTrue(MogText.parse(song,html.substringBefore("<section>")).lines.isEmpty())
        assertTrue(MogText.parse(song,html.replace("Три","<script>alert(1)</script>")).lines.isEmpty())
    }

    @Test fun rejectsPrivateTracksAndOtherReleases() {
        for (other in listOf(song.copy(uploaded=true),song.copy(duration=160000),
            song.copy(album=Card(Kind.ALBUM,"49","Другой")),song.copy(artists=song.artists+Card(Kind.ARTIST,"850000000","Личный")),
            song.copy(title="https://example.org"),song.copy(mediaType="podcast_episode"))) {
            assertNull(MogText.url(other))
        }
        assertTrue(MogText.parse(song,html.replace("Miyagi","Другой")).lines.isEmpty())
        assertTrue(MogText.parse(song,html.replace("SUSPENSE","LIVE")).lines.isEmpty())
        assertNull(MogText.url(song.copy(title="Нутро",duration=228000L)))
        assertEquals("https://mogtext.com/song/endshpil-ruiny/",MogText.url(song.copy(title="Руины",duration=192000L)))
        assertEquals("https://mogtext.com/song/miyagi-pamyat/",MogText.url(song.copy(title="Память",duration=167890L)))
    }

    @Test fun otherArtistsRequireTheSameAlbumAndAllCredits() {
        val duet=song.copy(title="Звук",artists=song.artists + Card(Kind.ARTIST,"34","Test"),album=Card(Kind.ALBUM,"1","Студия"))
        val data=html.replace("Туча","Звук").replace("miyagi-tucha","miyagi-test-zvuk")
            .replace("SUSPENSE","Студия").replace("Miyagi","Miyagi & Test")
        assertEquals(4,MogText.parse(duet,data).lines.size)
        assertTrue(MogText.parse(duet,data.replace(" & Test","")).lines.isEmpty())
        assertTrue(MogText.parse(duet,data.replace("Студия","Чужой альбом")).lines.isEmpty())
    }

    @Test fun searchesSecondIndexOnlyWhenMissing() {
        val requested = mutableListOf<String>()
        val query = requireNotNull(lyricsQuery(song))
        val lines=lookupLrclib(song,query,false) { path ->
            requested += path
            if (path!=query.retryPath) JSONArray() else JSONArray().put(JSONObject()
                .put("trackName","Туча").put("artistName","Miyagi").put("duration",185)
                .put("syncedLyrics","[00:04.00]Проверка"))
        }
        assertEquals(listOf(query.lrclibPath,query.retryPath),requested)
        assertEquals(4000L,lines.single().position)
    }
    @Test fun allSixteenPublicRecordsResolveToTheirOwnPages() {
        val songs = listOf(
            Triple("Туча", "Miyagi", 184615L),
            Triple("Promises", "Miyagi & onna badvibes", 203077L),
            Triple("Дорога", "Miyagi, Mav-d & TumaniYO", 240000L),
            Triple("Zatoichi", "Miyagi & PAPILLON", 237419L),
            Triple("Руины", "Miyagi, Эндшпиль & TumaniYO", 192000L),
            Triple("Бездна", "Miyagi, Эндшпиль & Mav-d", 240000L),
            Triple("Нутро", "Miyagi, Ollane & TumaniYO", 259385L),
            Triple("LaRusso", "Miyagi & onna badvibes", 187846L),
            Triple("Плотный", "Miyagi, Mav-d & Bufo", 183692L),
            Triple("Donations", "Miyagi, onna badvibes & badta", 195692L),
            Triple("Сети", "Miyagi, даена & Hloy", 182769L),
            Triple("Stalker", "Miyagi & KADI", 162231L),
            Triple("Костры", "Miyagi & Castle", 241615L),
            Triple("На дне", "Miyagi & Эндшпиль", 215538L),
            Triple("15", "Miyagi, Эндшпиль & MATRANG", 270923L),
            Triple("Память", "Miyagi", 167889L),
        )
        val pages=songs.map { (title,names,duration) ->
            val artists=names.split(", "," & ").map { Card(Kind.ARTIST,"17",it) }
            val current=song.copy(title=title,duration=duration,artists=artists)
            val target=requireNotNull(MogText.url(current))
            val data=html.replace("Туча",title).replace("Miyagi",names)
                .replace("https://mogtext.com/song/miyagi-tucha/",target)
            assertEquals(title,4,MogText.parse(current,data).lines.size)
            assertFalse(MogText.isAlbumTrack(current.copy(duration=duration+3001)))
            target
        }
        assertEquals(16,pages.distinct().size)
    }
}
