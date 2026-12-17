package music.tune.android

import java.io.IOException
import java.security.KeyStoreException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ModerationApiTest {
    private val ticket = "ab".repeat(32)
    private val sessionKey = "cd".repeat(32)
    private val ownerKey = "01".repeat(32)
    private val origin = "https://asis-music.pages.dev"
    private val grant get() = ModerationAccess.request(ByteArray(32) { 1 })
    private val session get() = JSONObject().put("session", sessionKey)
        .put("expires", System.currentTimeMillis() / 1000 + 600)
    private val row get() = JSONObject().put("id", 17).put("kind", "lyrics").put("state", "pending")
        .put("track", "111").put("album", "222").put("duration", 123000).put("stamp", 9500)
        .put("lang", "ru").put("source", "Example").put("content", "Lines")
    private fun page(vararg rows: JSONObject) = JSONObject().put("owner", true).put("items", JSONArray(rows.toList()))
    private fun body(request: Request): JSONObject {
        val buffer = Buffer()
        requireNotNull(request.body).writeTo(buffer)
        return JSONObject(buffer.readUtf8())
    }
    private fun reply(request: Request, data: Any, status: Int = 200, type: String = "application/json") =
        Response.Builder().protocol(Protocol.HTTP_1_1).request(request).code(status).message("test")
            .body(data.toString().toResponseBody(type.toMediaType())).build()

    private fun connected(active: () -> Boolean = { true }, send: (Request) -> Response) =
        ModerationApi.begin({ grant }, active) { req ->
            when (req.url.pathSegments.last()) {
                "session" -> reply(req, JSONObject().put("ticket", ticket))
                "redeem" -> reply(req, session)
                else -> send(req)
            }
        }

    @Test fun credentialsOnlyReachIntendedEndpointsAndNeverAppearInUrls() {
        val requests = mutableListOf<String>()
        val opened = ModerationApi.begin({ grant }, { true }) { req ->
            val path = req.url.pathSegments.last()
            requests.add(path)
            assertEquals("$origin/api/$path", req.url.toString())
            assertEquals("POST", req.method)
            assertEquals("application/json", req.body?.contentType().toString())
            assertEquals(origin, req.header("Origin"))
            assertEquals("no-store", req.header("Cache-Control"))
            assertNull(req.header("Cookie"))
            val auth = req.header("Authorization")
            when (path) {
                "session" -> {
                    assertEquals("Bearer $ownerKey", auth)
                    reply(req, JSONObject().put("ticket", ticket))
                }
                "redeem" -> {
                    assertNull(auth)
                    assertEquals(ticket, body(req).getString("ticket"))
                    reply(req, session)
                }
                else -> {
                    assertEquals("Bearer $sessionKey", auth)
                    assertFalse(body(req).toString().contains(sessionKey))
                    if (path == "queue") {
                        assertEquals(42L, body(req).getLong("before"))
                        reply(req, page(row))
                    } else {
                        if (path == "decide") {
                            val data = body(req)
                            assertEquals(17L, data.getLong("id"))
                            assertEquals("approved", data.getString("action"))
                            assertTrue(data.getBoolean("verified"))
                            assertEquals(3, data.length())
                        }
                        reply(req, JSONObject().put("ok", true))
                    }
                }
            }
        }
        assertFalse(opened.expired)
        assertFalse(opened.toString().contains(sessionKey))
        val item = opened.page(42).single()
        assertEquals(listOf("approved", "revise", "rejected", "withdrawn"), item.actions)
        assertEquals(9500L, item.stamp)
        assertEquals("Lines", item.content)
        assertFalse(item.toString().contains(item.content))
        assertThrows(ModerationFailure::class.java) { opened.decide(item, "approved") }
        assertThrows(ModerationFailure::class.java) { opened.decide(item, "confirmed") }
        opened.decide(item, "approved", verified = true)
        opened.end()
        opened.end()
        assertTrue(opened.expired)
        assertThrows(ModerationFailure::class.java) { opened.page() }
        assertEquals(listOf("session", "redeem", "queue", "decide", "end"), requests)
    }

    @Test fun rejectWrongHostPathHeadersAndExpiredGrant() {
        for (path in listOf("https://other.org", "session?x", "../session", "queue#fragment")) {
            assertThrows(IllegalArgumentException::class.java) { ModerationApi.request(path, JSONObject(), ownerKey) }
        }
        assertThrows(IllegalArgumentException::class.java) { ModerationApi.request("queue", JSONObject()) }
        assertThrows(IllegalArgumentException::class.java) { ModerationApi.request("redeem", JSONObject(), ownerKey) }
        assertThrows(IllegalArgumentException::class.java) { ModerationApi.request("queue", JSONObject(), "invalid") }
        for (invalid in listOf(session.put("expires", 1), session.put("session", "invalid"), session.put("expires", "3"))) {
            assertThrows(ModerationFailure::class.java) {
                ModerationApi.begin({ grant }, { true }) { req ->
                    if (req.url.encodedPath == "/api/session") reply(req, JSONObject().put("ticket", ticket))
                    else reply(req, invalid)
                }
            }
        }
    }

    @Test fun backgroundOrRevokedGrantCannotReadOrDecide() {
        assertThrows(ModerationFailure::class.java) {
            ModerationApi.begin({ error("unlock should not run") }, { false }) { error("unexpected call") }
        }
        var visible = true
        val calls = mutableListOf<String>()
        val opened = connected({ visible }) { req ->
            calls.add(req.url.pathSegments.last())
            visible = false
            reply(req, page(row))
        }
        assertThrows(ModerationFailure::class.java) { opened.page() }
        assertThrows(ModerationFailure::class.java) { opened.page() }
        opened.end()
        assertEquals(listOf("queue", "end"), calls)
    }

    @Test fun lateRedeemIsRevokedWhenScreenClosed() {
        var visible = true
        val calls = mutableListOf<String>()
        assertThrows(ModerationFailure::class.java) {
            ModerationApi.begin({ grant }, { visible }) { req ->
                val path = req.url.pathSegments.last()
                calls.add(path)
                when (path) {
                    "session" -> reply(req, JSONObject().put("ticket", ticket))
                    "redeem" -> { visible = false; reply(req, session) }
                    else -> reply(req, JSONObject().put("ok", true))
                }
            }
        }
        assertEquals(listOf("session", "redeem", "end"), calls)
    }

    @Test fun keysNetworkAndServerErrorsAreDistinctAndRedacted() {
        val keyFailure = assertThrows(ModerationFailure::class.java) {
            ModerationApi.begin({ throw KeyStoreException(ownerKey) }, { true }) { error("unexpected call") }
        }
        assertFalse(keyFailure.retryable)
        assertFalse(keyFailure.message.contains(ownerKey))
        assertNull(keyFailure.cause)
        val network = assertThrows(ModerationFailure::class.java) {
            connected { throw IOException(ticket) }.page()
        }
        assertTrue(network.retryable)
        assertFalse(network.message.contains(ticket))
        assertNull(network.cause)
        for (status in listOf(401, 403, 429, 500)) {
            val opened = connected { req -> reply(req, sessionKey, status) }
            val failure = assertThrows(ModerationFailure::class.java) { opened.page() }
            assertEquals(status, failure.status)
            assertEquals(status == 401 || status == 403, opened.expired)
            assertEquals(status == 429 || status == 500, failure.retryable)
            assertFalse(failure.message.contains(sessionKey))
        }
    }

    @Test fun networkFailuresHaveDistinctSafeExplanations() {
        val failures = listOf(java.net.UnknownHostException(ticket),
            javax.net.ssl.SSLException(ticket), java.net.SocketTimeoutException(ticket))
        val reasons = failures.map { problem ->
            val error = assertThrows(ModerationFailure::class.java) {
                connected { throw problem }.page()
            }
            assertTrue(error.retryable)
            assertFalse(error.message.contains(ticket))
            error.message
        }
        assertEquals(3, reasons.distinct().size)
    }

    @Test fun onlyInterruptedReadsGetOneNewConnectionAndKeepTheCursor() {
        var count = 0
        val opened = connected { request ->
            assertEquals(42, body(request).getInt("before"))
            assertTrue(request.body!!.isOneShot())
            if (++count == 1) {
                assertNull(request.header("Connection"))
                throw java.net.SocketException("reset")
            }
            assertEquals("close", request.header("Connection"))
            assertEquals("Bearer $sessionKey", request.header("Authorization"))
            reply(request, page(row))
        }
        assertEquals(17L, opened.page(42).single().id)
        assertEquals(2, count)
        var attempts = 0
        val offline = connected { attempts++; throw java.io.EOFException(ticket) }
        val error = assertThrows(ModerationFailure::class.java) { offline.page() }
        assertEquals(2, attempts)
        assertTrue(error.message.startsWith("Загрузка очереди"))
        assertFalse(error.message.contains(ticket))
        assertFalse(offline.expired)
    }

    @Test fun neverReplayDecisionsOrOneUseCredentials() {
        for (stage in listOf("session", "redeem")) {
            var attempts = 0
            val error = assertThrows(ModerationFailure::class.java) {
                ModerationApi.begin({ grant }, { true }) { req ->
                    assertTrue(req.body!!.isOneShot())
                    if (req.url.pathSegments.last() == stage) {
                        attempts++
                        throw java.net.ConnectException(ownerKey)
                    }
                    reply(req, JSONObject().put("ticket", ticket))
                }
            }
            assertEquals(1, attempts)
            assertFalse(error.message.contains(ownerKey))
            assertTrue(error.message.startsWith(if (stage == "session") "Вход" else "Получение сеанса"))
        }
        var decisions = 0
        val opened = connected { req ->
            if (req.url.encodedPath == "/api/queue") reply(req, page(row))
            else {
                assertTrue(req.body!!.isOneShot())
                decisions++
                throw java.net.SocketException("reset")
            }
        }
        val item = opened.page().single()
        assertThrows(ModerationFailure::class.java) { opened.decide(item, "approved", true) }
        assertEquals(1, decisions)
    }

    @Test fun noRetryAfterRevocationOrCertificateFailure() {
        var active = true
        var calls = 0
        val revoked = connected({ active }) {
            calls++
            active = false
            throw IOException("offline")
        }
        assertThrows(ModerationFailure::class.java) { revoked.page() }
        assertEquals(1, calls)
        calls = 0
        val tls = connected { calls++; throw javax.net.ssl.SSLPeerUnverifiedException("certificate") }
        assertThrows(ModerationFailure::class.java) { tls.page() }
        assertEquals(1, calls)
    }

    @Test fun reportActionsAndConflictMustNotRetryDecision() {
        for (kind in listOf("mute", "missing", "timing")) {
            var decisions = 0
            val opened = connected { req ->
                if (req.url.encodedPath == "/api/queue") reply(req, page(row.put("kind", kind)))
                else {
                    decisions++
                    assertFalse(body(req).has("verified"))
                    reply(req, JSONObject(), 409)
                }
            }
            val item = opened.page().single()
            assertEquals(listOf("confirmed", "absent", "edition", "duplicate"), item.actions)
            assertThrows(ModerationFailure::class.java) { opened.decide(item, "approved", true) }
            val failure = assertThrows(ModerationFailure::class.java) { opened.decide(item, "absent") }
            assertEquals(409, failure.status)
            assertFalse(failure.retryable)
            assertEquals(1, decisions)
            assertFalse(opened.expired)
        }
    }

    @Test fun queueRejectsUnexpectedContentAndInvalidPagination() {
        for (invalid in listOf(page(row).put("owner", false), page(row, row), page(row.put("id", 42)),
            page(row.put("album", "1?leak")), page(row.put("duration", 0)), page(row.put("kind", "invalid")),
            page(row.put("state", "confirmed")), page(row.put("content", "x".repeat(48001))),
            page(*(1..26).map { row.put("id", 42 - it) }.toTypedArray()))) {
            assertThrows(ModerationFailure::class.java) { connected { reply(it, invalid) }.page(42) }
        }
        assertThrows(ModerationFailure::class.java) { connected { reply(it, page(), type = "text/html") }.page() }
        assertTrue(connected { reply(it, page()) }.page().isEmpty())
    }
}
