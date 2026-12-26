package music.tune.android

import android.Manifest
import android.animation.ValueAnimator
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

class WatchActivity : ComponentActivity() {
    private val store get() = (application as TuneApp).store
    private val ui by lazy { TuneUi(this) }
    private val link by lazy { WatchLink(this) }
    private lateinit var root: FrameLayout
    private lateinit var face: WatchFace
    private lateinit var engine: WatchEngine
    private var page: View? = null
    private var pageJob: Job? = null
    private var back: (() -> Unit)? = null
    private var pairing = false
    private var pairInterrupted = false
    private var phone = false
    private var remoteJob: Job? = null
    private var readingPhone = false
    private var phoneArtwork: WatchArtwork? = null
    private var lastPhone: WatchPhoneState? = null
        set(value) {
            // Do not copy the encoded preview on every progress tick or bezel detent.
            if (field?.cover != value?.cover) phoneArtwork = watchRemoteArtwork(value?.cover)
            field = value
        }
    private var lastPhoneAt = 0L
    private var pollAt = 0L
    private var remoteHint = ""
    private var sending = false
    private var lastStep = 0L
    private var volumeUntil = 0L
    private val touchRing = WatchTouchRing()
    private var ringEnabled = false
    private val ringHint by lazy { WatchRingHint(this) }
    private var initialTouch: MotionEvent? = null
    private var ringSpace: RingSpace? = null
    private val ringOrigin = IntArray(2)
    private var queuedVolume = 0
    private var volumeJob: Job? = null
    private var activeRing: BezelRole? = null
    private var ringUntil = 0L
    private var skin = WatchSkin.RIBBON
    private var scrub: WatchScrub? = null
    private var scrubJob: Job? = null
    private var feedback: Toast? = null
    private val notifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }
    private val updates by lazy {
        WatchUpdates(this, ::options, ::player, ::message,
            { title, previous, body -> screen(title, previous, body) },
            { page === it }, {
                val local = engine.state
                page == null && !pairing && !phone && !sending && scrub == null &&
                    (!local.signedIn || local.ready) && !local.busy && !local.playing
            })
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window,false)
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        setContentView(root)
        skin = WatchSkin.read(store.preferences.getString("watch.skin",null))
        face = WatchFace(this, ::control)
        engine = WatchEngine(this, ::render, ::message)
        phone = WatchTile.phoneMode(store) && link.paired() && intent.action != MainActivity.OPEN_PLAYER
        ringEnabled = store.preferences.getBoolean(WatchTouchRing.KEY,false)
        touchRing.sensitivity = RingSensitivity.read(store.preferences.getString(RingSensitivity.KEY,null))
        WatchTile.setMode(store, phone)
        onBackPressedDispatcher.addCallback(this) {
            val previous = back
            if (previous == null) finish() else previous()
        }
        if (intent.getBooleanExtra(WatchTile.FOCUS,false) && engine.state.signedIn) openTile() else player()
        updates.observe()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                launch { store.messages.collect { if (!phone) message(it) } }
                while (isActive) {
                    if (page == null || page is WatchVolumePage || page is WatchTilePlayer) {
                        if (phone && SystemClock.elapsedRealtime() >= pollAt) remote("state")
                        render()
                    }
                    delay(1000)
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        val selected = WatchTile.phoneMode(store) && link.paired()
        if (selected!=phone) setPhone(selected)
        if (page is WatchVolumePage) player()
        if (pairInterrupted) {
            pairInterrupted = false
            intro(if (engine.state.signedIn) "Вы вошли. Подключите пульт" else "Запрос отменён. Подключитесь снова.")
        }
        pollAt = 0L
        updates.onStart()
    }

    override fun onPause() {
        clearRing()
        cancelScrub()
        remoteJob?.cancel()
        pollAt = 0L
        super.onPause()
    }

    override fun onStop() {
        if (pairing) {
            pairInterrupted = true
            pageJob?.cancel()
            clearPairing()
        }
        remoteJob?.cancel()
        feedback?.cancel()
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(WatchTile.FOCUS,false)) {
            if (engine.state.signedIn) openTile() else player()
            return
        }
        // The ASIS media notification refers to the watch session.
        if (intent.action == MainActivity.OPEN_PLAYER) {
            setPhone(false)
            player()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("remote", phone)
        super.onSaveInstanceState(outState)
    }

    private fun message(text: String) {
        if (isFinishing || isDestroyed || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        feedback?.cancel()
        feedback = Toast.makeText(this,text.take(140),Toast.LENGTH_SHORT).also { it.show() }
    }

    private fun clearPairing() {
        if (!pairing) return
        pairing = false
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or WindowManager.LayoutParams.FLAG_SECURE)
    }

    private fun show(content: View, goBack: (() -> Unit)?) {
        clearRing()
        cancelScrub()
        pageJob?.cancel()
        pageJob = null
        clearPairing()
        currentFocus?.takeIf { it is EditText }?.let {
            getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(it.windowToken,0)
        }
        page = content.takeUnless { it is WatchFace }
        back = goBack
        root.removeAllViews()
        root.addView(content,FrameLayout.LayoutParams(-1,-1))
        if (ringEnabled && ringPage()) root.addView(ringHint,FrameLayout.LayoutParams(-1,-1))
        if (content !is WatchFace) {
            content.requestFocus()
            if (ValueAnimator.areAnimatorsEnabled()) {
                content.alpha = .55f
                content.animate().alpha(1f).setDuration(125).start()
            }
        }
    }

    private fun screen(title: String, previous: () -> Unit = ::player, body: WatchPage.() -> Unit): WatchPage {
        val next = WatchPage(ui,title).apply(body)
        show(next,previous)
        return next
    }

    private fun player() {
        show(face,null)
        pollAt = 0L
        render()
    }

    private fun render() {
        (page as? WatchVolumePage)?.takeUnless { it.seeking }?.let {
            it.update(if (phone) lastPhone?.volumePercent else volumeLevel())
            return
        }
        if (!::engine.isInitialized || isDestroyed || page is WatchPage) return
        val s = engine.state
        val item = s.track
        val id = if (phone) lastPhone?.trackId else item?.id
        if (scrub?.matches(phone,id) == false) cancelScrub()
        val preview = scrub?.positionMs
        val state = if (phone) {
            val p = lastPhone
            WatchFace.State(p?.title.orEmpty(),p?.artist.orEmpty(),phoneArtwork,
                p?.playing == true, p?.liked == true, preview ?: phonePosition(p),
                p?.duration ?: 0L,phone=true,busy=sending,hint=remoteHint,skin=skin,scrubbing=preview!=null)
        } else WatchFace.State(item?.title.orEmpty(),item?.artistText.orEmpty(),watchLocalArtwork(item),
            s.playing,s.liked,preview ?: s.positionMs,s.durationMs,busy=s.busy || s.buffering,
            skin=skin,scrubbing=preview!=null,
            hint=if (!s.signedIn) "Войти с телефона" else s.source.ifBlank { "ASIS на часах" })
        val now = SystemClock.elapsedRealtime()
        fun level() = if (phone) lastPhone?.volumePercent else volumeLevel()
        when (val panel = page) {
            is WatchVolumePage -> panel.updatePosition(state.positionMs,state.durationMs)
            is WatchTilePlayer -> panel.render(state,id,level(),
                activeRing?.takeIf { now < ringUntil } ?: role(true),s.signedIn)
            null -> face.render(if(now < volumeUntil) state.copy(volumeHint=level()) else state)
        }
    }

    private fun phonePosition(p: WatchPhoneState?): Long {
        if (p == null) return 0L
        val elapsed = if (p.playing) (SystemClock.elapsedRealtime() - lastPhoneAt).coerceIn(0,8000) else 0
        return WatchEnginePolicy.position(p.position + elapsed, p.duration)
    }

    private fun setPhone(value: Boolean) {
        clearRing()
        cancelScrub()
        remoteJob?.cancel()
        remoteJob = null
        sending = false
        lastPhone = null
        remoteHint = if (value) "Ищу телефон…" else ""
        phone = value
        WatchTile.setMode(store, value)
        if (value) engine.pause()
    }

    private fun remote(action: String, seek: WatchScrub? = null, lyrics: Boolean = false) {
        if (!phone || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        if (action == "state" && scrub != null) return
        if (!link.paired()) {
            setPhone(false)
            intro("Для пульта подтвердите связь")
            return
        }
        if (remoteJob?.isActive == true) {
            if (action == "state" || sending) return
            remoteJob?.cancel()
        }
        val interactive = action != "state"
        val task = lifecycleScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            sending = interactive && !action.startsWith("volume") && seek == null
            render()
            try {
                val seen = lastPhone
                val check = if (page is WatchTilePlayer && seen!=null &&
                    action in setOf("like","toggle","next","previous")) link.command("state") else null
                val result = if (check!=null && seen!=null && !tileActionCurrent(action,
                    seen.trackId,check.trackId,if (action=="like") seen.liked else seen.playing,
                    check.playing,check.liked)) check else link.command(action,seek?.positionMs,seek?.trackId, lyrics = lyrics)
                if (!isActive || !phone) return@launch
                lastPhoneAt = SystemClock.elapsedRealtime()
                lastPhone = result
                if (action.startsWith("volume") && activeRing == BezelRole.VOLUME &&
                    lastPhoneAt < ringUntil && ringEnabled && ringPage()) {
                    result.volumePercent?.let { ringHint.show(BezelRole.VOLUME, "$it%", Palette.accent) }
                }
                remoteHint = "Пульт телефона"
                pollAt = lastPhoneAt + when {
                    interactive || result.previewPending -> 1200L
                    !result.playing -> 15_000L
                    result.duration > result.position -> (result.duration - result.position).coerceIn(1200L, 7000L)
                    else -> 7000L
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!isActive || !phone) return@launch
                lastPhone = null
                remoteHint = "Нет связи с телефоном"
                pollAt = SystemClock.elapsedRealtime() + 12000
                if (!link.paired()) {
                    setPhone(false)
                    intro("Доступ к пульту отключён")
                } else if (interactive) message((e as? MusicError)?.message ?: "Проверьте Bluetooth")
            } finally {
                if (remoteJob === coroutineContext[Job]) {
                    if (seek != null && scrub === seek) scrub = null
                    sending = false
                    render()
                }
            }
        }
        remoteJob = task
        readingPhone = !interactive
        task.start()
    }

    private fun control(key: WatchFace.Action) {
        cancelScrub()
        when (key) {
            WatchFace.Action.MENU -> return menu()
            WatchFace.Action.MODE -> return modes()
            WatchFace.Action.SEEK -> return seekPanel()
            else -> Unit
        }
        if (!engine.state.signedIn) return intro()
        if (phone) {
            val command = when (key) {
                WatchFace.Action.TOGGLE -> "toggle"
                WatchFace.Action.WAVE -> "wave"
                WatchFace.Action.PREVIOUS -> "previous"
                WatchFace.Action.NEXT -> "next"
                WatchFace.Action.LIKE -> "like"
                else -> return
            }
            return remote(command)
        }
        when (key) {
            WatchFace.Action.WAVE -> engine.wave()
            WatchFace.Action.TOGGLE -> engine.toggle()
            WatchFace.Action.PREVIOUS -> engine.previous()
            WatchFace.Action.NEXT -> engine.next()
            WatchFace.Action.LIKE -> engine.rate()
            WatchFace.Action.SEARCH -> search()
            WatchFace.Action.LIKES -> likes()
            else -> Unit
        }
    }

    private fun menu() {
        val local = engine.state
        screen("ASIS") {
            if (updates.available) row("Обновить ASIS",Symbol.DOWNLOAD,active=true) { updates.open() }
            if (!local.signedIn) row("Подключить",Symbol.LINK,active=true) { intro() }
            if (local.signedIn) row("Моя волна",Symbol.WAVE,active=true) {
                player()
                control(WatchFace.Action.WAVE)
            }
            if (local.signedIn) row("Громкость",Symbol.SPEAKER,if (phone) "Телефон" else "Часы") {
                volumePanel()
            }
            if (local.signedIn && phone && !lastPhone?.trackId.isNullOrBlank()) {
                row("Текст", Symbol.LYRICS) { lyrics() }
            }
            if (local.signedIn && !phone) {
                row("Мне нравится",Symbol.HEART_FILLED) { likes() }
                row("Поиск",Symbol.SEARCH) { search() }
                row("Плейлисты",Symbol.LIBRARY) { playlists() }
                if (local.track != null) {
                    row("Текст",Symbol.LYRICS) { lyrics() }
                    row("Перемотка",Symbol.CLOCK) { seek() }
                    row(if (local.disliked) "Убрать дизлайк" else "Не нравится", Symbol.THUMB_DOWN) {
                        engine.rate(dislike=true)
                        player()
                    }
                }
            }
            row("Где играет",Symbol.OUTPUT,if(phone) "Телефон" else "Часы") { modes() }
            row("Настройки",Symbol.GEAR) { options() }
            row("К плееру",Symbol.BACK) { player() }
        }
    }

    private fun modes() {
        screen("Где играет") {
            row("Часы", if (!phone) Symbol.CHECK_CIRCLE else Symbol.CIRCLE, network(),active=!phone) {
                setPhone(false)
                player()
            }
            row("Телефон", if (phone) Symbol.CHECK_CIRCLE else Symbol.CIRCLE, "Режим пульта",active=phone) {
                if (!link.paired()) intro() else {
                    setPhone(true)
                    player()
                    remote("state")
                }
            }
            note("Пульт работает рядом с телефоном.")
            row("Наушники",Symbol.SPEAKER) { headphones() }
            if(link.paired()) {
                row("Забрать на часы",Symbol.DOWNLOAD,"С телефона"){moveQueue(false)}
                row("На телефон",Symbol.OUTPUT,"Передать с часов"){moveQueue(true)}
                note("До 300 треков каталога. Для переноса нужны сеть и телефон рядом.")
            }
            row("К плееру",Symbol.BACK) { player() }
        }
    }
    private fun moveQueue(toPhone:Boolean) {
        load("Перенос очереди",::modes,{engine.transfer(link,toPhone)}) {
            setPhone(toPhone)
            player()
            if(toPhone) remote("state")
        }
    }

    private fun network(): String {
        val manager = getSystemService(ConnectivityManager::class.java)
        val caps = manager?.getNetworkCapabilities(manager.activeNetwork) ?: return "Нет сети"
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Мобильная сеть"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) -> "Через телефон"
            else -> "Интернет часов"
        }
    }

    private fun headphones() {
        runCatching { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
            .onFailure { message("Откройте Bluetooth в настройках часов") }
    }

    private fun options() {
        val s = engine.state
        screen("Настройки",::menu) {
            row("Безель",Symbol.CLOCK,"Плеер и карточка") { bezelSettings() }
            row("Оформление",Symbol.GRID,skin.title+" · "+AppAccents.current.name) { appearance() }
            row("Обновления",Symbol.DOWNLOAD,updates.label,active=updates.available) { updates.open() }
            row("Правовая информация", Symbol.LIBRARY) { showAsisLegal() }
            row("Что нового", Symbol.LIBRARY, BuildConfig.VERSION_NAME) {
                screen("Что нового", ::options) {
                    for (release in watchReleaseHistory) {
                        if (release.watch.isEmpty()) continue
                        note("ASIS ${release.version}", 15, Palette.accent)
                        release.watch.forEach { note(it, 13, Color.WHITE) }
                        if (release.version=="2.1.1") {
                            note("Снизу на карточке переключайте часы и телефон. Нажмите обложку в карточке, чтобы включить управление вращением. В плеере обложка открывает перемотку.",13,Color.WHITE)
                            note("В настройках безеля можно выбрать действие для каждого экрана и попробовать сенсорное кольцо.",13,Color.WHITE)
                        }
                    }
                }
            }
            row("Качество",Symbol.NOTE,if (s.economy) "Экономия" else "Обычное") {
                screen("Звук",::options) {
                    row("Экономия",Symbol.NOTE,"Меньше трафика",active=s.economy) { engine.economy(true); options() }
                    row("Обычное",Symbol.SPEAKER,"Больше деталей",active=!s.economy) { engine.economy(false); options() }
                    note("Для следующих треков на часах. Пульт не меняет качество телефона.")
                }
            }
            row("Наушники",Symbol.OUTPUT,"Bluetooth") { headphones() }
            row(if (link.paired()) "Перепривязать" else "Подключить",Symbol.LINK,"Телефон") { intro() }
            if (s.signedIn) {
                val byVoice = store.preferences.getBoolean("syncWords", true)
                row("По голосу", Symbol.MIC, if (byVoice) "Автоматически" else "Выключено", active = byVoice) {
                    store.preferences.edit().putBoolean("syncWords", !byVoice).apply()
                    options()
                }
                note("При воспроизведении на часах ASIS скачает модель Vosk для текста без меток. Русская занимает 44 МБ, английская 39 МБ. При экономии трафика дождитесь Wi-Fi.")
                row("Лицензии Vosk и JNA", Symbol.NOTE) {
                    screen("Лицензии", ::options) {
                        val license = resources.openRawResource(R.raw.word_sync_licenses).bufferedReader().use { it.readText() }
                        license.chunked(1500).forEach { note(it) }
                    }
                }
                val autoText = store.externalLyrics.enabled
                row("Автопоиск текста", Symbol.LYRICS, if (autoText) "Включён" else "Выключен", active=autoText) {
                    store.preferences.edit().putBoolean("lyricsExternal", !autoText).apply()
                    options()
                }
                note("При поиске LRCLIB получает название песни и исполнителей.")
                if (autoText) {
                    val mog = store.preferences.getBoolean("lyricsMogText",false)
                    row("MogText", Symbol.LYRICS, if (mog) "Включён" else "Выключен", active=mog) {
                        store.preferences.edit().putBoolean("lyricsMogText", !mog).apply()
                        options()
                    }
                    note("Если текста нет, MogText получит название и имена исполнителей. Без временных меток.")
                }
                val uid = store.profile.value?.uid
                if (uid != null) {
                    val current = store.wavePrefs()
                    row("Умная волна", Symbol.NOTE, "Эксперимент", active=current.enabled && current.smart) {
                        if (store.profile.value?.uid == uid) store.saveWavePrefs(store.wavePrefs().withSmart(!(current.enabled && current.smart)))
                        options()
                    }
                    note("Подбор по звучанию и реакциям для новых треков волны на часах.")
                }
                row("Обновить",Symbol.LIBRARY,"Коллекцию") {
                    load("Коллекция",::options,{ engine.refreshAccount() }) {
                        options()
                        message("Коллекция обновлена")
                    }
                }
                row("Выйти",Symbol.PERSON_MINUS,"Только на часах") {
                    screen("Выйти?",::options) {
                        note("Музыка на часах остановится. На телефоне вход сохранится.")
                        row("Выйти",Symbol.PERSON_MINUS,active=true) {
                            setPhone(false)
                            engine.stop()
                            link.forget()
                            store.logout()
                            player()
                        }
                        row("Отмена",Symbol.BACK) { options() }
                    }
                }
            }
            note(network())
            note("ASIS "+BuildConfig.VERSION_NAME,12)
        }
    }

    private fun appearance() {
        screen("Оформление",::options) {
            row("Цвет",Symbol.CIRCLE,AppAccents.current.name) { colors() }
            for (style in WatchSkin.entries) {
                val (symbol,detail) = when (style) {
                    WatchSkin.RIBBON -> Symbol.WAVE to "Двойная волна"
                    WatchSkin.COMET -> Symbol.NOTE to "Светящийся хвост"
                    WatchSkin.PULSE -> Symbol.STATS to "Эквалайзер"
                    WatchSkin.ORBITS -> Symbol.CIRCLE to "Спутники"
                    WatchSkin.METRONOME -> Symbol.CLOCK to "Бегущие точки"
                    WatchSkin.CONTOUR -> Symbol.MOON to "Тонкая линия"
                }
                row(style.title,if (skin == style) Symbol.CHECK else symbol,detail,active=skin == style) {
                    skin = style
                    store.preferences.edit().putString("watch.skin",style.name).apply()
                    player()
                }
            }
            row("К плееру",Symbol.BACK) { player() }
        }
    }

    private fun colors() {
        screen("Цвет",::appearance) {
            val choices = AppAccents.choices
            val cell = span/4
            // Keep the first and last rows inside the narrower chords of the circular screen.
            val groups = if (choices.size == 10) listOf(choices.take(3), choices.subList(3,7), choices.takeLast(3))
                else choices.chunked(4)
            for (group in groups) {
                val strip = ui.row().apply { gravity = Gravity.CENTER }
                for (option in group) {
                    val selected = AppAccents.current == option
                    val dot = IconView(this@WatchActivity,Symbol.CHECK,if (selected) Color.BLACK else Color.TRANSPARENT).apply {
                        background = ui.touch(option.color,500)
                        isSelected = selected
                        isFocusable = true
                        contentDescription = option.name
                        setOnClickListener {
                            AppAccents.select(option.color)
                            store.preferences.edit().putInt("appAccent",option.color).apply()
                            appearance()
                        }
                    }
                    val margin = ui.dp(2)
                    strip.addView(dot,LinearLayout.LayoutParams(cell-2*margin,cell-2*margin).apply {
                        marginStart=margin
                        marginEnd=margin
                    })
                }
                insert(strip)
            }
            row("Назад",Symbol.BACK) { appearance() }
        }
    }

    private fun intro(reason: String = "") {
        screen("Подключение") {
            note(reason.ifBlank { "На телефоне откройте ASIS → Настройки → Устройства → Часы Galaxy Watch." },13,Color.WHITE)
            row("Связать",Symbol.LINK,active=true) { pair() }
            row("Правовая информация",Symbol.LIBRARY) { showAsisLegal() }
            if (engine.state.signedIn) row("К плееру",Symbol.PLAY) { player() }
            if (reason.isNotBlank()) note("На телефоне откройте ASIS → Настройки → Устройства → Часы Galaxy Watch.")
            note("Сверьте код. После входа часы смогут играть по Wi-Fi или LTE без телефона.")
            row("Назад",Symbol.BACK) { player() }
        }
    }

    private fun pair() {
        if (pairing) return
        val panel = screen("Вход", { intro() }) {}
        val pin = panel.note("Ищу телефон…",16,Color.WHITE)
        val caption = panel.note("Держите телефон рядом")
        panel.row("Отмена",Symbol.CLOSE) { intro() }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or WindowManager.LayoutParams.FLAG_SECURE)
        pairing = true
        pageJob = lifecycleScope.launch {
            try {
                link.pair { code ->
                    if (page === panel) {
                        pin.textSize = 25f
                        pin.typeface = ui.display
                        pin.text = code.chunked(3).joinToString(" ")
                        caption.text = "Сверьте код на телефоне"
                    }
                }
                if (!isActive || page !== panel) return@launch
                setPhone(false)
                player()
                message("Часы подключены")
                if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (page === panel) intro((e as? MusicError)?.message ?: "Не удалось связать устройства")
            } finally {
                if (page === panel) clearPairing()
            }
        }
    }

    private fun <T> load(title: String, previous: () -> Unit, fetch: suspend () -> T, done: (T) -> Unit) {
        val panel = screen(title,previous) {
            note("Загрузка…")
            row("Отмена",Symbol.BACK) { previous() }
        }
        pageJob = lifecycleScope.launch {
            try {
                val data = fetch()
                if (isActive && page === panel) done(data)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (page === panel) screen(title,previous) {
                    note(WatchEnginePolicy.error(e))
                    row("Повторить",Symbol.HISTORY,active=true) { load(title,previous,fetch,done) }
                    row("Назад",Symbol.BACK) { previous() }
                }
            }
        }
    }

    private fun likes() {
        load("Мне нравится",::menu,engine::liked) { songs("Мне нравится",it,::menu) }
    }

    private fun playlists() {
        load("Плейлисты",::menu,engine::playlists) { data ->
            fun list() {
                screen("Плейлисты",::menu) {
                    if (data.isEmpty()) note("Здесь появятся ваши плейлисты")
                    for (card in data) {
                        row(card.title,Symbol.LIBRARY,card.subtitle) {
                            load(card.title,::list,{ engine.playlist(card) }) { songs(card.title,it,::list) }
                        }
                    }
                    row("Назад",Symbol.BACK) { menu() }
                }
            }
            list()
        }
    }

    private fun songs(title: String, data: List<Track>, previous: () -> Unit) {
        screen(title,previous) {
            if (data.isEmpty()) note("Нет доступных треков")
            data.forEachIndexed { index, track ->
                row(track.title,if (track.id in store.likes.value) Symbol.HEART_FILLED else Symbol.PLAY,track.artistText) {
                    player()
                    engine.play(data,index,title)
                }
            }
            row("Назад",Symbol.BACK) { previous() }
        }
    }

    private fun search(query: String = "") {
        screen("Поиск",::menu) {
            val input = EditText(this@WatchActivity).apply {
                hint = "Песня, артист"
                contentDescription = "Поиск музыки"
                setSingleLine()
                imeOptions = EditorInfo.IME_ACTION_SEARCH
                inputType = InputType.TYPE_CLASS_TEXT
                isSaveEnabled = false
                filters = arrayOf(InputFilter.LengthFilter(120))
                setText(query)
                setSelection(query.length)
                typeface = ui.regular
                textSize = 14f
                setTextColor(Color.WHITE)
                setHintTextColor(Palette.muted)
                background = ui.shape(0xff211e24.toInt(),24)
                gravity = Gravity.CENTER
                setPadding(ui.dp(9),0,ui.dp(9),0)
                minHeight = ui.dp(44)
            }
            fun find() {
                val term = input.text.toString().trim()
                if (term.isBlank()) {
                    input.requestFocus()
                    getSystemService(InputMethodManager::class.java).showSoftInput(input,0)
                    return
                }
                load("Поиск",{ search(term) },{ engine.search(term) }) { result ->
                    songs("Поиск",result) { search(term) }
                }
            }
            input.setOnEditorActionListener { _, id, event ->
                if (id == EditorInfo.IME_ACTION_SEARCH || event?.let {
                        it.keyCode == KeyEvent.KEYCODE_ENTER && it.action == KeyEvent.ACTION_DOWN
                    } == true) { find(); true } else false
            }
            insert(input)
            row("Найти",Symbol.SEARCH,active=true) { find() }
            row("Назад",Symbol.BACK) { menu() }
        }
    }

    private fun seek() {
        val id = engine.state.track?.id ?: return player()
        screen("Перемотка",::menu) {
            val value = note(timeLabel(engine.state.positionMs),17,Color.WHITE)
            fun skip(delta: Long) {
                val s = engine.state
                if (s.track?.id != id) return player()
                val target = WatchEnginePolicy.position(s.positionMs+delta,s.durationMs)
                engine.seekTo(target)
                value.text = timeLabel(target)
            }
            row("Вперёд на 15 с",Symbol.NEXT) { skip(15000) }
            row("Назад на 15 с",Symbol.PREVIOUS) { skip(-15000) }
            row("К плееру",Symbol.BACK) { player() }
        }
    }

    private suspend fun remoteLyrics(track: Track): LyricsText? {
        if (store.offline || !store.externalLyrics.enabled) return null
        return withContext(Dispatchers.IO) { Community.lyrics(track)?.displayLyrics() }
    }

    private fun lyrics(retry: Boolean = false) {
        if (phone) {
            load("Текст", ::menu, {
                val state = link.command(lyrics = true)
                val song = state.lyricTrack
                val at = SystemClock.elapsedRealtime()
                Triple(state, at, song?.let { remoteLyrics(it) })
            }) { (state, at, shared) ->
                if (!phone) return@load player()
                lastPhoneAt = at
                lastPhone = state
                val track = state.lyricTrack
                if (track == null) {
                    screen("Текст", ::menu) {
                        note("Для этой записи текст с телефона недоступен. Проверьте обновления ASIS на телефоне.")
                    }
                } else showLyrics(track, shared ?: LyricsText(), state.trackId)
            }
            return
        }
        val track = engine.state.track ?: return player()
        var refresh = retry
        load("Текст", ::menu, {
            val force = refresh
            refresh = true
            engine.lyrics(force)
        }) { data ->
            if (phone || engine.state.track?.id != track.id) return@load player()
            showLyrics(track, data, null)
        }
    }

    private fun showLyrics(track: Track, data: LyricsText, phoneId: String?) {
        val uid = store.profile.value?.uid ?: return player()
        fun current(local: WatchEngineState? = null): Boolean = store.profile.value?.uid == uid && if (phoneId != null)
            phone && lastPhone?.trackId == phoneId else !phone && (local ?: engine.state).track?.id == track.id
        val rows = data.lines.filter { it.text.isNotBlank() }.take(800)
        val duration = if (phoneId != null) track.duration else engine.state.durationMs
        val plan = if (data.timing == LyricsTiming.PLAIN && rows.isNotEmpty() &&
            store.preferences.getBoolean("syncWords", true))
            RhythmLyrics.create(rows, duration, shared = data.source == LyricsSource.COMMUNITY) else null
        var lines = plan?.timeline(includeWords = false) ?: rows
        val labels = mutableListOf<TextView>()
        val list = screen("Текст", ::menu) {
            lyricControls = true
            if (rows.isEmpty()) {
                note("Для этой песни нет текста")
                if (!store.offline) row("Повторить", Symbol.HISTORY) { lyrics(retry = true) }
                if (!store.externalLyrics.enabled) row("Настройки", Symbol.GEAR) { options() }
            }
            for ((i, line) in rows.withIndex()) {
                val text = note(line.text, 15, Color.WHITE)
                text.typeface = ui.strong
                text.setPadding(0, ui.dp(6), 0, ui.dp(6))
                if (lines[i].position != null) text.setOnClickListener {
                    val time = lines[i].position ?: return@setOnClickListener
                    if (!current()) return@setOnClickListener
                    if (phoneId == null) engine.seekTo(time)
                    else remote("seek", WatchScrub(true, phoneId, time))
                }
                labels.add(text)
            }
            row("К плееру", Symbol.BACK) { player() }
        }
        var manualUntil = 0L
        list.setOnTouchListener { _, _ ->
            manualUntil = SystemClock.elapsedRealtime() + 5_000
            false
        }
        val expected = AtomicInteger(-1)
        pageJob = lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                if (phoneId != null) launch {
                    var previous: WatchVocalMarks? = null
                    while (isActive && page === list && current()) {
                        val packet = lastPhone
                        val marks = packet?.vocalMarks
                        if (plan != null && marks != null && marks != previous &&
                            packet.lyricTrack?.album?.id == track.album?.id &&
                            kotlin.math.abs(packet.duration - duration) <= 2500L) {
                            previous = marks
                            if (marks.restore(plan)) lines = plan.timeline(includeWords = false)
                        }
                        if (SystemClock.elapsedRealtime() >= pollAt) remote("state", lyrics = plan?.sharedKey != null)
                        delay(1_000)
                    }
                }
                if (plan != null && phoneId == null) launch {
                    WatchWordSync.listen(store, track, plan, expected) {
                        lines = plan.timeline(includeWords = false)
                    }
                }
                if (data.source != LyricsSource.LOCAL) launch {
                    while (isActive && page === list && current()) {
                        delay(12_000)
                        if (!isActive || page !== list || !current()) break
                        val fresh = if (phoneId == null) store.refreshSharedLyrics(track, data)?.displayLyrics()
                            else remoteLyrics(track)
                        if (fresh != null && fresh != data && page === list && current()) {
                            if (fresh.lines.isEmpty() && phoneId == null) lyrics(retry = true)
                            else showLyrics(track, fresh, phoneId)
                            break
                        }
                    }
                }
                var active = -1
                var centered = -1
                delay(100)
                while (isActive && page === list) {
                    if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) { delay(1000L); continue }
                    val state = if (phoneId == null) engine.state else null
                    if (!current(state)) { player(); break }
                    val position = state?.positionMs ?: phonePosition(lastPhone)
                    val index = lines.lineAt(position)
                    expected.set(index)
                    val playing = state?.playing ?: (lastPhone?.playing == true)
                    val next = plan?.liveLine(lines, index, position, playing)
                        ?: if (playing) lines.visualLine(position, index) else index
                    if (next != active) {
                        labels.getOrNull(active)?.setTextColor(Color.WHITE)
                        labels.getOrNull(next)?.setTextColor(Palette.accent)
                        active = next
                    }
                    if (SystemClock.elapsedRealtime() < manualUntil) centered = -1
                    else if (active != centered) {
                        labels.getOrNull(active)?.let { list.smoothScrollTo(0, (it.top + it.bottom - list.height) / 2) }
                        centered = active
                    }
                    delay(WatchEnginePolicy.lyricsDelay(playing && labels.isNotEmpty(), plan != null,
                        lines.getOrNull(index + 1)?.position?.minus(position)))
                }
            }
        }
    }

    private fun role(tile:Boolean) = BezelRole.read(store.preferences.getString(
        if (tile) BezelRole.TILE else BezelRole.PLAYER,null),tile)

    private fun bezelSettings() {
        screen("Безель",::options) {
            fun setting(label:String,tile:Boolean) {
                val current = role(tile)
                row(label,if(current==BezelRole.SEEK) Symbol.CLOCK else Symbol.SPEAKER,current.title) {
                    val next = if(current==BezelRole.SEEK) BezelRole.VOLUME else BezelRole.SEEK
                    store.preferences.edit().putString(if(tile) BezelRole.TILE else BezelRole.PLAYER,next.name).apply()
                    bezelSettings()
                }
            }
            setting("Плеер",false)
            setting("Карточка",true)
            row("Сенсорное кольцо",if(ringEnabled) Symbol.CHECK_CIRCLE else Symbol.CIRCLE,
                if(ringEnabled) "Включено" else "Эксперимент",active=ringEnabled) {
                ringEnabled = !ringEnabled
                store.preferences.edit().putBoolean(WatchTouchRing.KEY,ringEnabled).apply()
                bezelSettings()
            }
            if (ringEnabled) {
                row("Чувствительность",Symbol.CLOCK,touchRing.sensitivity.title) {
                    val choices = RingSensitivity.entries
                    touchRing.sensitivity = choices[(touchRing.sensitivity.ordinal + 1) % choices.size]
                    store.preferences.edit().putString(RingSensitivity.KEY,touchRing.sensitivity.name).apply()
                    bezelSettings()
                }
            }
            note("В плеере, тексте или открытой карточке ведите пальцем по краю. Начните сверху для громкости, снизу для перемотки. По часовой стрелке громче или вперёд, против тише или назад.")
            note("В ленте нажмите на обложку или название для управления безелем.")
        }
    }

    private fun openTile() {
        val selected = WatchTile.phoneMode(store) && link.paired()
        if (selected != phone) setPhone(selected)
        val card = WatchTilePlayer(this,::player,{
            if (!phone && !link.paired()) intro()
            else {
                setPhone(!phone)
                render()
                if (phone) remote("state")
            }
        },::control)
        show(card) { finish() }
        pollAt = 0L
        render()
        if(phone) remote("state")
    }

    private fun seekPanel() {
        show(WatchVolumePage(ui,phone,{ up -> turnBezel(if(up) 1f else -1f) },::player,seeking=true),::player)
        render()
        if (phone) remote("state")
    }

    private fun volumePanel() {
        show(WatchVolumePage(ui,phone,::adjustVolume,::player),::player)
        render()
        if (phone) remote("state")
    }

    private fun volumeLevel(): Int? {
        val audio = getSystemService(AudioManager::class.java) ?: return null
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        if (max <= 0) return null
        return (audio.getStreamVolume(AudioManager.STREAM_MUSIC)*100f / max).roundToInt()
    }

    private fun adjustVolume(up: Boolean) {
        if (sending || scrub!=null) return
        volumeUntil = SystemClock.elapsedRealtime()+1450L
        if (phone) remote(if (up) "volumeUp" else "volumeDown")
        else {
            val audio = getSystemService(AudioManager::class.java) ?: return
            audio.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                if (up) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER,0)
            render()
        }
    }

    private fun cancelScrub() {
        scrubJob?.cancel()
        scrubJob = null
        scrub = null
    }

    private fun turnBezel(delta: Float) {
        if (sending || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        volumeUntil = 0L
        val next = if (phone) {
            val p = lastPhone ?: return
            WatchScrub.turn(scrub,true,p.trackId,phonePosition(p),p.duration,delta)
        } else {
            val local = engine.state
            WatchScrub.turn(scrub,false,local.track?.id,local.positionMs,local.durationMs,delta)
        } ?: return
        scrubJob?.cancel()
        scrub = next
        render()
        // Only the last position is sent. No stream reload or phone request per detent.
        scrubJob = lifecycleScope.launch {
            delay(if (phone) 240L else 165L)
            if (scrub !== next) return@launch
            val id = if (phone) lastPhone?.trackId else engine.state.track?.id
            if ((ringPage() || (page as? WatchVolumePage)?.seeking==true) && next.matches(phone,id)) {
                if (phone) {
                    remote("seek",next)
                    return@launch
                }
                engine.seekTo(next.positionMs)
            }
            scrub = null
            render()
        }
    }

    private fun ringPage() = page == null || page is WatchTilePlayer || (page as? WatchPage)?.lyricControls == true

    private fun clearRing() {
        touchRing.reset()
        initialTouch?.recycle()
        initialTouch = null
        ringSpace = null
        queuedVolume = 0
        volumeJob?.cancel()
        volumeJob = null
        ringHint.clear()
        activeRing = null
        ringUntil = 0L
        volumeUntil = 0L
    }

    private fun rotate(mode:BezelRole,delta:Float) {
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        if (mode==BezelRole.SEEK) return turnBezel(delta)
        val now = SystemClock.elapsedRealtime()
        if (now-lastStep >= if (phone) 220 else 80) {
            lastStep = now
            adjustVolume(delta>0)
        }
    }

    // Rate-limit requests rather than discarding every second volume detent.
    // Never keep turning the volume up after a reversal, pause or track change.
    private fun ringVolume(ticks: Int) {
        if (queuedVolume * ticks < 0) queuedVolume = 0
        queuedVolume = (queuedVolume + ticks).coerceIn(-3, 3)
        if (volumeJob?.isActive == true) return
        volumeJob = lifecycleScope.launch {
            while (queuedVolume != 0 && activeRing == BezelRole.VOLUME &&
                lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                val now = SystemClock.elapsedRealtime()
                if (now >= ringUntil) break
                val wait = lastStep + (if (phone) 200L else 75L) - now
                // A background state poll can take longer than the gesture.
                // remote() cancels that poll, but keep real volume commands serialized.
                if (wait > 0 || scrub != null || sending || (phone && !readingPhone && remoteJob?.isActive == true)) {
                    delay(wait.coerceIn(25L,200L))
                    continue
                }
                val up = queuedVolume > 0
                queuedVolume += if (up) -1 else 1
                lastStep = now
                adjustVolume(up)
                val level = if (phone) lastPhone?.volumePercent else volumeLevel()
                ringHint.show(BezelRole.VOLUME, level?.let { "$it%" } ?: if (up) "+" else "−", Palette.accent)
            }
            queuedVolume = 0
        }
    }

    private fun ringTicks(ticks:Int,mode:BezelRole?=touchRing.role) {
        if (ticks == 0 || mode==null) return
        initialTouch?.recycle()
        initialTouch = null
        activeRing = mode
        ringUntil = SystemClock.elapsedRealtime() + 1450L
        if (mode == BezelRole.VOLUME) {
            ringVolume(ticks)
        } else {
            queuedVolume = 0
            turnBezel(ticks.toFloat())
            scrub?.let {
                val sec = it.positionMs / 1000
                ringHint.show(mode, "%d:%02d".format(java.util.Locale.ROOT,sec / 60,sec % 60),Palette.accent)
            }
        }
    }

    private fun forwardTouch(event: MotionEvent) {
        val copy = MotionEvent.obtain(event)
        try {
            copy.setLocation(event.rawX - ringOrigin[0], event.rawY - ringOrigin[1])
            root.dispatchTouchEvent(copy)
        } finally { copy.recycle() }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            touchRing.reset()
            initialTouch?.recycle()
            initialTouch = null
            if (ringEnabled && ::root.isInitialized && ringPage() && minOf(root.width,root.height) > 0) {
                root.getLocationOnScreen(ringOrigin)
                val bounds = windowManager.currentWindowMetrics.bounds
                val space = if (bounds.isEmpty) RingSpace(root.width, root.height, ringOrigin[0], ringOrigin[1])
                    else RingSpace(bounds.width(), bounds.height(), bounds.left, bounds.top)
                ringSpace = space
                touchRing.begin(space.x(event.rawX),space.y(event.rawY),event.eventTime)
                if (touchRing.contentGesture) {
                    // Do not start an underlying swipe, button or lyrics scroll until
                    // the gesture is classified. Replay a tap once, with its own DOWN.
                    onUserInteraction()
                    initialTouch = MotionEvent.obtain(event)
                    return true
                }
            }
        }
        if (!touchRing.contentGesture) return super.dispatchTouchEvent(event)
        val space = ringSpace ?: return true
        val end = event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL
        if (event.actionMasked == MotionEvent.ACTION_POINTER_DOWN && (initialTouch != null || touchRing.captured)) {
            initialTouch?.recycle()
            initialTouch = null
            touchRing.cancelSelection()
            return true
        }
        if ((event.actionMasked == MotionEvent.ACTION_MOVE || event.actionMasked == MotionEvent.ACTION_UP)
            && event.pointerCount == 1 && touchRing.role != null) {
            val ox = event.rawX - event.x
            val oy = event.rawY - event.y
            val mode=touchRing.role
            var ticks = 0
            for (i in 0 until event.historySize) {
                ticks += touchRing.move(space.x(event.getHistoricalX(i) + ox),
                    space.y(event.getHistoricalY(i) + oy), event.getHistoricalEventTime(i))
            }
            ticks += touchRing.move(space.x(event.rawX),space.y(event.rawY),event.eventTime)
            ringTicks(ticks.coerceIn(-4,4),mode)
        }
        if (!touchRing.captured && (touchRing.role == null || end)) {
            val down = initialTouch
            initialTouch = null
            if (down != null) {
                try {
                    if (event.actionMasked != MotionEvent.ACTION_CANCEL) {
                        forwardTouch(down)
                        forwardTouch(event)
                    }
                } finally { down.recycle() }
            } else forwardTouch(event)
        }
        if (end) {
            initialTouch?.recycle()
            initialTouch = null
            touchRing.finish(event.eventTime, event.actionMasked == MotionEvent.ACTION_CANCEL)
            ringSpace = null
        }
        return true
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_SCROLL && event.isFromSource(InputDevice.SOURCE_ROTARY_ENCODER)) {
            val delta = -event.getAxisValue(MotionEvent.AXIS_SCROLL)
            if (!delta.isFinite() || abs(delta) < .001f) return true
            if (ringEnabled && ringPage()) {
                val selected = touchRing.rotaryRole(event.eventTime)
                if (selected != null) {
                    ringTicks((if (delta > 0) 1 else -1) * abs(delta).roundToInt().coerceIn(1,4), selected)
                    return true
                }
                if (touchRing.blocksFallback(event.eventTime)) return true
            }
            activeRing = null
            when (val panel = page) {
                is WatchPage -> panel.smoothScrollBy(0,(delta.coerceIn(-3f,3f) * ui.dp(40)).roundToInt())
                is WatchVolumePage -> rotate(if (panel.seeking) BezelRole.SEEK else BezelRole.VOLUME,delta)
                is WatchTilePlayer -> rotate(role(true),delta)
                null -> rotate(role(false),delta)
            }
            return true
        }
        return super.dispatchGenericMotionEvent(event)
    }
}
