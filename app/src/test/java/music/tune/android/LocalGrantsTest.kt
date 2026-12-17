package music.tune.android

import android.content.SharedPreferences
import java.lang.reflect.Proxy
import org.junit.Assert.*
import org.junit.Test

class LocalGrantsTest {
    private val values = mutableMapOf<String, String>()
    private val prefs = Proxy.newProxyInstance(javaClass.classLoader,
        arrayOf(SharedPreferences::class.java, SharedPreferences.Editor::class.java)) { p, m, a ->
        when (m.name) {
            "getString" -> values[a[0] as String] ?: a[1]
            "getAll" -> values.toMap()
            "putString" -> p.also { values[a[0] as String] = a[1] as String }
            "remove" -> p.also { values.remove(a[0] as String) }
            "edit" -> p
            "apply" -> null
            else -> error(m.name)
        }
    } as SharedPreferences
    private fun access() = LocalGrants(prefs) { "test-" + it.name }.also { it.reconcile() }

    @Test fun separateAccountsAndRestarts() {
        access().grant("alice",LocalRole.HQ)
        assertNull(access().active(null))
        assertNull(access().active("bob"))
        access().grant("bob",LocalRole.ADMIN,"encrypted-bob")
        assertEquals(LocalRole.HQ,access().active("alice"))
        assertEquals(LocalRole.ADMIN,access().active("bob"))
        assertNull(access().envelope("alice"))
        assertEquals("encrypted-bob",access().lock("bob"))
        assertNull(access().envelope("bob"))
        assertNull(access().active("bob"))
        assertEquals(LocalRole.HQ,access().active("alice"))
    }

    @Test fun secondGrantNeverDowngradesAdminAndManualLockClearsBoth() {
        access().grant("alice",LocalRole.HQ)
        access().grant("alice",LocalRole.ADMIN,"encrypted")
        access().grant("alice",LocalRole.HQ)
        assertEquals(LocalRole.ADMIN,access().active("alice"))
        assertNull(LocalGrants(prefs) { "" }.active("alice"))
        assertNull(LocalGrants(prefs) { "rotated" }.active("alice"))
        access().lock("alice")
        assertNull(access().active("alice"))
    }

    @Test fun oldActivationCannotBeImported() {
        values.putAll(mapOf("studio.owner" to "a","studio.role" to "ADMIN","studio.binding" to "test-ADMIN"))
        assertNull(access().active("b"))
        assertNull(access().active("a"))
        assertFalse(values.containsKey("studio.owner"))
        assertFalse(values.containsKey("studio.binding"))
        access().lock("a")
        assertNull(access().active("a"))
    }

    @Test fun oldBindingMustMatch() {
        values.putAll(mapOf("studio.owner" to "a","studio.role" to "ADMIN","studio.binding" to "test-HQ"))
        assertNull(access().active("a"))
    }

    @Test fun verifierRotationClearsPrivilegesAcrossAccountsAndPreservesPersonalSettings() {
        val admin = "aa".repeat(16) + ":" + "bb".repeat(32)
        val hq = "cc".repeat(16) + ":" + "dd".repeat(32)
        val generation = AccessCode.generation(admin,hq)
        val old = LocalGrants(prefs,generation) { "test-" + it.name }
        old.reconcile()
        old.grant("alice",LocalRole.ADMIN,"ciphertext")
        old.grant("bob",LocalRole.HQ)
        val personal = mapOf("profile" to "alice", "appAccent" to "5", "waveFlac" to "prefer",
            "sq.pack" to "mine", "normalize" to "true")
        values.putAll(personal)
        values.putAll(mapOf(TRAFFIC_KEY+"alice" to "150", TRAFFIC_KEY+"bob" to "-160",
            CarDisplay.ENABLED to "true", CarDisplay.TOP to "2", CarDisplay.SCALE to "115",
            "pureAudio" to "true", "studio.failures" to "2"))
        assertTrue(old.reconcile().isEmpty())
        assertEquals(LocalRole.ADMIN,old.active("alice"))
        assertEquals(LocalRole.HQ,old.active("bob"))
        assertNotEquals(generation, AccessCode.generation(admin,hq.dropLast(1) + "0"))
        val next = LocalGrants(prefs,AccessCode.generation(admin.dropLast(1) + "0",hq)) { "test-" + it.name }
        assertNull(next.active("alice"))
        assertNull(next.active("bob"))
        assertEquals(listOf("ciphertext"),next.reconcile())
        assertNull(next.envelope("alice"))
        assertEquals(personal,values.filterKeys { it != "studio.generation" })
        assertTrue(next.reconcile().isEmpty())
    }

    @Test fun encryptedGrantRequiredAndRetiredOnReactivation() {
        val grants = access()
        assertThrows(IllegalArgumentException::class.java) { grants.grant("alice",LocalRole.ADMIN) }
        assertNull(grants.active("alice"))
        assertNull(grants.grant("alice",LocalRole.ADMIN,"older"))
        assertEquals("older",grants.grant("alice",LocalRole.ADMIN,"newer"))
        grants.grant("alice",LocalRole.HQ)
        assertEquals("newer",grants.envelope("alice"))
        assertEquals("newer",grants.lock("alice"))
        assertNull(grants.active("alice"))
    }
}
