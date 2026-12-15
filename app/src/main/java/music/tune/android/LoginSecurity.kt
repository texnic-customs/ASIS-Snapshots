package music.tune.android

import java.net.URI
import java.net.URLDecoder
import java.util.Locale

/** The login page and its static assets have different trust requirements. */
internal object LoginSecurity {
    private val roots = listOf("yandex.ru", "yandex.com", "yandex.kz", "yandex.by", "yandex.uz", "yandex.com.tr", "ya.ru")
    private val authHosts = roots.flatMap { root ->
        listOf(root, "www.$root", "passport.$root", "id.$root", "oauth.$root", "sso.passport.$root", "auth.$root")
    }.toSet()
    private val resourceRoots = roots + listOf("yastatic.net", "yastatic-net.ru", "yandex.net", "smartcaptcha.yandexcloud.net")
    private val bearer = Regex("[a-zA-Z0-9._~+/=-]{1,4096}")

    fun allowed(url: String, mainFrame: Boolean): Boolean {
        if (!mainFrame && url == "about:blank") return true
        val uri = try { URI(url) } catch (_: Exception) { return false }
        if (uri.scheme != "https" || uri.rawUserInfo != null || (uri.port != -1 && uri.port != 443)) return false
        val host = uri.host?.lowercase(Locale.ROOT) ?: return false
        if (mainFrame) return host in authHosts
        return resourceRoots.any { host == it || host.endsWith(".$it") }
    }

    fun token(url: String, expectedState: String): String? {
        if (expectedState.isBlank() || url.length > 16384) return null
        if (url.substringBefore('#') != "music-application://desktop/oauth") return null
        val fragment = url.substringAfter('#', "")
        if (fragment.isEmpty() || '#' in fragment) return null
        var state: String? = null
        var token: String? = null
        try {
            for (pair in fragment.split('&')) {
                val key = URLDecoder.decode(pair.substringBefore('='), "UTF-8")
                val value = URLDecoder.decode(pair.substringAfter('=', ""), "UTF-8")
                when (key) {
                    "error" -> return null
                    "state" -> if (state == null) state = value else return null
                    "access_token" -> if (token == null) token = value else return null
                }
            }
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (state != expectedState) return null
        return token?.takeIf { bearer.matches(it) }
    }
}
