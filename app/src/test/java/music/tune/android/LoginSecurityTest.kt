package music.tune.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LoginSecurityTest {
    private val redirect = "music-application://desktop/oauth"

    @Test fun allowsSignInAndLimitsAssetHostsToResources() {
        for (url in listOf("https://oauth.yandex.ru/authorize", "https://passport.yandex.ru/auth", "https://id.yandex.ru:443/")) {
            assertTrue(url, LoginSecurity.allowed(url, true))
        }
        for (url in listOf("https://yastatic.net/script", "https://smartcaptcha.cloud.yandex.ru/captcha.js")) {
            assertTrue(url, LoginSecurity.allowed(url, false))
            assertFalse(url, LoginSecurity.allowed(url, true))
        }
    }

    @Test fun rejectsUnexpectedOriginsAndProtocols() {
        for (url in listOf("http://passport.yandex.ru/", "https://passport.yandex.ru.invalid/",
            "https://passport.yandex.ru@invalid.example/", "https://user@passport.yandex.ru/",
            "https://notyandex.ru", "https://oauth.yandex.ru:8080", "content://example", "file:///example")) {
            assertFalse(url, LoginSecurity.allowed(url, true))
            assertFalse(url, LoginSecurity.allowed(url, false))
        }
    }

    @Test fun checksStateAndRequiresOneTokenOnExactRedirect() {
        val fragment = "#state=check&access_token=sample%2Dtoken&token_type=bearer"
        assertEquals("sample-token", LoginSecurity.token(redirect + fragment, "check"))
        assertNull(LoginSecurity.token(redirect + fragment, "other"))
        assertNull(LoginSecurity.token(redirect + fragment + "&state=check", "check"))
        assertNull(LoginSecurity.token(redirect + fragment + "&access_token=another", "check"))
        assertNull(LoginSecurity.token(redirect + fragment + "&error=denied", "check"))
        assertNull(LoginSecurity.token("$redirect#state=check&access_token=%0A", "check"))
        assertNull(LoginSecurity.token("$redirect#state=check&access_token=%", "check"))
        assertNull(LoginSecurity.token("$redirect/other$fragment", "check"))
        assertNull(LoginSecurity.token("music-application://user@desktop/oauth$fragment", "check"))
    }
}
