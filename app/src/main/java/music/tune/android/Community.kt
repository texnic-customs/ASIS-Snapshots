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
    private fun query(track:Track):String? {
        val link = track.publicLink() ?: return null
        if (!link.contains("/album/") || track.duration !in 1000..43199999L) return null
        return "track="+track.id+"&album="+track.album?.id+"&duration="+track.duration
    }
    fun form(track:Track):String? = query(track)?.let { "$HOST/community/?$it" }
    fun lyrics(track:Track):LyricsText? {
        val params = query(track) ?: return null
        val words = get("$HOST/api/lyrics?$params")?.optString("text") ?: return null
        return optional { privateLyrics(words).copy(source=LyricsSource.COMMUNITY) }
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
