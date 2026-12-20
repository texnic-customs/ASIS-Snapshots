package music.tune.android

import org.junit.Assert.*
import org.junit.Test

class LoginWebStartTest {
    @Test fun doubleTapAndDuplicateCallbackOpenOnlyOnce() {
        val gate = LoginWebStart()
        val first = requireNotNull(gate.begin())
        assertNull(gate.begin())
        assertTrue(gate.accept(first))
        assertFalse(gate.accept(first))
        assertFalse(gate.waiting)
    }

    @Test fun cancelledCallbackDoesNotConsumeRetry() {
        val gate = LoginWebStart()
        val old = requireNotNull(gate.begin())
        gate.cancel()
        val retry = requireNotNull(gate.begin())
        assertFalse(gate.accept(old))
        assertTrue(gate.accept(retry))
    }

    @Test fun providerAndCleanupFailuresAreRecoverable() {
        assertFalse(webStep { throw RuntimeException("Missing provider") })
        assertFalse(webStep { throw NoClassDefFoundError() })
        assertFalse(webStep { throw UnsatisfiedLinkError() })
        assertFalse(webStep { throw NoSuchMethodError() })
        assertTrue(webStep { })
    }

    @Test(expected = java.util.concurrent.CancellationException::class)
    fun cancellationIsNotAProviderFailure() {
        webStep { throw java.util.concurrent.CancellationException() }
    }

    @Test(expected = OutOfMemoryError::class)
    fun fatalVmErrorIsNotAProviderFailure() {
        webStep { throw OutOfMemoryError() }
    }
}
