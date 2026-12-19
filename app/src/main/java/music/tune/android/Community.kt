package music.tune.android

import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

internal object Community {
    private const val HOST = "https://asis-music.pages.dev"
    private const val KEY = "MIIBojANBgkqhkiG9w0BAQEFAAOCAY8AMIIBigKCAYEAyQp9tlTvIhQfZua+EG6hn2+BQGEolTvU15rGXY3Wgd8vD6Fc/Exons5K0Jkf+EY451T4dywxow52QbfoFXJ4g/nvSk7Vv0+pwTS2ymNfjKi138gYK4h0mWn4DCUSq/Q9uNv6D66QQqui0jhEB9iDSA322sOmfJnu74b69wyHnn/TACGeM2g7xmEjnU0Pg3lyP34oDZaz9IM9yVU+H5Xs6WzguavJTwvPU8DFxCcfIFv4EdsZ1oy+2oSXZxkMQgVYoM0bHLK01iTxhVuN9aovTkczzuT74g1uU2kub7+Od8IULvsbmLDGHcshsfDWogN2ng5kXXBOsTOwqne191k6XFiOXzVkf7U//FTcj5FuSFRAo7e+hOqavRwRSi388XuZ1Um1Hn/HSUkAABuLBYhnRNPaQA6zwmoAlgrLnMF9YNG7RS71fDyP7EH5fwDkbIUcWDuKa/ULu70K4VuJMrjN+CftQIPHyITJ0WlxMUg8YeF5svKRBAjdxpaMXynwZ7iFAgMBAAE="
    private val http by lazy { OkHttpClient.Builder().followRedirects(false).callTimeout(3,TimeUnit.SECONDS).build() }
    private fun get(url:String):JSONObject? = optional {
        http.newCall(Request.Builder().url(url).build()).execute().use {
            if (!it.isSuccessful) return@use null
            val stream = it.body?.source() ?: return@use null
            if (stream.request(256*1024L+1)) null else JSONObject(stream.readUtf8())
        }
    }
    /** Only public catalogue identifiers and a duration may leave the device.
     * A migrated copy of СЕЙЧАС has a different private ID on older installations. */
    fun lyricsQuery(track: Track): String? {
        if (track.uploaded || track.isPodcastEpisode || track.duration !in 1000..43_199_999L ||
            track.artists.any { PersonalSongs.privateArtist(it.id) }) return null
        val id = when (track.id) {
            PersonalSongs.NOW -> PersonalSongs.SHARED_NOW
            else -> track.id
        }
        val album = track.album?.id?.takeIf { it.isNotBlank() } ?: "0"
        if (!id.matches(Regex("[1-9][0-9]{0,9}")) || !album.matches(Regex("0|[1-9][0-9]{0,8}"))) return null
        return "track=$id&album=$album&duration=${track.duration}"
    }

    /** Empty lyrics mean the server confirmed there is no approved entry.
     * A timeout, server error or malformed payload must not erase a good copy. */
    class Edition(val version: Long, val raw: String)
    /** A public read also confirms publication. Bind it to the exact UTF-8 bytes.
     * Reject even a successful HTTP response when the index and payload disagree. */
    internal fun verified(json: JSONObject): Edition? {
        val version = (json.opt("version") as? Number)?.toLong()?.takeIf { it > 0 } ?: return null
        val text = (json.opt("text") as? String)?.takeIf { it.isNotBlank() && it.length <= 48_000 } ?: return null
        if (json.optString("digest") != digest(text)) return null
        return Edition(version, text)
    }
    fun revision(track: Track): Edition? {
        val params = lyricsQuery(track) ?: return null
        return optional {
            val request = Request.Builder().url("$HOST/api/lyrics?$params")
                .header("Cache-Control", "no-cache").build()
            http.newCall(request).execute().use { response ->
                if (response.code == 404) return@use Edition(0L, "")
                if (!response.isSuccessful) return@use null
                val stream = response.body?.source() ?: return@use null
                if (stream.request(256 * 1024L + 1)) return@use null
                verified(JSONObject(stream.readUtf8()))
            }
        }
    }

    fun lyrics(track: Track): LyricsText? = optional {
        revision(track)?.let { remote ->
            if (remote.version == 0L) LyricsText()
            else sharedText(remote.raw, track.duration).copy(version = remote.version)
        }
    }

    fun sharedText(raw: String, duration: Long): LyricsText {
        val parsed = privateLyrics(raw).copy(source = LyricsSource.COMMUNITY)
        return if (parsed.lines.any { (it.position ?: 0L) > duration + 2_500L }) parsed.withoutTiming() else parsed
    }
    @Volatile private var lastAttempt=0L
    @Volatile private var table = emptyMap<String,String>()
    @Volatile private var issued=0L
    fun replacement(id:String) = table[id]
    internal fun verify(json:JSONObject):JSONObject {
        val decode=Base64.getDecoder()
        val key=KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(decode.decode(KEY)))
        val bytes=decode.decode(json.getString("payload"))
        val verifier=Signature.getInstance("SHA256withRSA")
        verifier.initVerify(key)
        verifier.update(bytes)
        require(verifier.verify(decode.decode(json.getString("signature"))))
        return JSONObject(String(bytes,Charsets.UTF_8))
    }
    @Synchronized fun refresh(store:MusicStore) {
        val now=System.currentTimeMillis()
        if (now-lastAttempt in 0..900000 || store.offline) return
        lastAttempt=now
        fun applySigned(data:JSONObject) {
            val payload=verify(data)
            val date=payload.getLong("issued")
            require(date>=issued && date <= now/1000+3600)
            val tracks=payload.getJSONObject("tracks")
            val id=Regex("[1-9][0-9]{0,9}")
            table=tracks.keys().asSequence().associateWith {
                val value=tracks.getString(it)
                require(id.matches(it) && id.matches(value) && it!=value)
                value
            }
            issued=date
        }
        optional { store.preferences.getString("editionEnvelope",null)?.let { applySigned(JSONObject(it)) } }
        optional {
            get("https://texnic-customs.github.io/asis/editions.json")?.let {
                applySigned(it)
                store.preferences.edit().putString("editionEnvelope",it.toString()).apply()
            }
        }
    }
}

/** Do not send the length of a user-supplied audio file. A bundled entry has
 * a published counterpart, for which only the catalogue metadata is needed. */
internal fun communityCandidate(track: Track, recording: LyricsRecording, playerMs: Long = 0): Track? {
    if (recording.edition == AudioEdition.LOCAL && !PersonalSongs.bundled(track.id)) return null
    val ms = if (recording.edition == AudioEdition.LOCAL) track.duration
        else recording.lookupDuration(playerMs, track.duration).takeIf { it > 0 } ?: track.duration
    val candidate = if (ms == track.duration) track else track.copy(duration = ms)
    return candidate.takeIf { Community.lyricsQuery(it) != null }
}

internal fun sharedOrFallback(remote: LyricsText?, shared: LyricsText?, vararg fallback: LyricsText?): LyricsText {
    val current = remote?.takeUnless { it.olderThan(shared) } ?: shared
    return current?.takeIf { it.lines.isNotEmpty() }
        ?: bestLyrics(*fallback.filterNot { it?.source == LyricsSource.COMMUNITY }.toTypedArray())
}

// Only an explicit 404 (version zero) revokes a publication. A stale network
// response must not supersede a newer verified edition of the same recording.
internal fun LyricsText.olderThan(previous: LyricsText?) =
    source == LyricsSource.COMMUNITY && version > 0L && previous?.source == LyricsSource.COMMUNITY &&
        previous.version > version
