package music.tune.android

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import okhttp3.Request
import org.json.JSONObject

/** The PIN stays on the device. Only the initial request uses the sealed admin credential. */
internal object ModerationAccess {
    val enabled get() = !BuildConfig.DEBUG && !BuildConfig.IS_WATCH
    private const val PREFIX = "asis.moderation.v1."
    private const val STORE = "AndroidKeyStore"
    private const val AES = "AES/GCM/NoPadding"
    private val idPattern = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    private val ticketPattern = Regex("[0-9a-f]{64}")

    private fun keyStore() = KeyStore.getInstance(STORE).apply { load(null) }

    // One random Keystore alias per activation. Retiring a previous grant cannot erase a new one.
    fun seal(uid: String, secret: ByteArray): String {
        check(enabled && uid.isNotBlank() && secret.size == 32)
        val id = UUID.randomUUID().toString()
        try {
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, STORE)
            generator.init(KeyGenParameterSpec.Builder(PREFIX + id,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true).build())
            return encrypt(uid, id, generator.generateKey(), secret)
        } catch (failure: Exception) {
            discard(id)
            throw failure
        }
    }

    fun discard(envelope: String) {
        val id = envelope.substringBefore(':')
        if (!idPattern.matches(id)) return
        try {
            keyStore().deleteEntry(PREFIX + id)
        } catch (_: Exception) {
            // The grant and ciphertext have already been removed.
        }
    }

    private fun context(uid: String, id: String) =
        (PREFIX + id + "|" + digest(uid) + "|" + accessGeneration).toByteArray(Charsets.US_ASCII)

    internal fun encrypt(uid: String, id: String, key: SecretKey, secret: ByteArray): String {
        require(idPattern.matches(id) && secret.size == 32 && uid.isNotBlank())
        val cipher = Cipher.getInstance(AES)
        cipher.init(Cipher.ENCRYPT_MODE,key)
        cipher.updateAAD(context(uid,id))
        val data = cipher.doFinal(secret)
        val base64 = Base64.getEncoder()
        return id + ":" + base64.encodeToString(cipher.iv) + ":" + base64.encodeToString(data)
    }

    internal fun decrypt(uid: String, envelope: String, key: SecretKey): ByteArray {
        val parts = envelope.split(':',limit=3)
        require(parts.size == 3 && idPattern.matches(parts[0]) && uid.isNotBlank())
        val base64 = Base64.getDecoder()
        val iv = base64.decode(parts[1])
        val data = base64.decode(parts[2])
        require(iv.size == 12 && data.size == 48)
        val cipher = Cipher.getInstance(AES)
        cipher.init(Cipher.DECRYPT_MODE,key,GCMParameterSpec(128,iv))
        cipher.updateAAD(context(uid,parts[0]))
        return cipher.doFinal(data)
    }

    internal fun request(secret: ByteArray): Request {
        require(secret.size == 32)
        val bearer = secret.joinToString("") { "%02x".format(it) }
        return ModerationApi.request("session", JSONObject(), bearer)
    }

    internal fun ticket(body: String): String? {
        if (body.length > 2048) return null
        val candidate = try { JSONObject(body).opt("ticket") as? String } catch (_: Exception) { null }
        return candidate?.takeIf(ticketPattern::matches)
    }

    fun current(store: MusicStore, uid: String, envelope: String): Boolean =
        enabled && store.profile.value?.uid == uid && store.localRole() == LocalRole.ADMIN &&
            LocalGrants(store.preferences).envelope(uid) == envelope

    internal fun unlock(uid: String, envelope: String): Request {
        check(enabled)
        val id = envelope.substringBefore(':')
        require(idPattern.matches(id))
        val key = requireNotNull(keyStore().getKey(PREFIX + id,null) as? SecretKey)
        val secret = decrypt(uid,envelope,key)
        return try { request(secret) } finally { secret.fill(0) }
    }
}
