package music.tune.android

import java.security.MessageDigest
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

internal enum class LocalRole { ADMIN, HQ }

internal class VersionTaps {
    private var count = 0
    private var last = 0L
    fun hit(now: Long): Boolean {
        if (now - last !in 0..1800L) count = 0
        last = now
        if (++count < 12) return false
        count = 0
        return true
    }
}

internal object AccessCode {
    private val spec = Regex("[a-f0-9]{32}:[a-f0-9]{64}")
    private fun bytes(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    fun check(pin: CharArray, admin: String, hq: String): LocalRole? {
        try {
            if (pin.any { it !in '0'..'9' }) return null
            val role = when (pin.size) {
                12 -> LocalRole.ADMIN
                6 -> LocalRole.HQ
                else -> return null
            }
            val hashed = if (role == LocalRole.ADMIN) admin else hq
            if (!spec.matches(hashed)) return null
            val key = PBEKeySpec(pin, bytes(hashed.substringBefore(':')), 210_000, 256)
            try {
                val result = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(key).encoded
                return try { role.takeIf { MessageDigest.isEqual(result, bytes(hashed.substringAfter(':'))) } }
                    finally { result.fill(0) }
            } finally { key.clearPassword() }
        } finally { pin.fill('\u0000') }
    }

    fun waitSeconds(attempts: Int): Int = if (attempts < 5) 0 else 30 shl (attempts - 5).coerceIn(0,5)
}
