package music.tune.android

import java.security.GeneralSecurityException
import java.util.UUID
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ModerationAccessTest {
    private fun derive(code: CharArray, salt: ByteArray): ByteArray =
        SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(
            PBEKeySpec(code,salt,210_000,256)).encoded

    private fun verifier(code: CharArray) = "00".repeat(16) + ":" +
        derive(code,ByteArray(16)).joinToString("") { "%02x".format(it) }

    @Test fun onlySuccessfulAdminDerivesSeparateSecretAndBothArraysAreCleared() {
        val admin = CharArray(12) { ('0'.code + it % 10).toChar() }
        val hq = admin.copyOf(6)
        val adminHash = verifier(admin)
        val hqHash = verifier(hq)
        val expected = derive(admin,"asis/moderation/admin/v1".toByteArray(Charsets.US_ASCII))
        assertEquals(LocalRole.HQ,AccessCode.check(hq,adminHash,hqHash) { fail("Unexpected derivation") })
        assertNull(AccessCode.check(admin.copyOf().apply { set(0,'9') },adminHash,hqHash) { fail("Unexpected derivation") })
        var transient: ByteArray? = null
        assertEquals(LocalRole.ADMIN,AccessCode.check(admin,adminHash,hqHash) {
            assertArrayEquals(expected,it)
            transient = it
        })
        assertArrayEquals(ByteArray(32),transient)
        assertTrue(admin.all { it == '\u0000' })
    }

    @Test fun keystoreFailureDoesNotLeaveSecretOrPin() {
        val admin = CharArray(12) { ('0'.code + it % 10).toChar() }
        val adminHash = verifier(admin)
        var transient: ByteArray? = null
        assertThrows(IllegalStateException::class.java) {
            AccessCode.check(admin,adminHash,"") {
                transient = it
                error("Test encryption failed")
            }
        }
        assertArrayEquals(ByteArray(32),transient)
        assertTrue(admin.all { it == '\u0000' })
    }

    @Test fun envelopeRequiresMatchingAccountKeyAndActivation() {
        val key = SecretKeySpec(ByteArray(32) { it.toByte() },"AES")
        val id = UUID.randomUUID().toString()
        val secret = ByteArray(32) { (it + 45).toByte() }
        val message = ModerationAccess.encrypt("alice",id,key,secret)
        assertArrayEquals(secret,ModerationAccess.decrypt("alice",message,key))
        assertThrows(GeneralSecurityException::class.java) { ModerationAccess.decrypt("bob",message,key) }
        assertThrows(GeneralSecurityException::class.java) {
            ModerationAccess.decrypt("alice",message,SecretKeySpec(ByteArray(32),"AES"))
        }
        assertThrows(GeneralSecurityException::class.java) {
            ModerationAccess.decrypt("alice",message.replace(id,UUID.randomUUID().toString()),key)
        }
    }

    @Test fun exactWireContractAndNoCredentialInUrl() {
        val post = ModerationAccess.request(ByteArray(32) { 0xab.toByte() })
        assertEquals("https://asis-music.pages.dev/api/session",post.url.toString())
        assertEquals("POST",post.method)
        assertEquals("https://asis-music.pages.dev",post.header("Origin"))
        assertEquals("Bearer " + "ab".repeat(32),post.header("Authorization"))
        assertEquals("application/json",post.body?.contentType().toString())
        val content = Buffer()
        post.body!!.writeTo(content)
        assertEquals("{}",content.readUtf8())
    }

    @Test fun ticketMustBeOneLowercaseHexValue() {
        val ticket = "ab".repeat(32)
        fun response(value: Any) = JSONObject().put("ticket",value).toString()
        assertEquals(ticket,ModerationAccess.ticket(response(ticket)))
        assertEquals("https://asis-music.pages.dev/community/#start=" + ticket,ModerationAccess.link(ticket))
        for (invalid in listOf(ticket.uppercase(), ticket + "#x", ticket.dropLast(1), ticket + "\n",
                "z".repeat(64), true, 123)) assertNull(ModerationAccess.ticket(response(invalid)))
        assertNull(ModerationAccess.ticket("not json"))
        assertNull(ModerationAccess.ticket(response(ticket) + " ".repeat(2048)))
        assertThrows(IllegalArgumentException::class.java) { ModerationAccess.link(ticket + "&redirect=x") }
    }
}
