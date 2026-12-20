package music.tune.android

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import java.io.ByteArrayInputStream
import java.util.UUID

class LoginActivity : ComponentActivity() {
    private lateinit var root: FrameLayout
    private var web: WebView? = null
    private val addingAccount by lazy { intent.getBooleanExtra(ADD_ACCOUNT, false) }
    private var state = ""
    private var finished = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        WebView.setWebContentsDebuggingEnabled(false)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= 30) {
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                } else {
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
        }
        if (Build.VERSION.SDK_INT >= 29) {
            window.isStatusBarContrastEnforced = false
            window.isNavigationBarContrastEnforced = false
        }
        root = FrameLayout(this).apply {
            setBackgroundColor(Palette.background)
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val keyboard = insets.getInsets(WindowInsetsCompat.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, keyboard.bottom))
            insets
        }
        setContentView(root)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (addingAccount && web != null) showLanding() else finish()
            }
        })
        if (addingAccount && savedInstanceState?.getBoolean("web") != true) showLanding() else startLogin()
    }

    private fun showLanding(failed: Boolean = false) {
        closeWeb()
        root.removeAllViews()
        root.addView(loginLanding(this, failed = failed, cancel = { finish() }) {
            if (web == null) startLogin()
        }, FrameLayout.LayoutParams(-1, -1))
    }

    private fun startLogin() {
        // Only the sign-in flow uses the application's WebView cookie store.
        WebStorage.getInstance().deleteAllData()
        CookieManager.getInstance().removeAllCookies {
            if (!isFinishing && !isDestroyed && web == null) showWeb()
        }
    }

    private fun showWeb() {
        root.removeAllViews()
        state = UUID.randomUUID().toString()
        finished = false
        val ui = TuneUi(this)
        val page = ui.column().apply {
            addView(ui.row().apply {
                minimumHeight = ui.dp(48)
                addView(ui.text("Закрыть", 16).apply {
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    minHeight = ui.dp(48)
                    setPadding(ui.dp(16), ui.dp(8), 0, ui.dp(8))
                    background = ui.touch()
                    isFocusable = true
                    setOnClickListener { if (addingAccount) showLanding() else finish() }
                }, LinearLayout.LayoutParams(0, -2, 1f))
                addView(ui.text("Вход в Яндекс", 17, bold = true).apply { gravity = Gravity.CENTER },
                    LinearLayout.LayoutParams(0, -2, 2f))
                addView(android.view.View(this@LoginActivity), LinearLayout.LayoutParams(0, 1, 1f))
            }, ui.full())
        }
        val browser = WebView(this).apply {
            setBackgroundColor(Color.WHITE)
            isSaveEnabled = false
            if (Build.VERSION.SDK_INT >= 30) {
                importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
            }
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
            settings.cacheMode = WebSettings.LOAD_NO_CACHE
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            settings.javaScriptCanOpenWindowsAutomatically = false
            settings.javaScriptEnabled = true // Required by Yandex Passport.
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean = true
            }
            webViewClient = object : WebViewClient() {
                override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                    // A redirect may not trigger a second shouldInterceptRequest.
                    if (view !== web || finished || url == "about:blank") return
                    if (!LoginSecurity.allowed(url, mainFrame = true)) {
                        view.stopLoading()
                        failedLogin(view)
                    }
                }

                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                    if (LoginSecurity.allowed(request.url.toString(), request.isForMainFrame)) return null
                    return WebResourceResponse("text/plain", "UTF-8", 403, "Blocked", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                }

                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    if (view !== web || finished || isFinishing || isDestroyed) return true
                    val uri = request.url
                    if (request.isForMainFrame && uri.scheme == "music-application") {
                        val token = LoginSecurity.token(uri.toString(), state)
                        state = ""
                        if (token == null) {
                            failedLogin(view)
                        } else {
                            finished = true
                            setResult(Activity.RESULT_OK, handOff(token))
                            finish()
                        }
                        return true
                    }
                    return !LoginSecurity.allowed(uri.toString(), request.isForMainFrame)
                }

                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                    if (request.isForMainFrame && !finished) {
                        Toast.makeText(this@LoginActivity, "Не удалось открыть Яндекс", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
        web = browser
        page.addView(browser, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(page, FrameLayout.LayoutParams(-1, -1))
        val authorization = Uri.parse("https://oauth.yandex.ru/authorize").buildUpon()
            .appendQueryParameter("response_type", "token")
            .appendQueryParameter("display", "popup")
            .appendQueryParameter("scope", "music:content")
            .appendQueryParameter("scope", "music:read")
            .appendQueryParameter("scope", "music:write")
            .appendQueryParameter("client_id", "97fe03033fa34407ac9bcf91d5afed5b")
            .appendQueryParameter("redirect_uri", "music-application://desktop/oauth")
            .appendQueryParameter("state", state)
            .appendQueryParameter("origin", "music_desktop")
            .appendQueryParameter("language", "ru")
            .build()
        browser.loadUrl(authorization.toString())
    }

    private fun failedLogin(view: WebView) {
        finished = true
        state = ""
        view.post {
            if (view !== web || isFinishing || isDestroyed) return@post
            if (addingAccount) showLanding(failed = true)
            else {
                setResult(Activity.RESULT_FIRST_USER)
                finish()
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("web", web != null)
        super.onSaveInstanceState(outState)
    }

    private fun closeWeb() {
        state = ""
        web?.let { browser ->
            web = null
            browser.stopLoading()
            browser.clearHistory()
            browser.clearCache(true)
            (browser.parent as? LinearLayout)?.removeView(browser)
            browser.destroy()
            WebStorage.getInstance().deleteAllData()
            CookieManager.getInstance().apply {
                removeAllCookies { flush() }
            }
        }
    }

    override fun onDestroy() {
        closeWeb()
        super.onDestroy()
    }

    companion object {
        internal const val ADD_ACCOUNT = "music.tune.android.add_account"
        private const val RESULT_HANDLE = "ru.texnic.music.login.handle"
        private const val TTL = 60_000L
        private var pending: String? = null
        private var handle: String? = null
        private var expiry = 0L

        // Both activities run on the main thread. The result intent carries no credentials.
        private fun handOff(token: String): Intent {
            val id = UUID.randomUUID().toString()
            pending = token
            handle = id
            expiry = SystemClock.elapsedRealtime() + TTL
            Handler(Looper.getMainLooper()).postDelayed({
                if (handle == id) { pending = null; handle = null }
            }, TTL)
            return Intent().putExtra(RESULT_HANDLE, id)
        }

        internal fun takeToken(result: Intent?): String? {
            val id = result?.getStringExtra(RESULT_HANDLE) ?: return null
            if (handle != id) return null
            val token = pending
            handle = null
            pending = null
            return token.takeIf { SystemClock.elapsedRealtime() < expiry }
        }
    }
}
