package music.tune.android

import kotlinx.coroutines.runBlocking
import okio.Buffer
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SharedLyricDraftTest {
    private val source = Track("4123", "Пример", listOf(Card(Kind.ARTIST, "71", "Исполнитель")),
        album = Card(Kind.ALBUM, "842", "Альбом"), duration = 123_000)
    private val raw = "Первая строка\nВторая строка\nТретья строка\nПоследняя строка"

    @Test fun adminPostsOnlyConfirmedTextAndPublicEdition() {
        val token = "ac".repeat(32)
        var calls = 0
        var valid = true
        val session = ModerationSession(token, System.currentTimeMillis() + 60_000, { valid }) { request ->
            calls++
            assertEquals("https://asis-music.pages.dev/api/library-lyrics", request.url.toString())
            assertEquals("POST", request.method)
            assertEquals("Bearer $token", request.header("Authorization"))
            assertEquals("https://asis-music.pages.dev", request.header("Origin"))
            assertNull(request.header("Cookie"))
            val body = requireNotNull(request.body)
            assertEquals("application/json", body.contentType().toString())
            assertTrue(body.isOneShot())
            val buf = Buffer()
            body.writeTo(buf)
            val payload = JSONObject(buf.readUtf8())
            assertEquals(setOf("track", "album", "rights", "duration", "text", "lang"), payload.keys().asSequence().toSet())
            assertEquals(source.id, payload.getString("track"))
            assertEquals("842", payload.getString("album"))
            assertEquals(123_000L, payload.getLong("duration"))
            assertEquals(raw, payload.getString("text"))
            assertEquals("ru", payload.getString("lang"))
            assertTrue(payload.getBoolean("rights"))
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"ok":true,"version":242,"duplicate":false}""".toResponseBody("application/json".toMediaType()))
                .build()
        }
        assertTrue(runCatching { session.publishLyrics(source, raw, rights = false) }.isFailure)
        assertEquals(0, calls)
        assertEquals(242L, session.publishLyrics(source, raw.replace("\n", "\r\n"), rights = true))
        valid = false
        assertTrue(runCatching { session.publishLyrics(source, raw, rights = true) }.isFailure)
        assertEquals(1, calls)
    }

    @Test fun editedPublicationReplacesOnlyThePreviouslyConfirmedCopy() = runBlocking {
        var local: String? = "Old draft"
        var published: String? = null
        suspend fun publish(original: String?, save: () -> Unit) =
            adoptPublishedLyrics(original, { save() }, { local }) { local = null }
        assertTrue(publish(local) { published = raw })
        assertEquals(raw, local ?: published)
        local = "Old draft"
        assertFalse(publish(local) { local = "Edited while publishing" })
        assertEquals("Edited while publishing", local)
        assertFalse(publish(null) { published = raw })
        assertEquals("Edited while publishing", local)
        assertFalse(publish(local) { throw java.io.IOException() })
        assertEquals("Edited while publishing", local)
        val cancelled = runCatching { publish(local) { throw kotlinx.coroutines.CancellationException() } }
        assertTrue(cancelled.exceptionOrNull() is kotlinx.coroutines.CancellationException)
        assertEquals("Edited while publishing", local)
    }

    @Test fun rejectedPublicationNeverReplaysTheRequest() {
        var count = 0
        val session = ModerationSession("12".repeat(32), System.currentTimeMillis() + 60_000, { true }) {
            count++
            throw java.io.EOFException()
        }
        val error = runCatching { session.publishLyrics(source, raw, rights = true) }.exceptionOrNull()
        assertTrue(error is ModerationFailure)
        assertEquals(1, count)
    }

    @Test fun acceptsPublicSinglesAndMapsOnlyKnownLegacyTrack() {
        val single = SharedLyricDraft.payload(source.copy(album = null, unavailable = true), raw, true)
        assertEquals("0", single.getString("album"))
        assertEquals(PersonalSongs.SHARED_NOW, SharedLyricDraft.publicTrack(PersonalSongs.now).id)
        for (invalid in listOf(source.copy(id = "810000000000022"), source.copy(uploaded = true),
            source.copy(duration = 0), source.copy(album = source.album?.copy(id = "local-key"))))
            assertTrue(runCatching { SharedLyricDraft.payload(invalid, raw, true) }.isFailure)
    }

    @Test fun rejectOversizeInvalidAndEmptyTextAndPreserveUserLrc() {
        for (input in listOf(" ", "https://example.net", "x".repeat(601), "song\n".repeat(801),
            ("a".repeat(500) + "\n").repeat(98), "broken\u0000text")) {
            assertTrue(runCatching { SharedLyricDraft.payload(source, input, true) }.isFailure)
        }
        val lrc = "[00:04.210]First line\n[00:08.210]Second line"
        val body = SharedLyricDraft.payload(source, lrc, true)
        assertEquals(lrc, body.getString("text"))
        assertEquals("en", body.getString("lang"))
    }

    @Test fun exportsReviewedLocalGuideOnlyWhenDraftAndTimestampsMatch() {
        val plan = requireNotNull(RhythmLyrics.create(privateLyrics(raw).lines, source.duration))
        fun export(text: String = raw, offset: Long = 0) = SharedLyricDraft.checkedLrc(text, plan,
            plan.timeline(includeWords = false), offset)
        assertNull(export())
        assertTrue(plan.detected(0, 3_000))
        assertNull(export())
        assertTrue(plan.anchor(2, 64_500))
        assertNull(export(raw + "\nЕщё строка"))
        assertNull(export(offset = -3_500))
        val checked = privateLyrics(requireNotNull(export(offset = 500))).lines
        assertEquals(3_500L, checked[0].position)
        assertEquals(65_000L, checked[2].position)
        assertEquals(raw.lines(), checked.map { it.text })
        assertNull(SharedLyricDraft.checkedLrc(raw, plan, checked.reversed(), 0))
        assertNull(SharedLyricDraft.checkedLrc(raw, plan, checked.map { it.copy(position = 100L) }, 0))
    }
}
