package music.tune.android

import org.json.JSONObject
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.Locale
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal data class WatchPhoneState(
    val title: String, val artist: String, val cover: String?,
    val playing: Boolean, val liked: Boolean, val position: Long, val duration: Long,
    val trackId: String = "", val volumePercent: Int? = null,
    val previewPending: Boolean = false,
    val lyricTrack: Track? = null,
    val vocalMarks: WatchVocalMarks? = null,
)

/** Only verified row numbers and song offsets for the exact public text.
 * No draft, finger calibration, transcript, preview hint or audio on the wire. */
internal data class WatchVocalMarks(val key: String, val marks: String) {
    fun restore(plan: RhythmLyrics): Boolean = key == plan.sharedKey && plan.restoreVocals(marks)

    companion object {
        fun create(plan: RhythmLyrics, duration: Long): WatchVocalMarks? {
            val key = plan.sharedKey ?: return null
            if (duration <= 0 || kotlin.math.abs(plan.duration - duration) > 2500L ||
                plan.anchorCount != 0 || plan.detectedCount == 0) return null
            return WatchVocalMarks(key, plan.confirmedVocals())
        }
    }
}

internal data class WatchPeer(val node: String, val owner: String, val link: String) {
    fun permits(source: String, user: String?, instance: String) =
        node.isNotBlank() && owner.isNotBlank() && WatchWire.validId(link) &&
            node == source && owner == user && link == instance
}

/** Requests are delivered by the Wear Data Layer only between the two matching
 * signed ASIS packages. Pairing additionally requires two foreground actions,
 * a matching code and a fresh ephemeral recipient key. No DataItems are used. */
internal object WatchWire {
    const val REQUEST = "/asis/watch/v1/request"
    const val REPLY = "/asis/watch/v1/reply"
    const val WINDOW_MS = 120_000L
    private val idPattern = Regex("[0-9a-f]{32}")
    private val controls = setOf("state", "toggle", "next", "previous", "wave", "like", "volumeUp", "volumeDown", "seek",
        "moveRead","movePlay","movePause")
    private val trackPattern = Regex("[0-9a-f]{64}")
    // Bind a scrub gesture to the song displayed on the watch. A pending seek
    // must not jump the next song after a queue change or reconnect.
    fun seekTarget(packet: JSONObject, playingId: String?, duration: Long): Long? {
        val key = packet.opt("trackId") as? String ?: return null
        if (duration <= 0L || !trackPattern.matches(key) || key != playingId) return null
        val position = when (val value = packet.opt("position")) {
            is Long -> value
            is Int -> value.toLong()
            else -> return null
        }
        return position.takeIf { it >= 0L }?.coerceAtMost(duration)
    }
    fun action(value: String) = value in controls
    fun id() = UUID.randomUUID().toString().replace("-", "")
    fun validId(value: String) = idPattern.matches(value)

    fun read(bytes: ByteArray, limit: Int = 16_384): JSONObject? {
        if (bytes.size !in 2..limit) return null
        return runCatching { JSONObject(bytes.toString(Charsets.UTF_8)) }.getOrNull()
            ?.takeIf { validId(it.optString("id")) }
    }

    fun reply(id: String, status: String) = JSONObject().put("id", id).put("status", status)
    fun keyPair(): KeyPair = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()

    private fun encode(bytes: ByteArray) = Base64.getEncoder().encodeToString(bytes)
    fun publicPart(keys: KeyPair) = encode(keys.public.encoded)
    fun recipient(key: String): ECPublicKey {
        require(key.length in 100..160)
        val public = KeyFactory.getInstance("EC")
            .generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(key))) as ECPublicKey
        require(public.params.curve.field.fieldSize == 256 && encode(public.encoded) == key)
        return public
    }

    fun code(id: String, key: String): String {
        require(validId(id))
        val digest = MessageDigest.getInstance("SHA-256").digest(("ASIS pair|"+id+"|"+key).toByteArray())
        val number = (ByteBuffer.wrap(digest).int.toLong() and 0xffffffffL) % 1_000_000L
        return String.format(Locale.ROOT, "%06d", number)
    }

    private fun box(mode: Int, keys: KeyPair, peer: String, id: String, iv: ByteArray): Cipher {
        require(validId(id))
        val shared = KeyAgreement.getInstance("ECDH").run {
            init(keys.private)
            doPhase(recipient(peer), true)
            generateSecret()
        }
        try {
            val context = ("ASIS-WEAR-LOGIN-v1|"+id).toByteArray()
            val key = MessageDigest.getInstance("SHA-256").run { update(context); digest(shared) }
            try {
                return Cipher.getInstance("AES/GCM/NoPadding").apply {
                    init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
                    updateAAD(context)
                }
            } finally { key.fill(0) }
        } finally { shared.fill(0) }
    }

    fun seal(id: String, destination: String, token: String, link: String): JSONObject {
        require(validId(link) && token.isNotBlank() && token.length <= 8192)
        val keys = keyPair()
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val payload = JSONObject().put("token", token).put("link", link).toString().toByteArray()
        try {
            val cipher = box(Cipher.ENCRYPT_MODE, keys, destination, id, iv)
            return reply(id, "approved").put("key", publicPart(keys))
                .put("box", encode(iv + cipher.doFinal(payload)))
        } finally { payload.fill(0) }
    }

    fun open(keys: KeyPair, response: JSONObject, id: String): JSONObject {
        require(response.getString("id") == id && response.getString("status") == "approved")
        val data = Base64.getDecoder().decode(response.getString("box"))
        require(data.size in 29..12_000)
        val cipher = box(Cipher.DECRYPT_MODE, keys, response.getString("key"), id, data.copyOf(12))
        val content = cipher.doFinal(data, 12, data.size - 12)
        try {
            return JSONObject(content.toString(Charsets.UTF_8)).also {
                require(validId(it.getString("link")) && it.getString("token").isNotBlank())
            }
        } finally { content.fill(0) }
    }

    /** Requested only by the foreground lyrics page. The default status and
     * tile polls keep the opaque song hash and never include a catalogue ID. */
    fun withLyricEdition(data: JSONObject, song: Track?, marks: WatchVocalMarks? = null) {
        if (song == null || Community.lyricsQuery(song) == null) return
        data.put("lyricId", if (song.id == PersonalSongs.NOW) PersonalSongs.SHARED_NOW else song.id)
            .put("lyricAlbum", song.album?.id?.ifBlank { "0" } ?: "0")
        if (marks != null) data.put("lyricKey", marks.key).put("lyricMarks", marks.marks)
    }

    private fun lyricEdition(data: JSONObject): Track? {
        val id = data.optString("lyricId").takeIf { it.isNotBlank() } ?: return null
        val key = data.optString("trackId")
        if (key != digest(id) && !(id == PersonalSongs.SHARED_NOW && key == digest(PersonalSongs.NOW))) return null
        val album = data.optString("lyricAlbum")
        val song = Track(id, "", duration = data.optLong("duration"),
            album = if (album == "0") null else Card(Kind.ALBUM, album, ""))
        return song.takeIf { Community.lyricsQuery(it) != null }
    }

    fun state(data: JSONObject): WatchPhoneState {
        require(data.getString("status") == "state")
        val track = lyricEdition(data)
        val marks = if (track != null && trackPattern.matches(data.optString("lyricKey")))
            data.optString("lyricMarks").takeIf { it.length in 1..7500 }
                ?.let { WatchVocalMarks(data.getString("lyricKey"), it) } else null
        return WatchPhoneState(
            data.getString("title").take(260), data.getString("artist").take(260),
            WatchPreview.source(data),
            data.getBoolean("playing"), data.getBoolean("liked"),
            data.getLong("position").coerceAtLeast(0), data.getLong("duration").coerceAtLeast(0),
            data.optString("trackId").takeIf { trackPattern.matches(it) }.orEmpty(),
            data.optInt("volumePercent", -1).takeIf { it in 0..100 },
            data.optBoolean("previewPending", false),
            track, marks
        )
    }
}
