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
import android.webkit.RenderProcessGoneDetail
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
import androidx.core.view.WindowInsetsCompat
import java.io.ByteArrayInputStream
import java.util.UUID

class LoginActivity : ComponentActivity() {
    private lateinit var root: FrameLayout
    private var web: WebView? = null
    private val addingAccount by lazy { intent.getBooleanExtra(ADD_ACCOUNT, false) }
    private var state = ""
    private var finished = false
    private val pendingStart = LoginWebStart()
    private val startTimeout = Runnable {
        if (pendingStart.waiting && !isFinishing && !isDestroyed) webUnavailable("WV-03")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        configurePlayerWindow(window)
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
        if (isFinishing || isDestroyed || web != null) return
        val attempt = pendingStart.begin() ?: return
        root.removeAllViews()
        root.addView(android.widget.ProgressBar(this), FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        root.postDelayed(startTimeout, 12_000L)
        // Even a static WebView call can load the system provider and throw.
        // Never start OAuth if clearing cookies failed.
        val started = webStep {
            WebView.setWebContentsDebuggingEnabled(false)
            WebStorage.getInstance().deleteAllData()
            CookieManager.getInstance().removeAllCookies {
                if (!pendingStart.accept(attempt) || isFinishing || isDestroyed) return@removeAllCookies
                root.removeCallbacks(startTimeout)
                if (!webStep { showWeb() }) webUnavailable("WV-02")
            }
        }
        if (!started && pendingStart.accept(attempt)) webUnavailable("WV-01")
    }

    private fun webUnavailable(code: String, rendererGone: Boolean = false) {
        closeWeb(rendererGone)
        if (isFinishing || isDestroyed) return
        val ui = TuneUi(this)
        root.removeAllViews()
        val body = ui.column().apply {
            gravity = Gravity.CENTER
            setPadding(ui.dp(24), ui.dp(20), ui.dp(24), ui.dp(20))
            addView(ui.text("Не удалось открыть вход в Яндекс", 21, bold = true).apply {
                gravity = Gravity.CENTER
            }, ui.full())
            addView(ui.space(12))
            addView(ui.text("Проверьте, включён ли Android System WebView. Если доступно обновление, установите его и повторите вход.", 15, ui.palette.muted).apply {
                gravity = Gravity.CENTER
            }, ui.full())
            addView(ui.space(8))
            addView(ui.text("Код ошибки · $code", 13, ui.palette.muted).apply {
                gravity = Gravity.CENTER
            }, ui.full())
            addView(ui.space(18))
            addView(ui.button("Повторить вход", primary = true) { startLogin() }, ui.full(50))
            addView(ui.space(8))
            addView(ui.button("Настройки приложений") {
                if (optional { startActivity(Intent(android.provider.Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS)) } == null) {
                    Toast.makeText(this@LoginActivity, "Откройте настройки приложений устройства", Toast.LENGTH_LONG).show()
                }
            }, ui.full(48))
            addView(ui.button("Закрыть") { finish() }, ui.full(48))
        }
        root.addView(android.widget.ScrollView(this).apply {
            isFillViewport = true
            addView(body, FrameLayout.LayoutParams(-1, -2))
        }, FrameLayout.LayoutParams(-1, -1))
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
        val browser = WebView(this)
        web = browser
        browser.apply {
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
                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    if (view === web) {
                        if (finished || isFinishing || isDestroyed) closeWeb(rendererGone = true)
                        else webUnavailable("WV-04", rendererGone = true)
                    }
                    return true
                }

                override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                    // A redirect may not trigger a second shouldInterceptRequest.
                    if (view !== web || finished || url == "about:blank") return
                    if (!LoginSecurity.allowed(url, mainFrame = true)) {
                        webStep { view.stopLoading() }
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
                    if (view === web && request.isForMainFrame && !finished) {
                        Toast.makeText(this@LoginActivity, "Не удалось открыть Яндекс", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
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

    private fun closeWeb(rendererGone: Boolean = false) {
        pendingStart.cancel()
        root.removeCallbacks(startTimeout)
        finished = true
        state = ""
        val browser = web ?: return
        web = null
        webStep { (browser.parent as? LinearLayout)?.removeView(browser) }
        if (!rendererGone) {
            webStep { browser.stopLoading() }
            webStep { browser.clearHistory() }
            webStep { browser.clearCache(true) }
        }
        webStep { browser.destroy() }
        webStep { WebStorage.getInstance().deleteAllData() }
        webStep {
            val cookies = CookieManager.getInstance()
            cookies.removeAllCookies { webStep { cookies.flush() } }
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
