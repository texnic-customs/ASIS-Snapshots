package music.tune.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PublicIssuesPanelTest {
    private fun issue(number: Any) = JSONObject().put("number", number)
        .put("state", "open").put("title", "Текст").put("body", "Нет строки")

    @Test fun pagesUseOnlyThePublicRepositoryAndNoCredentials() {
        val request = PublicIssues.request(7)
        assertEquals("GET", request.method)
        assertEquals("https://api.github.com/repos/texnic-customs/ASIS/issues?state=open&sort=created&direction=desc&per_page=10&page=7",
            request.url.toString())
        assertEquals(setOf("Accept", "User-Agent"), request.headers.names())
        assertNull(request.body)
        assertThrows(IllegalArgumentException::class.java) { PublicIssues.request(0) }
    }

    @Test fun ignorePullRequestsClosedForeignAndDuplicateRows() {
        val rows = JSONArray().put(issue(1).put("pull_request", JSONObject.NULL))
            .put(issue(2).put("state", "closed"))
            .put(issue(3).put("repository_url", "https://api.github.com/repos/other/ASIS"))
            .put(issue(4)).put(issue(4)).put(JSONObject.NULL)
        val page = PublicIssues.parse(rows, null)
        assertEquals(listOf(4), page.issues.map { it.number })
        assertFalse(page.more)
        assertTrue(PublicIssues.parse(JSONArray(), null).issues.isEmpty())
    }

    @Test fun requirePositiveIntegerAndNeverUseResponseUrls() {
        val rows = JSONArray()
        listOf(-1, 0, "1", "1/../../pulls", 3.5, Long.MAX_VALUE).forEach { rows.put(issue(it)) }
        rows.put(issue(23L).put("html_url", "https://example.invalid/other")
            .put("body", "[Ссылка](https://example.invalid)\r\n\u202EТекст"))
        val found = PublicIssues.parse(rows, null).issues.single()
        assertEquals("https://github.com/texnic-customs/ASIS/issues/23", found.url)
        assertEquals("[Ссылка](https://example.invalid)\n Текст", found.body)
        assertThrows(IllegalArgumentException::class.java) { PublicIssues.Issue(-1, "", "") }
    }

    @Test fun continuePastPullRequestsWithoutUsingLinkDestinations() {
        val page = PublicIssues.parse(JSONArray().put(issue(1).put("pull_request", JSONObject())),
            "<https://example.invalid/other>; rel=\"next\", <https://example.invalid/>; rel=\"last\"")
        assertTrue(page.issues.isEmpty())
        assertTrue(page.more)
        assertEquals("api.github.com", PublicIssues.request(2).url.host)
        assertFalse(PublicIssues.parse(JSONArray(), "<https://example.invalid/>; rel=\"prev\"").more)
    }

    @Test fun capUntrustedTextAndPageLength() {
        val rows = JSONArray()
        for (i in 1..15) rows.put(issue(i).put("body", "я".repeat(10_000)))
        val page = PublicIssues.parse(rows, null)
        assertEquals(10, page.issues.size)
        assertTrue(page.issues.first().body.endsWith("…"))
        assertTrue(page.issues.first().body.length <= 4097)
    }
}
