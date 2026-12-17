package music.tune.android

import android.net.Network
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest

/** Only APK metadata or a signed ASIS manifest may introduce audio. */
internal data class AudioPin(val id: String, val hash: String, val size: Long) {
    fun start(): MessageDigest {
        val git = hash.length == 40
        return MessageDigest.getInstance(if (git) "SHA-1" else "SHA-256").apply {
            if (git) update("blob $size\u0000".toByteArray(Charsets.US_ASCII))
        }
    }
    fun verify(count: Long, digest: MessageDigest): Boolean {
        if (count != size) return false
        return digest.digest().joinToString("") { ((it.toInt() and 255) + 256).toString(16).substring(1) } == hash
    }

    fun open(address: String, network: Network?): HttpURLConnection {
        var current = address
        repeat(3) {
            if (!allowed(current, redirect = it != 0)) throw IOException("Недоверенный источник")
            val connection = secureConnection(current, network)
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = 6500
            connection.readTimeout = 12000
            connection.setRequestProperty("Accept-Encoding","identity")
            connection.setRequestProperty("User-Agent","Android-Music/1.0")
            var keep = false
            try {
                when (connection.responseCode) {
                    200 -> {
                        val bytes = connection.contentLengthLong
                        if (bytes >= 0 && bytes != size) throw IOException("Размер записи изменился")
                        keep = true
                        return connection
                    }
                    301,302,303,307,308 -> {
                        current = connection.getHeaderField("Location") ?: throw IOException("Нет адреса")
                    }
                    else -> throw IOException("Источник недоступен")
                }
            } finally {
                if (!keep) connection.disconnect()
            }
        }
        throw IOException("Слишком много переходов")
    }

    companion object {
        private val idPattern = Regex("[0-9]{1,16}")
        private val hashPattern = Regex("[0-9a-f]{40}|[0-9a-f]{64}")
        private val gitPath = Regex("/[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+/[0-9a-f]{40}/tracks/[0-9]+(?:\\.(?:flac|mp3))?")
        private val uploadedPath = Regex("/thetunix/FkCensorDataYMM/ad0ee6770028cc765245509e8c7adffdcc544a46/tracks/u[0-9]{15,16}")
        fun allowed(address: String, redirect: Boolean): Boolean {
            val url = runCatching { URI(address) }.getOrNull() ?: return false
            if (url.scheme != "https" || url.port != -1 || url.rawUserInfo != null || url.fragment != null) return false
            if (redirect) return url.host == "release-assets.githubusercontent.com" || url.host == "objects.githubusercontent.com"
            if (url.rawQuery != null) return false
            return when(url.host) {
                "raw.githubusercontent.com" -> gitPath.matches(url.rawPath) || uploadedPath.matches(url.rawPath)
                "github.com" -> SharedAudio.pin(address) != null || url.rawPath.matches(Regex("/tune-music/tune-catalog-data/releases/download/audio-1/[0-9]+\\.mp3"))
                else -> false
            }
        }
        fun read(lines: List<String>): Map<String,AudioPin> = buildMap {
            lines.forEach { line ->
                val fields = line.split('\t')
                if (fields.size == 4 && idPattern.matches(fields[1]) && hashPattern.matches(fields[2]) && allowed(fields[0],false)) {
                    val size = fields[3].toLongOrNull() ?: 0L
                    if (size in 1024..125829120L) put(fields[0],AudioPin(fields[1],fields[2],size))
                }
            }
        }
    }
}
