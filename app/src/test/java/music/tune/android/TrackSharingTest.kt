package music.tune.android

import java.util.Base64
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TrackSharingTest {
    private val asisLinks = TrackLinks("")
    private val site = TrackLinks("asis-music.pages.dev")
    private val album = Card(Kind.ALBUM, "40963745", "Евродэнс")
    private val song = Track("123", "Личное название", listOf(Card(Kind.ARTIST, "1", "Личное имя")),
        cover = "tune-cover:secret.jpg", album = album)
    private val page = "https://asis-music.pages.dev/t/123/40963745"
    private val image = "https://avatars.yandex.net/get-music-content/18172800/bb48ff4b.a.40963745-1/m1000x1000"
    private val example = "WzEsItCV0LLRgNC-0LTRjdC90YEiLCJHU1BEIiwiMTgxNzI4MDAiLCJiYjQ4ZmY0Yi5hLjQwOTYzNzQ1LTEiXQ"

    private fun catalogue(cover: String = image) = JSONObject().put("id", 123).put("title", "Евродэнс")
        .put("available", true).put("type", "music").put("trackSource", "OWN")
        .put("albums", JSONArray().put(JSONObject().put("id", 40963745).put("coverUri", cover)))
        .put("artists", JSONArray().put(JSONObject().put("name", "GSPD")))

    @Test fun albumPreviewUsesOnlyVerifiedAlbumMetadataAndKeepsTheDestination() {
        val source = catalogue().put("id", album.id).put("coverUri", image)
        val local = album.copy(title = "Личное название", subtitle = "Личное имя", cover = "tune-cover:secret.jpg")
        val base = "https://asis-music.pages.dev/c/album/" + album.id
        val url = "$base?m=$example"
        assertEquals(url, site.shareCard(local, source))
        assertEquals(base, site.shareCard(local))
        assertEquals(album.url, site.extract("Альбом\n$url."))
        assertEquals(album.url, site.canonical("asis://card/album/" + album.id + "?m=" + example))
        assertEquals(album.url, site.canonical(base))
        assertEquals(album.url, asisLinks.shareCard(local, source))
        for (invalid in listOf(
            "artist/1?m=a", "users/test/playlists/21?m=a", "album/5?m=a&track=1",
            "album/5?m=", "album/5?m=a?a", "album/5?m=" + "a".repeat(2049), "album/5?foo=a?m=b"
        )) assertNull(invalid, site.canonical("https://asis-music.pages.dev/c/" + invalid))
        for ((key, value) in listOf("available" to false, "id" to "42", "type" to "podcast",
            "coverUri" to image.replace(album.id, "42"), "title" to "file:///private", "artists" to JSONArray())) {
            assertEquals(key, base, site.shareCard(local, JSONObject(source.toString()).put(key, value)))
        }
    }

    @Test fun linkedTrackWaitsForItsActualAlbumRowAndScrollsOnlyOnce() {
        val link = LinkedTrack(song.id)
        val rows = listOf(null, null, song.copy(id = "2"), null, song, song.copy(id = "3"))
        assertNull(link.locate(rows.take(3)) { it?.id })
        assertTrue(link.pending)
        assertEquals(4, link.locate(rows) { it?.id })
        assertFalse(link.pending)
        assertNull(link.locate(rows.reversed()) { it?.id })
        assertNull(LinkedTrack(song.id, pending = false).locate(rows) { it?.id })
        assertEquals(0, LinkedTrack(song.id).locate(listOf(song)) { it.id })
    }

    @Test fun onlyRawPublicFieldsEnterTheUnpaddedUtf8Card() {
        assertEquals(page, site.share(song))
        val url = "$page?m=$example"
        assertEquals(url, site.share(song, catalogue()))
        assertEquals(song.publicLink(), site.canonical(url))
        assertEquals(song.publicLink(), site.extract("Послушай\n$url."))
        assertEquals(asisLinks.share(song), asisLinks.share(song, catalogue()))
        assertEquals(song.publicLink(), TrackReport(song, 0, "Другое", "").link)
        val source = catalogue(image.replace("https://avatars.yandex.net", "music-avatars.music.yandex.net")
            .replace("m1000x1000", "%%"))
        assertEquals(url, site.share(song, source))
        source.put("title", "  А   Б  ")
        source.getJSONArray("artists").put(JSONObject().put("name", " Артист "))
        val encoded = requireNotNull(site.share(song, source)).substringAfter("?m=")
        val metadata = JSONArray(Base64.getUrlDecoder().decode(encoded).toString(Charsets.UTF_8))
        assertEquals(5, metadata.length())
        assertEquals("А Б", metadata.getString(1))
        assertEquals("GSPD, Артист", metadata.getString(2))
        assertEquals("18172800", metadata.get(3))
        assertEquals("bb48ff4b.a.40963745-1", metadata.get(4))
    }

    @Test fun nonPublicMismatchedOrIncompleteResponsesNeverSupplyMetadata() {
        assertNull(site.share(song.copy(uploaded = true), catalogue()))
        assertNull(site.share(song.copy(id = "820000000000001"), catalogue()))
        assertEquals(page.substringBeforeLast('/'), site.share(song.copy(album = null), catalogue()))
        assertEquals(page, site.share(song.copy(unavailable = true), catalogue()))
        assertEquals(page, site.share(song.copy(originalAvailable = false), catalogue()))
        assertEquals(page, site.share(song.copy(mediaType = "podcast_episode"), catalogue()))
        for (invalid in listOf(
            catalogue().put("id", 124), catalogue().put("trackSource", "UGC"),
            catalogue().put("available", false), catalogue().put("available", JSONObject.NULL),
            catalogue().put("type", "podcast_episode"), catalogue().put("artists", JSONArray()),
            catalogue().put("albums", JSONArray().put(JSONObject().put("id", 1).put("coverUri", image))),
            catalogue().put("title", 42), catalogue("tune-cover:private.jpg"), JSONObject()
        )) assertEquals(page, site.share(song, invalid))
    }

    @Test fun unsafeOrLongLabelsAndForeignArtworkFallBackToBareLinks() {
        for (label in listOf("", " ", "а".repeat(161), "x\u202Ey", "x\u2066y", "x\u0000y", "x\ny",
            "x\u2028y", "x\uFFFDy", "<a>", "https://test", "WWW.test", "JaVaScRiPt:alert",
            "mailto:hello", "file:///private", "C:\\private.mp3", "/data/private.mp3")) {
            assertEquals(page, site.share(song, catalogue().put("title", label)))
            assertEquals(page, site.share(song, catalogue().put("artists", JSONArray().put(JSONObject().put("name", label)))))
        }
        assertTrue(requireNotNull(site.share(song, catalogue().put("title", "я".repeat(160)))).startsWith("$page?m="))
        for (invalid in listOf(
            image.replace("40963745", "40963746"), image.replace("18172800", "01"),
            image.replace("m1000x1000", "m200x400"), image.replace("https:", "http:"),
            image.replace(".net/", ".net.evil.example/"), image.replace(".net/", ".net@elsewhere.org/"),
            image.replace("bb48ff4b", "../bb48ff4b"), image + "?token=private", image + "#fragment"
        )) assertEquals(page, site.share(song, catalogue(invalid)))
    }

    @Test fun incomingPreviewIsOpaqueAndCannotChangeTheDestination() {
        val forged = Base64.getUrlEncoder().withoutPadding().encodeToString("https://evil.example/track/1".toByteArray())
        assertEquals(song.publicLink(), site.canonical("$page?m=$forged"))
        assertEquals(song.publicLink(), site.canonical("$page?m=" + "a".repeat(2048)))
        for (bad in listOf("$page?m=", "$page?m=x&m=y", "$page?m=x&album=12", "$page?m=x#1",
            "$page?m=x%2fy", "$page?m=x=", "$page?m=" + "a".repeat(2049), "$page?m=x/y",
            page.substringBeforeLast('/') + "?m=x", "asis://track/123?album=40963745&m=x",
            asisLinks.share(song) + "&m=x")) {
            assertNull(bad, site.canonical(bad))
            assertNull(bad, site.extract(bad))
        }
    }

    @Test fun shortLinksTrustOnlyTheConfiguredSiteAndKeepOldLinksWorking() {
        val host = "asis-example.pages.dev"
        val links = TrackLinks(host)
        val url = "https://$host/t/140429031"
        val full = "$url/37161748"
        assertTrue(links.owns(host))
        assertTrue(links.owns("texnic-customs.github.io"))
        assertFalse(asisLinks.owns(host))
        assertNull(asisLinks.canonical(full))
        assertEquals(full, links.share(single))
        assertEquals(url, links.share(single.copy(album = null)))
        assertEquals(single.publicLink(), links.extract("ASIS\n$full."))
        assertEquals(single.publicLink(), links.canonical(requireNotNull(asisLinks.share(single))))
        assertEquals(single.publicLink(), links.canonical("asis://track/140429031?album=37161748"))
        assertEquals(single.copy(album = null).publicLink(), links.canonical(url))
        for (bad in listOf("$full/", "$url/0", "$url/900000001", "$url?x=1", "$url#other",
            "$url/1/2", "$url/01", "$url%2f1", "https://evil.pages.dev/t/5",
            "https://$host.evil.org/t/123", "http://$host/t/5", "https://$host/t/9123456789")) {
            assertNull(bad, links.extract(bad))
            assertNull(bad, links.canonical(bad))
        }
    }

    @Test fun sharingDoesNotRevealLocalPathsWithSpaces() {
        assertEquals("", plainMetadata("C:\\My Music\\Private album\\track.mp3"))
        assertEquals("", plainMetadata("/storage/emulated/0/My Music/secret.mp3"))
        assertEquals("Трек", plainMetadata("Трек content://local/a b/test.m4a"))
        assertEquals("A / B", plainMetadata("A / B"))
    }

    private val single = Track("140429031", "Гектор", listOf(Card(Kind.ARTIST, "11307507", "ICEGERGERT")),
        album = Card(Kind.ALBUM, "37161748", "Гектор"), duration = 82000)
    @Test fun asisLinksPreserveTrackAndReleaseAndLeaveReportsCanonical() {
        val url = "https://texnic-customs.github.io/asis/?track=140429031&album=37161748"
        assertEquals(url, asisLinks.share(single.copy(alternate = true)))
        assertEquals(single.publicLink(), asisLinks.canonical(url))
        assertEquals(single.publicLink(), asisLinks.extract("Послушай\n$url."))
        assertEquals(single.publicLink(), asisLinks.canonical("asis://track/140429031?album=37161748"))
        val track = single.copy(album = null)
        assertEquals(url.substringBefore('&'), asisLinks.share(track))
        assertEquals(track.publicLink(), asisLinks.canonical("asis://track/140429031"))
        assertEquals(track.publicLink(), asisLinks.canonical(url.substringBefore('&')))
        assertEquals(url.substringBefore('&'), asisLinks.share(single.copy(album = single.album!!.copy(id = "900000011"))))
        assertNull(asisLinks.share(single.copy(uploaded = true)))
        assertNull(asisLinks.share(single.copy(id = "9123456789")))
        assertNull(asisLinks.share(single.copy(id = "content://private/test")))
    }

    @Test fun rejectUntrustedOrAmbiguousSharedLinks() {
        val root = "https://texnic-customs.github.io/asis/?track="
        for (link in listOf(
            root + "001", root + "0", root + "33&album=1&album=2", root + "10&track=31",
            root + "42&album=9000000000", root + "41&album=912345678", root + "1#x",
            root + "11%26album=72", root + "12/", "asis://track/21?redirect=13",
            "asis://track/9123456789", "asis://track/01", "asis://track/user", "asis://artist/123",
            "https://texnic-customs.github.io.other.org/asis/?track=1",
            "https://example.org/?next=" + root + "1"
        )) {
            assertNull(link, asisLinks.canonical(link))
            assertNull(link, asisLinks.extract(link))
        }
    }

    @Test fun sharePreservesEditionEvenWithReplacement() {
        assertEquals("https://music.yandex.ru/album/37161748/track/140429031", single.copy(alternate = true).publicLink())
        assertEquals("https://music.yandex.ru/track/140429031",single.copy(album=null).publicLink())
        assertEquals(single.copy(album=null).publicLink(), single.copy(album=single.album!!.copy(id="900000011")).publicLink())
        for (t in listOf(single.copy(id = "file:///data/example"), single.copy(uploaded = true),
            single.copy(id = "810000000000001"), single.copy(id = "9123456789"))) {
            assertNull(t.publicLink())
            val report = TrackReport(t, 0, "Другое", "")
            assertNull(report.searchQuery)
            assertFalse(report.body.contains(t.id))
            assertFalse(report.body.contains("ID "))
        }
    }

    @Test fun issueIsAPreviewUrlWithSeparateTimingAndNoCredentials() {
        val draft = TrackReport(single, 43900, "Заглушено слово", "таблетками & ещё #1\nновая строка")
        val url = draft.newIssueUrl().toHttpUrl()
        assertEquals("github.com", url.host)
        assertEquals("/texnic-customs/ASIS/issues/new", url.encodedPath)
        assertEquals(draft.body, url.queryParameter("body"))
        assertTrue(draft.body.contains("Момент: 00:43"))
        assertNull(url.queryParameter("labels"))
        assertEquals("censorship.md", url.queryParameter("template"))
        assertFalse(draft.searchQuery!!.contains("таблетками"))
        assertTrue(draft.searchQuery!!.contains("T140429031A37161748"))
        assertEquals("Исполнитель · Трек",Track("1","Трек",listOf(Card(Kind.ARTIST,"","Исполнитель"))).shareCaption())
        assertFalse(plainMetadata("https://example.org/a?token=456").contains("456"))
    }

    @Test fun onlyExactOpenEditionCanBeReused() {
        val report = TrackReport(single, 0, "Другое", "")
        val data = JSONObject("""{"items":[
          {"title":"[Цензура] [T140429031A371617480]","number":21,"state":"open"},
          {"title":"[Цензура] [T140429031A37161748]","number":23,"state":"closed"},
          {"title":"[Текст] [T140429031A37161748]","number":24,"state":"open"},
          {"title":"[Цензура] [T140429031A37161748]","number":42,"state":"open","html_url":"https://example.org"}
        ]}""")
        assertEquals("https://github.com/texnic-customs/ASIS/issues/42", report.matchingIssue(data))
        assertNull(report.copy(track=single.copy(album=null)).matchingIssue(data))
        val lyrics = report.copy(problem = "Нет синхронизации")
        assertTrue(lyrics.matchingIssue(data)!!.endsWith("/24"))
        assertEquals("lyrics.md", lyrics.newIssueUrl().toHttpUrl().queryParameter("template"))
    }

    @Test fun timestampsAndInitials() {
        assertNull(timestampMs("-1:00"))
        assertNull(timestampMs("01:61"))
        assertEquals(43000L, timestampMs("0:43"))
        assertEquals("100:05",reportTimestamp(6005000L))
        assertEquals("МП", artistMonogram("  Марк   Петров  "))
        assertEquals("S", artistMonogram("SABU"))
    }
}
