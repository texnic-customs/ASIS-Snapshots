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
            "putString" -> p.also { values[a[0] as String] = a[1] as String }
            "remove" -> p.also { values.remove(a[0] as String) }
            "edit" -> p
            "apply" -> null
            else -> error(m.name)
        }
    } as SharedPreferences
    private fun access() = LocalGrants(prefs) { "test-" + it.name }

    @Test fun separateAccountsAndRestarts() {
        access().grant("alice",LocalRole.HQ)
        assertNull(access().active(null))
        assertNull(access().active("bob"))
        access().grant("bob",LocalRole.ADMIN)
        assertEquals(LocalRole.HQ,access().active("alice"))
        assertEquals(LocalRole.ADMIN,access().active("bob"))
        access().lock("bob")
        assertNull(access().active("bob"))
        assertEquals(LocalRole.HQ,access().active("alice"))
    }

    @Test fun secondGrantNeverDowngradesAdminAndManualLockClearsBoth() {
        access().grant("alice",LocalRole.HQ)
        access().grant("alice",LocalRole.ADMIN)
        access().grant("alice",LocalRole.HQ)
        assertEquals(LocalRole.ADMIN,access().active("alice"))
        assertNull(LocalGrants(prefs) { "" }.active("alice"))
        assertNull(LocalGrants(prefs) { "rotated" }.active("alice"))
        access().lock("alice")
        assertNull(access().active("alice"))
    }

    @Test fun oldActivationMigratesToOriginalOwnerOnly() {
        values.putAll(mapOf("studio.owner" to "a","studio.role" to "ADMIN","studio.binding" to "test-ADMIN"))
        assertNull(access().active("b"))
        assertEquals(LocalRole.ADMIN,access().active("a"))
        assertFalse(values.containsKey("studio.owner"))
        assertFalse(values.containsKey("studio.binding"))
        access().lock("a")
        assertNull(access().active("a"))
    }

    @Test fun oldBindingMustMatch() {
        values.putAll(mapOf("studio.owner" to "a","studio.role" to "ADMIN","studio.binding" to "test-HQ"))
        assertNull(access().active("a"))
    }
}
