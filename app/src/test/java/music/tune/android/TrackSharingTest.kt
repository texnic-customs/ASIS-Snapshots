package music.tune.android

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TrackSharingTest {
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
        assertEquals(url, AsisLinks.share(single.copy(alternate = true)))
        assertEquals(single.publicLink(), AsisLinks.canonical(url))
        assertEquals(single.publicLink(), AsisLinks.extract("Послушай\n$url."))
        assertEquals(single.publicLink(), AsisLinks.canonical("asis://track/140429031?album=37161748"))
        val track = single.copy(album = null)
        assertEquals(url.substringBefore('&'), AsisLinks.share(track))
        assertEquals(track.publicLink(), AsisLinks.canonical("asis://track/140429031"))
        assertEquals(track.publicLink(), AsisLinks.canonical(url.substringBefore('&')))
        assertEquals(url.substringBefore('&'), AsisLinks.share(single.copy(album = single.album!!.copy(id = "900000011"))))
        assertNull(AsisLinks.share(single.copy(uploaded = true)))
        assertNull(AsisLinks.share(single.copy(id = "9123456789")))
        assertNull(AsisLinks.share(single.copy(id = "content://private/test")))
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
            assertNull(link, AsisLinks.canonical(link))
            assertNull(link, AsisLinks.extract(link))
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
