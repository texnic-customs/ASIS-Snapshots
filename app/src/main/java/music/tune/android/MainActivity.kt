package music.tune.android

import coil.imageLoader
import android.animation.ValueAnimator
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.Insets
import androidx.core.widget.doAfterTextChanged
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import androidx.lifecycle.withResumed
import kotlinx.coroutines.launch
import org.json.JSONArray
import java.util.Locale

internal enum class Tab(val label: String, val symbol: Symbol) {
    HOME("Главная", Symbol.HOME), SEARCH("Поиск", Symbol.SEARCH), LIBRARY("Коллекция", Symbol.LIBRARY)
}

private enum class Screen(val label: String) {
    HOME("ASIS"), SEARCH("Поиск"), LIBRARY("Коллекция"), LIKES("Мне нравится"), DISLIKES("Не нравится"),
    PERSONAL("Мои треки"), HISTORY("История"), DOWNLOADS("Скачанные треки"), ALBUMS("Альбомы"), ARTISTS("Исполнители"),
    SETTINGS("Настройки"), DETAILS(""), ARTIST_TRACKS("Все треки"), SHELF(""), CLIPS("Клипы"), CONCERTS("Концерты"),
    WAVE_ROOMS("Моя волна на двоих"), STATIONS("Все волны"), KIDS("Детям"), STATS("Статистика"),
    PODCASTS("Подкасты"), BOOKS("Аудиокниги"), HIDDEN_ARTISTS("Скрытые исполнители"), STORAGE("Занятое место"),
    REPLACEMENT("Подмена"), ARTIST_COLLECTION("У вас в коллекции"), ARTIST_WAVE("Слушали в Волне"),
    CHANGES("Что нового"), ERROR_LOG("Журнал ошибок"), CHART("Чарт Яндекс Музыки")
}

private data class ReplacementTarget(val kind: String, val id: String, val title: String, val track: Track? = null)
private class Route(val screen: Screen, var card: Card? = null, val shelf: Shelf? = null, val replacement: ReplacementTarget? = null) {
    var artistReleases: ArtistDiscography? = null
    var linkedTrack: LinkedTrack? = null
    var position: TrackListPosition? = null
    var filter = ""
    var order = TrackOrder.ORIGINAL
    var downloadedOnly = false
    var filterVisible = false
    var beforeFilter: TrackListPosition? = null
    var returnToArtist = false
    var chipId: String? = null
}
private data class TrackListPosition(val index: Int, val offset: Int, val trackId: String?)
private data class TrackList(
    val tracks: List<Track>,
    val context: PlayContext,
    val art: Symbol? = null,
    val card: Card? = null,
    val diskBytes: Long? = null,
)
private enum class TrackOrder(val label: String) {
    ORIGINAL("Как в списке"), TITLE("По названию"), ARTIST("По исполнителю"),
    RECENT("Сначала новые"), OLDEST("Сначала старые")
}

private enum class SearchPagination { MORE, LOADING, RETRY }
private const val PODCAST_FILTER = 5

private data class SearchPage(
    val results: SearchResults,
    val number: Int,
    var firstVisible: Int = 0,
    var top: Int = 0,
    var retry: Boolean = false,
)

private sealed interface Row {
    class Layout(val cache: Boolean = false, val make: () -> View) : Row {
        private var cached: View? = null
        fun obtain(parent: ViewGroup): View {
            if (!cache) return make()
            val existing = cached
            if (existing != null) {
                val owner = existing.parent as? ViewGroup
                if (owner == null) return existing
                if (owner !== parent) {
                    owner.removeView(existing)
                    return existing
                }
                return make()
            }
            return make().also { cached = it }
        }
    }
    class Music(
        val track: Track,
        val play: () -> Unit,
        val menu: (View) -> Unit,
        val number: Int? = null,
        val reorderIndex: Int? = null,
        val trailingLabel: String? = null,
        val chartPosition: Int? = null,
    ) : Row
    class Entry(val card: Card, val open: () -> Unit) : Row
    data object WaveHead : Row
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class MainActivity : ComponentActivity(), Player.Listener {
    internal val store get() = (application as TuneApp).store
    internal val carMode by lazy { store.preferences.getBoolean(CarDisplay.ENABLED, false) }
    override fun attachBaseContext(base: android.content.Context) = super.attachBaseContext(CarDisplay.wrap(base))

    internal fun applyCarLayout() {
        reopenSettings = true
        openSettingsGroups.add("HQ Audio")
        returnToCarSettings = true
        recreate()
    }
    private var returnToCarSettings = false
    private val appearance: String get() = store.preferences.getString("appearance", "dark") ?: "dark"
    private val lightMode: Boolean get() = AsisThemes.selected(store.preferences) == AsisThemes.STANDARD && when (appearance) {
        "light" -> true
        "dark" -> false
        else -> resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK == android.content.res.Configuration.UI_MODE_NIGHT_NO
    }
    internal val ui by lazy { TuneUi(this, TuneColors(lightMode)) }
    internal val playbackMotion by lazy { PlaybackMotion(this) }
    internal var controller: MediaController? = null
        private set
    internal var referencePlayer: androidx.media3.exoplayer.ExoPlayer? = null
    internal var sqPreparing: Job? = null
    internal fun hqController(): androidx.media3.common.Player? = referencePlayer ?: controller
    private val versionTaps = VersionTaps()
    internal var onLibraryFile: ((android.net.Uri)->Unit)? = null
    internal val libraryFile = pickDocument { uri ->
        val handler=onLibraryFile
        onLibraryFile=null
        if(uri!=null)handler?.invoke(uri)
    }
    internal val sqZip = pickDocument { uri ->
        if (store.localRole() != null && !isDestroyed && !isFinishing) {
            if (uri != null) importSqZip(uri) else showSqReferences()
        }
    }
    internal val deviceMusicPicker = DeviceMusicPicker(this)
    private var controllerFuture: com.google.common.util.concurrent.ListenableFuture<MediaController>? = null
    private var pendingPlayback: (() -> Unit)? = null
    private var tab = Tab.HOME
    private val paths = Tab.entries.associateWith { ArrayDeque<Route>() }
    private val roots = mapOf(Tab.HOME to Route(Screen.HOME), Tab.SEARCH to Route(Screen.SEARCH), Tab.LIBRARY to Route(Screen.LIBRARY))
    private val stack get() = paths.getValue(tab)
    private val route get() = stack.lastOrNull() ?: roots.getValue(tab)
    private var displayedRoute: Route? = null
    private var restorePosition: TrackListPosition? = null
    private var pageHasRows = false
    private var pendingLink: Uri? = null
    private var linkLookup: Job? = null
    // Kept only in this activity until the controller connects. Never persist shared words.
    private data class IncomingLyrics(val uid: String, val trackId: String?, val text: String)
    private var incomingLyrics: IncomingLyrics? = null
    private var geniusReturn: Pair<String, String>? = null
    private var pendingShortcut: String? = null
    private var pendingWidgetTarget: String? = null
    private var pendingVoiceSearch: String? = null
    private var openPlayerOnConnect = false
    private var restoreLyrics = false
    private var restoreSqScene = false
    private var reopenSettings = false
    private var pageJob: Job? = null
    private var waveJob: Job? = null
    private val waveReturn = WaveReturn()
    private var requestedFilters:String?=null
    private var filterProblem:String?=null
    private var activeFilters:Pair<String?,String>?=null
    private var playRequest = 0L
    private var homeReturn: IconView? = null
    private var homeSpinner: ProgressBar? = null
    private var homeOutput: PlayerOutputLabel? = null
    private var settingsOutput: BluetoothOutput? = null
    private var settingsProfile: String? = null
    private var homePhase = HomeReturnPhase.IDLE
    private val returningHome get() = homePhase != HomeReturnPhase.IDLE
    private var loginJob: Job? = null
    private var loginFailed = false
    private var userId: String? = null
    private data class HomeRowsKey(
        val page: HomePage?,
        val trending: Boolean,
        val offline: Boolean,
        val error: String?,
        val downloaded: Int,
        val loading: Boolean,
        val waveWheel: Boolean,
    )
    private var home: HomePage? = null
    private var trending = false
    private var waveHead: HomeWaveHead? = null
    private var libraryTop: View? = null
    private var themeDimSlider: View? = null
    private val topLocation = IntArray(2)
    private var topAnimation: android.animation.ValueAnimator? = null

    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        if (ev.actionMasked == android.view.MotionEvent.ACTION_DOWN) topAnimation?.cancel()
        return super.dispatchTouchEvent(ev)
    }
    override fun dispatchGenericMotionEvent(ev: android.view.MotionEvent): Boolean {
        if (ev.actionMasked == android.view.MotionEvent.ACTION_SCROLL) topAnimation?.cancel()
        return super.dispatchGenericMotionEvent(ev)
    }

    private fun returnToTop() {
        topAnimation?.cancel()
        val scroll = settingsScroll
        val rows = list
        if (!android.animation.ValueAnimator.areAnimatorsEnabled()) {
            scroll?.scrollTo(0,0)
            rows?.setSelectionFromTop(0,0)
            return
        }
        val origin = scroll?.scrollY ?: 0
        val firstIndex = rows?.firstVisiblePosition ?: 0
        val rowHeight = rows?.getChildAt(0)?.height?.coerceAtLeast(1) ?: 1
        val clipped = (rows?.paddingTop ?: 0) - (rows?.getChildAt(0)?.top ?: 0)
        val units = firstIndex + clipped.coerceAtLeast(0).toFloat() / rowHeight
        val height = (scroll ?: rows)?.height?.coerceAtLeast(1) ?: return
        val screens = (origin + units * rowHeight) / height
        topAnimation = android.animation.ValueAnimator.ofFloat(1f, 0f).apply {
            duration = (330L + (screens * 40).toLong()).coerceAtMost(900L)
            interpolator = android.view.animation.AccelerateDecelerateInterpolator()
            addUpdateListener { anim ->
                if (scroll !== settingsScroll || rows !== list) { anim.cancel(); return@addUpdateListener }
                val left = anim.animatedValue as Float
                scroll?.scrollTo(0,(left * origin).toInt())
                if (rows != null && rows.count > 0) {
                    val position = units * left
                    val index = position.toInt().coerceIn(0, rows.count - 1)
                    val h = rows.getChildAt(index - rows.firstVisiblePosition)?.height ?: rowHeight
                    rows.setSelectionFromTop(index, -((position-index)*h).toInt())
                }
            }
            start()
        }
    }

    private fun updateTopButton(view: View) {
        if (view !== list && view !== settingsScroll) return
        val button = libraryTop ?: return
        var show = view.canScrollVertically(-1) && !selecting
        val target = when {
            !show -> null
            view === settingsScroll -> themeDimSlider
            view is ListView && view.lastVisiblePosition == view.count - 1 ->
                view.getChildAt(view.childCount - 1)?.takeIf { it.tag === WaveFooter }
            else -> null
        }
        // Keep the link and dimming control tappable while they scroll through the button.
        if (target?.isShown == true) {
            button.getLocationInWindow(topLocation)
            val y = topLocation[1]
            target.getLocationInWindow(topLocation)
            val bottom = topLocation[1] + target.height - if (target.tag === WaveFooter) target.paddingBottom else 0
            show = y + button.height <= topLocation[1] || bottom <= y
        }
        button.visibility = if (show) View.VISIBLE else View.INVISIBLE
    }
    private var cachedHomeWaveHead: HomeWaveHead? = null
    private var cachedHomeKey: HomeRowsKey? = null
    private var cachedHomeRows: List<Row>? = null
    private var homeError: String? = null
    private var homeLoaded = false
    private var loadingHome = false
    private var firstHomeLoad = true
    private var homeHeader: LinearLayout? = null
    private var pcShortcut: IconView? = null
    internal var displayedPc: PcRemoteState? = null
        private set
    private val controlsPc get() = store.pcRemote.state.value.controlsPc
    internal fun displayedTrack() = if (controlsPc) displayedPc?.displayTrack() else currentTrack()
    private fun displayedPlaying() = if (controlsPc) displayedPc?.playing == true else controller?.isPlaying == true

    internal fun pcCommand(cmd: String, value: Long = 0L) {
        val pc = displayedPc ?: return
        if (!store.pcRemote.send(cmd, value, pc.trackId)) toast("Не удалось выполнить команду на ПК")
    }

    private fun playOnComputer(request: org.json.JSONObject?) {
        val message = store.pcRemote.select(request)
        toast(message)
    }

    private fun openDisplayedPlayer() {
        showPlayer()
    }

    private fun displayedAction(command: String, local: () -> Unit) {
        val pc = displayedPc ?: return if (controlsPc) pcRemotePanel() else local()
        if (!store.pcRemote.send(command, expected = pc.trackId)) updatePlaying()
    }

    internal fun skipDisplayed(forward: Boolean) {
        if (forward) displayedAction("next", ::next) else displayedAction("previous", ::previousTrack)
    }

    internal var pcRemoteSheet: android.app.Dialog? = null
    private var hasMiniTrack = false
    private var libraryPlaylistFilter = 0
    private var details: MusicPage? = null
    private var reordering = false
    private var reorderJob: Job? = null
    private var detailMenu: View? = null
    private var reorderDone: View? = null
    private var trackList: TrackList? = null
    private var trackFilter = ""
    private var trackOrder = TrackOrder.ORIGINAL
    private var onlyDownloaded = false
    private var trackChips: List<TrackFilter> = emptyList()
    private var selectedTrackChip: String? = null
    private var trackChipsKey: String? = null
    private var trackChipsJob: Job? = null
    private val trackChipsCache = mutableMapOf<String, List<TrackFilter>>()
    private var filterField: EditText? = null
    private var genreSearch: GenreSearch? = null
    private var filterBar: View? = null
    private var filterLauncher: View? = null
    private var selecting = false
    private val selectedTracks = linkedSetOf<String>()
    private var selectionBar: LinearLayout? = null
    private var toolbarTitle: TextView? = null
    private var detailToolbar: View? = null
    private var detailTone: Int? = null
    private var detailChrome = Color.TRANSPARENT
    private var list: ListView? = null
    private var refreshLayout: TuneRefreshLayout? = null
    private var adapter: PageAdapter? = null
    private var settingsScroll: ScrollView? = null
    private var settingsBody: LinearLayout? = null
    private var settingsDirectory: SettingsDirectory? = null
    private val openSettingsGroups = mutableSetOf<String>()
    private var lyricsMirrorField: EditText? = null
    private var pendingSettingsRefresh = false
    private var listHasContent = false
    private val playbackBindings = mutableSetOf<() -> Unit>()
    private var downloadRows = emptyList<Pair<String, String?>>()
    private var downloadsDiskBytes: Long? = null
    private var downloadsDiskKey: Pair<Int, Int>? = null
    private var downloadsDiskJob: Job? = null
    private var searchField: EditText? = null
    private var searchFilters: LinearLayout? = null
    private var searchFiltersKey: Pair<Boolean, Int>? = null
    private var searchTopFade: View? = null
    private var suggestions: LinearLayout? = null
    internal var discovery: List<Shelf> = emptyList()
    private var suggestionJob: Job? = null
    private var searchFilter = 0
    private var searchText = ""
    private var searchDraft = ""
    private val searchPages = mutableMapOf<Int, SearchPage>()
    private var searchHints: Pair<String, List<String>>? = null
    private var cityName = ""
    private var city: String? = null
    private var documentTrack: Track? = null
    private var fileExportJob: Job? = null
    private var exportExtension: String? = null
    private var exportOwner: String? = null
    private var explicitFlac = false
    private var exportPlaylistText: String? = null
    private var mediaPickerPlaylist: Card? = null
    private var coverPickerTarget: ReplacementTarget? = null
    private var statsDays: Int? = 30
    private var statsClearButton: IconView? = null
    private var reduceAi: Boolean? = null
    private var updateCheck: Job? = null
    private var lastUpdateCheck = 0L
    private var updatePrompt: UpdatePrompt? = null
    private var announcedUpdate = 0
    private var manualUpdatePending = false
    private var availableUpdate: AppUpdate? = null
    private val errorLog = ArrayDeque<String>()
    internal fun recordPickerFailure(method: String, failure: RuntimeException) {
        val kind = when (failure) {
            is SecurityException -> "доступ запрещён"
            is android.content.ActivityNotFoundException -> "нет обработчика"
            else -> "ошибка файлового менеджера"
        }
        if (errorLog.size >= 50) errorLog.removeLast()
        errorLog.addFirst("Выбор файлов ($method) · $kind")
    }
    private var settingsStorage: Pair<Long, Long>? = null
    private var settingsStorageJob: Job? = null
    private lateinit var root: FrameLayout
    private var scene: MusicBackdrop? = null
    private val widgetStyleObserver = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key?.startsWith("routeTaste:") == true || key?.startsWith("deviceTaste:") == true) {
            if (key.endsWith(":color") || key.endsWith(":name") || key.startsWith("deviceTaste:")) {
                homeOutput?.update(displayedPc, force = true)
                playerPanel?.refreshOutput()
            }
        }
        if (key == AsisThemes.KEY || key == AsisThemes.KEY_DIM || key == "appAccent" || key == "appearance")
            NowPlayingWidget.refresh(this)
    }
    private var stage: FrameLayout? = null
    private var bottomFade: View? = null
    private var bottomDock: LinearLayout? = null
    private lateinit var content: LinearLayout
    private lateinit var mini: ViewGroup
    private lateinit var miniPager: MiniTrackPager
    private lateinit var navigation: View
    private var dockTabs: DockTabs? = null
    private var playerPanel: PlayerPanel? = null
    private var closingPlayer: View? = null
    private var videoPanel: ClipPanel? = null
    internal val hasOverlay get() = playerPanel != null || videoPanel != null
    private var toastHost: View? = null
    private var toastPill: TextView? = null
    private var toastHide: Runnable? = null
    private val ruCollator: java.text.Collator by lazy { java.text.Collator.getInstance(Locale.forLanguageTag("ru")) }
    private var lastSystemBarLight: Boolean? = null
    private var lastStatusBarColor: Int? = null
    private var libraryQueuedCount = -1
    private var systemInsets = Insets.NONE
    private var imeBottom = 0
    private var loginView: View? = null

    internal var bridgeScanResult: ((String?) -> Unit)? = null
    internal val scanLibraryQr = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val callback=bridgeScanResult
        bridgeScanResult=null
        callback?.invoke(if(result.resultCode==Activity.RESULT_OK) result.data?.getStringExtra("SCAN_RESULT") else null)
    }

    private val login = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_FIRST_USER && store.profile.value == null) {
            loginFailed = true
            showLogin()
            return@registerForActivityResult
        }
        if (result.resultCode != Activity.RESULT_OK) return@registerForActivityResult
        val value = LoginActivity.takeToken(result.data) ?: return@registerForActivityResult
        loginJob?.cancel()
        loginJob = lifecycleScope.launch {
            loginFailed = false
            if (store.profile.value == null) showLogin(connecting = true)
            try {
                store.login(value)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                loginFailed = true
                if (store.profile.value == null) showLogin()
                else toast("Войти не получилось. Попробуйте ещё раз.")
            }
        }
    }
    private val batch by lazy { androidx.lifecycle.ViewModelProvider(this)[BatchProgress::class.java] }
    private val personalFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        val owner=batch.pickerOwner ?: return@registerForActivityResult
        batch.pickerOwner=null
        if (tree != null && owner==userId && !runCatching {
                tree.scheme=="content" && !tree.authority.isNullOrBlank() &&
                    android.provider.DocumentsContract.isTreeUri(tree)
            }.getOrDefault(false)) {
            chooseFolderFallback(owner)
            return@registerForActivityResult
        }
        if(tree!=null && owner==userId) action(onError = { if (owner==userId) chooseFolderFallback(owner) }) {
            val rows=contentResolver.songsUnder(tree)
            if(owner!=userId)return@action
            if(rows.isEmpty())return@action toast("В этой папке нет музыки")
            val note=if(rows.size>ImportLimits.batch) "Добавим первые 300 записей. Для остальных выберите вложенную папку."
                else "Найдено записей вместе с вложенными папками · "+rows.size
            confirm("Добавить музыку с телефона?", "Добавить", note) {
                if(store.profile.value?.uid==owner) batch.run(store, rows.take(ImportLimits.batch))
            }
        }
    }
    private val importPersonal = FilePicker(this, true) result@{ uris ->
        val owner = batch.pickerOwner ?: return@result
        batch.pickerOwner = null
        if (owner != userId || store.profile.value?.uid != owner) return@result
        if (uris.size > 1) {
            batch.run(store,uris)
            return@result
        }
        val uri = uris.singleOrNull()
        if (uri != null) action {
            val sample = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { store.personal.preview(uri) }
            if (owner == userId) personalForm.open(sample = sample, uri = uri)
        }
    }

    private fun chooseFolderFallback(owner:String) {
        if (owner != userId || isFinishing || isDestroyed) return
        confirm("Устройство не поддерживает выбор папки", "Выбрать файлы",
            "Можно выбрать несколько песен. Если файловый менеджер не открывается, используйте «Из медиатеки Android».") {
            if (owner==userId && store.profile.value?.uid==owner && batch.pickerOwner==null) {
                batch.pickerOwner = owner
                importPersonal.launch(arrayOf("audio/*"))
            }
        }
    }

    private val personalForm = PersonalSongForm(this)

    internal fun openPersonalEditor(artist: Card? = null) = personalForm.open(artist)

    internal fun personalAdded(track: Track, cloud: Boolean, uid: String) {
        if (userId != uid || store.profile.value?.uid != uid) return
        searchPages.clear()
        when (route.screen) {
            Screen.SETTINGS -> settings(loadAi = false, force = true)
            Screen.SEARCH -> loadSearch()
            else -> route.card?.takeIf { it.kind == Kind.ARTIST }?.let { loadDetails(it) }
        }
        toast("Песня добавлена на телефон")
        if (cloud) confirmPersonalUpload(track, uid)
    }

    private fun confirmPersonalUpload(track: Track, uid: String) {
        if (uid != userId || store.profile.value?.uid != uid) return
        tuneConfirm("Загрузить MP3 в Яндекс?", "Загрузить",
            "Яндекс Музыка получит исходный MP3 со встроенными тегами, имя исполнителя и название песни. " +
            "Файл попадёт в закрытый плейлист «${PersonalUpload.TITLE}». " +
            "Отдельно выбранные обложка и текст останутся на этом устройстве.") {
            if (uid != userId || store.profile.value?.uid != uid) return@tuneConfirm
            toast("Загружаем MP3 в Яндекс Музыку")
            action(onError = { if (uid == userId) toast("На телефоне песня сохранена. $it") }) {
                val file = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    store.files.personalUploadFile(uid, track.id)
                }
                val result = store.uploads.uploadPersonalMp3(uid, file, track.artistText, track.title)
                if (uid == userId && store.profile.value?.uid == uid) {
                    tuneConfirm(if (result.duplicate) "Уже в плейлисте" else "Яндекс принял MP3", "Открыть",
                        "После обработки запись появится в плейлисте «${PersonalUpload.TITLE}». " +
                        "Поставьте лайк этой записи, чтобы добавить её в «Мне нравится».", negative = "Готово") {
                        if (uid == userId) { closePlayer(); openCard(result.playlist) }
                    }
                }
            }
        }
    }

    private suspend fun observeImport() {
        var dialog: android.app.Dialog? = null
        val label = ui.line("",17,bold=true)
        val bar = ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal).apply {
            progressTintList = ColorStateList.valueOf(ui.palette.accent)
        }
        try {
            batch.state.collect { current ->
                if(current == null || current.summary != null) {
                    dialog?.dismiss()
                    dialog = null
                    if (current?.summary != null) {
                        batch.state.value = null
                        searchPages.clear()
                        if (route.screen == Screen.SEARCH) loadSearch()
                        toast(current.summary)
                    }
                } else {
                    if(dialog == null) {
                        val content = ui.column().apply {
                            setPadding(ui.dp(22),ui.dp(22),ui.dp(22),ui.dp(22))
                            (label.parent as? ViewGroup)?.removeView(label)
                            (bar.parent as? ViewGroup)?.removeView(bar)
                            addView(label,ui.full())
                            addView(bar,ui.full(28))
                            addView(ui.button("Остановить") { batch.stop() },ui.full())
                        }
                        dialog = bottomSheet(content).apply { setCancelable(false); show(); window?.setLayout(-1,-2) }
                    }
                    label.text = "Добавление музыки · "+current.count+" / "+current.total
                    bar.max = current.total
                    bar.progress = current.count
                }
            }
        } finally { dialog?.dismiss() }
    }

    internal fun editLyrics(track: Track, fromPlayer: Boolean = false) {
        openLyricEditor(track, fromPlayer) { playerPanel?.refreshLyrics(track) }
    }

    internal fun refreshSharedTrack(track: Track) { playerPanel?.refreshLyrics(track) }
    internal fun checkedLrc(track: Track, text: String): String? = playerPanel?.checkedLrc(track, text)
    internal fun previewLyricDraft(track: Track, base: Long?) { playerPanel?.previewLyricDraft(track, base) }

    private fun receiveLyrics(intent: Intent) {
        val source = geniusReturn
        geniusReturn = null
        incomingLyrics = null
        val text = intent.lyricPayload()
        // Drop the incoming extras, including styled spans or attachments, after extraction.
        setIntent(Intent(this, MainActivity::class.java))
        if (intent.action == Intent.ACTION_SEND && text != null) {
            (asisLinks.extract(text) ?: SHARED_LINK.find(text)?.value)?.takeIf { it.length <= 2048 }?.let {
                pendingLink = Uri.parse(it)
                applyPendingLink()
                return
            }
        }
        val value = text?.let(::plainLyricInput)
        val uid = store.profile.value?.uid
        if (value == null || uid == null) {
            root.post { toast(if (uid == null) "Сначала войдите в ASIS и включите песню"
                else "Выделите слова песни. Нужен текст до 80 000 символов без вложений") }
            return
        }
        incomingLyrics = IncomingLyrics(source?.first ?: uid, source?.second ?: currentTrack()?.id, value)
        root.post { offerLyricImport() }
    }

    private fun offerLyricImport() {
        if (isFinishing || isDestroyed || controller == null || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        val track = currentTrack()
        val uid = store.profile.value?.uid
        val received = incomingLyrics
        if (received != null) {
            incomingLyrics = null
            if (track == null || received.uid != uid || (received.trackId != null && received.trackId != track.id)) {
                toast("Откройте нужную песню и отправьте текст ещё раз")
                return
            }
            openLyricEditor(track, fromPlayer = true, incoming = received.text) { playerPanel?.refreshLyrics(track) }
            return
        }
        val (owner, id) = geniusReturn ?: return
        geniusReturn = null
        if (track == null || owner != uid || track.id != id || playerPanel?.lyricsVisible != true || store.hasOwnLyrics(track)) return
        tuneConfirm("Вставить слова песни?", "Вставить",
            track.title + " · " + track.artistText + "\n\nЕсли скопировали текст, проверьте его перед сохранением.",
            negative = "Позже") {
            if (owner == store.profile.value?.uid && currentTrack()?.id == id) editLyrics(track, fromPlayer = true)
            else toast("Трек или аккаунт сменился")
        }
    }

    internal fun chooseLyrics(track: Track) {
        documentTrack = track
        importLyrics.launch(arrayOf("*/*"))
    }

    private val importLyrics = pickDocument { uri ->
        val track = documentTrack
        documentTrack = null
        if (uri != null && track != null) action {
            store.importLyrics(track, uri, inPlayer = currentTrack()?.id == track.id)
            playerPanel?.refreshLyrics(track)
            toast("Текст сохранён на телефоне")
        }
    }

    private var audioOwner: String? = null
    private fun attachRecording(track: Track) {
        audioOwner = userId ?: return
        documentTrack = track
        importAudio.launch(arrayOf("audio/*"))
    }

    private val importAudio = pickDocument { uri ->
        val track = documentTrack
        documentTrack = null
        val owner = audioOwner
        audioOwner = null
        if (uri != null && track != null) action {
            if (owner == null || owner != userId) throw MusicError("Выберите запись заново")
            store.files.replace(track, uri)
            if (owner != userId) return@action
            store.files.selectVersion(track, "auto")
            route.replacement?.takeIf { it.id == track.id }?.let(::replacement)
            toast("Подмена сохранена. Запустите трек заново")
        }
    }
    private val exportAudio = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val track = documentTrack
        documentTrack = null
        val uri = result.data?.data
        val format = exportExtension
        val owner = exportOwner
        val wasExplicitFlac = explicitFlac
        explicitFlac = false
        if (result.resultCode == Activity.RESULT_OK && uri != null && track != null) action {
            if (format == null) throw MusicError("Выберите формат заново")
            if (owner == null || owner != userId) throw MusicError("Аккаунт изменился")
            store.files.export(track, uri, format, preparedFlacOnly = wasExplicitFlac)
            toast("Файл сохранён · " + format.uppercase(Locale.ROOT))
        } else if (wasExplicitFlac) store.files.cancelFlacExport()
        exportExtension = null
        exportOwner = null
    }
    private val importPlaylistDocument = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) action {
            val text = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val input = contentResolver.openInputStream(uri) ?: throw MusicError("Не удалось открыть файл")
                input.bufferedReader().use { reader ->
                    val buffer = CharArray(64 * 1024)
                    val result = StringBuilder()
                    while (true) {
                        val count = reader.read(buffer)
                        if (count < 0) break
                        result.append(buffer, 0, count)
                        if (result.length > 1_000_000) throw MusicError("Файл плейлиста слишком большой")
                    }
                    result.toString()
                }
            }
            importPlaylist(text)
        }
    }
    internal val saveWatchPackage = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/vnd.android.package-archive")
    ) { uri ->
        if (uri != null) action {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val apk = UpdateInstaller.watchExport(this@MainActivity)
                if (!apk.isFile) throw MusicError("Скачайте APK часов ещё раз")
                try {
                    apk.inputStream().use { input ->
                        val output = contentResolver.openOutputStream(uri, "wt")
                            ?: throw MusicError("Выберите другую папку для APK")
                        output.use { if (input.copyTo(it) != apk.length()) throw MusicError("Файл сохранён не полностью") }
                    }
                } catch (_: java.io.IOException) {
                    throw MusicError("Не удалось сохранить APK часов. Проверьте свободное место.")
                }
            }
            toast("APK сохранён. Выберите его в приложении для установки на часы")
        }
    }
    private val exportPlaylistDocument = registerForActivityResult(ActivityResultContracts.CreateDocument("audio/x-mpegurl")) { uri ->
        val text = exportPlaylistText
        exportPlaylistText = null
        if (uri != null && text != null) action {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val output = contentResolver.openOutputStream(uri, "wt") ?: throw MusicError("Не удалось сохранить плейлист")
                output.bufferedWriter().use { it.write(text) }
            }
            toast("Плейлист сохранён")
        }
    }
    private val uploadTrackDocuments = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { documents ->
        val playlist = mediaPickerPlaylist
        mediaPickerPlaylist = null
        if (documents.isNotEmpty()) action {
            if (playlist != null && playlist.owner != userId) throw MusicError("Выбран другой аккаунт")
            store.uploads.upload(documents.take(100), playlist)
            if (playlist != null && route.card?.key == playlist.key) loadDetails(playlist)
        }
    }
    private val playlistCoverDocument = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        val card = mediaPickerPlaylist
        mediaPickerPlaylist = null
        if (uri != null && card != null && card.owner == userId) action {
            val jpeg = imageJpeg(uri)
            val cover = store.online { uploadPlaylistCover(card, jpeg) }
            val changed = card.copy(cover = cover)
            store.changeLocalPlaylist(changed)
            if (route.card?.key == card.key) loadDetails(changed)
        }
    }
    private val localCoverDocument = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        val target = coverPickerTarget
        coverPickerTarget = null
        if (uri != null && target != null) action {
            val uid = store.requireUser().uid
            val bytes = imageJpeg(uri)
            if (store.profile.value?.uid != uid) return@action
            val cover = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { store.overrides.storeImage(bytes) }
            val before = store.overrides.read(uid, target.kind, target.id)
            saveReplacement(target, before.copy(cover = cover))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        if (lightMode) setTheme(R.style.TuneLightTheme)
        val colors = AppAccents.current
        theme.applyStyle(if (lightMode) colors.lightStyle else colors.style, true)
        super.onCreate(savedInstanceState)
        configurePlayerWindow(window)
        updateSystemBars()
        tab = savedInstanceState?.getString("tab")?.let { optional { Tab.valueOf(it) } } ?: Tab.HOME
        returnToCarSettings = savedInstanceState?.getBoolean("returnToCarSettings") == true
        if (savedInstanceState?.getBoolean("reopenSettings") == true) stack.addLast(Route(Screen.SETTINGS))
        savedInstanceState?.getStringArrayList("settingsGroups")?.let(openSettingsGroups::addAll)
        searchDraft = savedInstanceState?.getString("search").orEmpty()
        searchText = searchDraft.trim()
        searchFilter = savedInstanceState?.getInt("searchFilter")?.takeIf { it in FILTERS.indices } ?: 0
        exportExtension = savedInstanceState?.getString("exportExtension")
        exportOwner = savedInstanceState?.getString("exportOwner")
        explicitFlac = savedInstanceState?.getBoolean("explicitFlac") == true
        documentTrack = savedInstanceState?.getString("document")?.let { optional { Track.parse(org.json.JSONObject(it)) } }
        audioOwner = savedInstanceState?.getString("audioOwner")
        mediaPickerPlaylist = savedInstanceState?.getString("mediaPickerPlaylist")?.let { optional { Card.fromCache(org.json.JSONObject(it)) } }
        city = store.preferences.getString("city", null)
        cityName = store.preferences.getString("cityName", "").orEmpty()
        openPlayerOnConnect = savedInstanceState?.getBoolean("player") == true
        restoreLyrics = savedInstanceState?.getBoolean("playerLyrics") == true
        restoreSqScene = savedInstanceState?.getBoolean("playerSqScene") == true
        trending = savedInstanceState?.getBoolean("trending") == true
        savedInstanceState?.getString("savedRoute")?.let { saved ->
            restoreRoute(saved)
        }
        root = FrameLayout(this).apply { setBackgroundColor(ui.palette.background) }
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            systemInsets = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            applySystemInsets()
            insets
        }
        // Some fold and multi-window transitions only relayout the current window.
        root.addOnLayoutChangeListener { _,l,t,r,b,ol,ot,oldR,ob ->
            if (r-l != oldR-ol || b-t != ob-ot) root.post { adaptOpenPlayer() }
        }
        setContentView(root)
        if (savedInstanceState == null) root.postDelayed({
            if (!isFinishing && !isDestroyed && root.childCount == 0) {
                root.addView(ui.startupMark(), FrameLayout.LayoutParams(-1,-2,Gravity.CENTER))
            }
        },650L)
        store.preferences.registerOnSharedPreferenceChangeListener(widgetStyleObserver)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    videoPanel != null -> closeVideo()
                    playerPanel?.exitReading() == true -> Unit
                    playerPanel?.hideScene() == true -> Unit
                    playerPanel != null -> closePlayer(animate = true)
                    reordering -> setReordering(false)
                    selecting -> endSelection()
                    settingsDirectory?.close() == true -> Unit
                    filterBar != null -> closeTrackSearch()
                    stack.isNotEmpty() -> { stack.removeLast(); render() }
                    tab != Tab.HOME -> switchTab(Tab.HOME)
                    else -> { isEnabled = false; onBackPressedDispatcher.onBackPressed(); isEnabled = true }
                }
            }
        })
        if (savedInstanceState == null) accept(intent)
        else pendingLink = savedInstanceState.getString("pendingMusicLink")?.let(Uri::parse)
        connectPlayer()
        if (savedInstanceState?.getBoolean("pcRemoteOpen") == true && store.profile.value != null) {
            root.post { if (!isFinishing && !isDestroyed) pcRemotePanel() }
        }
        lifecycleScope.launch {
            var previousSelection = ""
            var remoteMode = false
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                val resumedPage = displayedRoute
                checkForUpdates()
                if (!store.offline) launch { store.refreshCatalogOnResume() }
                launch { store.profile.collect { user -> showAccount(user) } }
                launch {
                    val uid = store.profile.value?.uid
                    if (!store.offline && uid != null) {
                        optional { store.refreshAccount() }
                        if (uid == userId && resumedPage === displayedRoute && listHasContent &&
                            pageJob?.isActive != true && !reordering && resumedPage?.screen in COLLECTION_REFRESH_PAGES) {
                            load()
                        }
                    }
                }
                launch { store.messages.collect(::toast) }
                launch { observeAudioConflicts() }
                launch { observeImport() }
                launch { personalForm.observe() }
                launch { store.likes.collect { refreshCollection(); updatePlaying() } }
                launch { store.dislikes.collect { refreshCollection(); playerPanel?.update() } }
                launch { store.savedCards.collect { refreshCollection() } }
                var lastCatalogVersion = store.catalogVersion.value
                launch {
                    store.catalogVersion.collect { ver ->
                        if (ver == lastCatalogVersion) return@collect
                        lastCatalogVersion = ver
                        searchPages.clear()
                        home = null
                        homeLoaded = false
                        refreshCollection()
                        if (route.screen == Screen.SEARCH && searchText.isNotBlank()) loadSearch(refreshFirstPage = true)
                        else if (route.screen in setOf(
                                Screen.DETAILS, Screen.PERSONAL, Screen.LIKES, Screen.DISLIKES, Screen.HISTORY, Screen.ALBUMS,
                                Screen.ARTISTS, Screen.HIDDEN_ARTISTS, Screen.ARTIST_TRACKS, Screen.ARTIST_COLLECTION,
                                Screen.DOWNLOADS, Screen.PODCASTS, Screen.BOOKS
                            ) && !reordering && !selecting
                        ) {
                            load()
                        }
                        playerPanel?.update()
                        updatePlaying()
                    }
                }
                launch { combine(store.ownPlaylists, store.savedPlaylists) { _, _ -> Unit }.collect {
                    if (route.screen == Screen.LIBRARY && userId != null) library()
                } }
                launch { store.waveExtras.cards.collect { updateWordCard() } }
                launch { store.waveExtras.wheel.collect { waveHead?.bindWheel() } }
                if (!BuildConfig.IS_WATCH) launch {
                    PlayingOutputs.changes.collect {
                        homeOutput?.update(displayedPc, force = true)
                        playerPanel?.refreshOutput()
                        if (route.screen == Screen.SETTINGS && (store.bluetoothOutput() != settingsOutput ||
                                store.tasteRoute(userId.orEmpty()) != settingsProfile))
                            settings(loadAi = false)
                    }
                }
                launch {
                    store.pcRemote.state.collect { state ->
                        if (state.selection == "missing" && previousSelection != state.selection) toast("Трек недоступен на компьютере")
                        previousSelection = state.selection
                        pcShortcut?.visibility = if (state.connected || state.connecting) View.VISIBLE else View.INVISIBLE
                        val modeChanged = remoteMode != state.controlsPc
                        remoteMode = state.controlsPc
                        if (modeChanged && remoteMode) {
                            cancelWaveRequest()
                            pendingPlayback = null
                            controller?.pause()
                        }
                        val pc = displayedPc
                        if (!modeChanged && state.onPhone && pc != null && state.sameDisplay(pc)) {
                            displayedPc = state
                            if (::miniPager.isInitialized) miniPager.progress(state.position, state.duration)
                            playerPanel?.progress()
                        } else if (modeChanged || pc != null || state.onPhone) {
                            if (modeChanged || pc == null || !state.onPhone) closePlayer()
                            updatePlaying()
                            updateWordCard()
                            if (route.screen != Screen.HOME) refreshRows()
                            playbackBindings.toList().forEach { it() }
                        }
                    }
                }
                launch { store.files.revision.collect {
                    if (route.screen == Screen.DOWNLOADS && userId != null) downloads()
                    if (route.screen == Screen.SETTINGS && userId != null) refreshSettingsStorage()
                    refreshCollection()
                    playerPanel?.update()
                } }
                launch { store.files.status.collect { states ->
                    if (route.screen == Screen.DOWNLOADS && userId != null) updateDownloadRows()
                    val visible = list
                    if (visible != null && route.screen != Screen.DOWNLOADS && route.screen != Screen.HOME) {
                        for (index in 0 until visible.childCount) {
                            (visible.getChildAt(index).tag as? ItemRow)?.updateDownloadStatus(states)
                        }
                    }
                    val queued = states.values.count { it.error == null }
                    if (queued != libraryQueuedCount) {
                        libraryQueuedCount = queued
                        if (route.screen == Screen.LIBRARY && userId != null) library()
                    }
                    playerPanel?.updateDownload()
                } }
                launch { store.sleepTimer.collect { playerPanel?.updateSleepButton() } }
                launch { store.files.paused.collect { if (route.screen == Screen.DOWNLOADS && userId != null) downloads() } }
                launch { store.files.networkWait.collect { if (route.screen == Screen.DOWNLOADS && userId != null) downloads() } }
                launch {
                    while (isActive) {
                        updateProgress()
                        delay(if (playerPanel?.followingWords == true) 45L else 150L)
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        accept(intent)
    }

    private fun syncWaveVolumeKey(keyCode: Int) {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP ||
            keyCode == KeyEvent.KEYCODE_VOLUME_DOWN ||
            keyCode == KeyEvent.KEYCODE_VOLUME_MUTE
        ) {
            waveHead?.refreshVolume()
            if (::root.isInitialized) root.post { waveHead?.refreshVolume() }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        topAnimation?.cancel()
        val handled = super.onKeyDown(keyCode, event)
        syncWaveVolumeKey(keyCode)
        return handled
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        val handled = super.onKeyUp(keyCode, event)
        syncWaveVolumeKey(keyCode)
        return handled
    }

    private fun accept(intent: Intent) {
        if (intent.action == OPEN_PLAYER) {
            if (currentTrack() != null && ::mini.isInitialized) showPlayer() else openPlayerOnConnect = true
        } else if (intent.action == Intent.ACTION_VIEW) {
            pendingLink = intent.data
            applyPendingLink()
        } else if (intent.action == Intent.ACTION_SEND || intent.action == Intent.ACTION_PROCESS_TEXT) {
            receiveLyrics(intent)
        } else if (intent.action in SHORTCUTS) {
            pendingShortcut = intent.action
            pendingWidgetTarget = intent.data?.lastPathSegment
            applyShortcut()
        } else if (intent.action == android.provider.MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH) {
            pendingVoiceSearch = intent.getStringExtra(android.app.SearchManager.QUERY).orEmpty()
            applyVoiceSearch()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("tab", tab.name)
        outState.putBoolean("returnToCarSettings", returnToCarSettings)
        outState.putBoolean("reopenSettings", reopenSettings)
        outState.putBoolean("pcRemoteOpen", pcRemoteSheet?.isShowing == true)
        if (route.screen == Screen.SETTINGS) outState.putStringArrayList("settingsGroups", ArrayList(openSettingsGroups))
        outState.putString("search", searchField?.text?.toString() ?: searchDraft)
        outState.putInt("searchFilter", searchFilter)
        outState.putString("exportExtension", exportExtension)
        outState.putString("exportOwner", exportOwner)
        outState.putBoolean("explicitFlac", explicitFlac)
        outState.putString("document", documentTrack?.stored()?.toString())
        outState.putString("audioOwner", audioOwner)
        outState.putString("mediaPickerPlaylist", mediaPickerPlaylist?.cached()?.toString())
        outState.putBoolean("player", playerPanel != null || openPlayerOnConnect)
        outState.putBoolean("playerLyrics", playerPanel?.returnToLyrics == true || restoreLyrics)
        outState.putBoolean("playerSqScene", playerPanel?.sceneOpen == true || restoreSqScene)
        outState.putBoolean("trending", trending)
        outState.putString("savedRoute", persistRoute())
        outState.putString("pendingMusicLink", pendingLink?.toString()?.takeIf { it.length <= 2048 })
    }

    // Restore the active page and its anchor on fold/unfold without serialising full queues.
    private fun persistRoute(): String? {
        saveTrackPage()
        if (userId == null || route.replacement != null || route.shelf != null) return null
        val r = route
        val pos = listPosition() ?: r.position
        return org.json.JSONObject().put("screen",r.screen.name).put("card",r.card?.cached())
            .put("first",pos?.index).put("offset",pos?.offset).put("track",pos?.trackId)
            .put("linkedTrack", r.linkedTrack?.id).put("linkPending", r.linkedTrack?.pending)
            .put("filter",r.filter.take(200)).put("order",r.order.name)
            .put("filterVisible",r.filterVisible)
            .put("beforeFilter", r.beforeFilter?.let {
                org.json.JSONObject().put("first", it.index).put("offset", it.offset).put("track", it.trackId)
            })
            .put("downloads",r.downloadedOnly).put("chip",r.chipId).toString().takeIf { it.length <= 24000 }
    }

    private fun restoreRoute(saved: String) {
        optional {
            val data = org.json.JSONObject(saved)
            val screen = Screen.valueOf(data.getString("screen"))
            val card = data.optJSONObject("card")?.let(Card::fromCache)
            val target = if (screen == route.screen) route else Route(screen,card).also { stack.addLast(it) }
            if (screen == Screen.DETAILS) {
                target.linkedTrack = data.text("linkedTrack")?.let { LinkedTrack(it, data.optBoolean("linkPending")) }
            }
            if (data.has("first")) target.position = TrackListPosition(data.optInt("first"),data.optInt("offset"),data.text("track"))
            target.filter = data.optString("filter")
            target.filterVisible = data.optBoolean("filterVisible", target.filter.isNotBlank())
            target.beforeFilter = data.optJSONObject("beforeFilter")?.let {
                TrackListPosition(it.optInt("first"), it.optInt("offset"), it.text("track"))
            }
            target.order = TrackOrder.valueOf(data.getString("order"))
            target.downloadedOnly = data.optBoolean("downloads")
            target.chipId = data.text("chip")
        }
    }

    private fun connectPlayer() {
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        val future = MediaController.Builder(this, token).buildAsync()
        controllerFuture = future
        future.addListener({
            if (isDestroyed) return@addListener
            try {
                controller = future.get().also { it.addListener(this) }
                pendingPlayback?.invoke()
                pendingPlayback = null
                updatePlaying()
                updateWaveContent()
                root.post { offerLyricImport() }
            } catch (_: Exception) {
                controllerFuture = null
                incomingLyrics = null
                pendingPlayback = null
                if (returningHome) homeFailed("Не удалось подключить плеер")
                if(requestedFilters!=null) {
                    cancelWaveRequest()
                    filterProblem="Не удалось подключить плеер. Нажмите и примените настройки ещё раз."
                    waveHead?.bindHero()
                }
                toast("Не удалось подключить плеер")
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun showAccount(account: Profile?) {
        androidx.lifecycle.ViewModelProvider(this)[ReportDrafts::class.java].useAccount(account?.uid)
        if (userId != null && userId != account?.uid) {
            incomingLyrics = null
            geniusReturn = null
            closeVideo()
            closePlayer()
            pageJob?.cancel()
            downloadsDiskJob?.cancel()
            downloadsDiskJob = null
            cancelWaveRequest()
            waveReturn.clear()
            activeFilters=null
            fileExportJob?.cancel()
            suggestionJob?.cancel()
            pendingPlayback = null
            home = null
            trending = false
            waveHead = null
        shakeGesture.listen(false)
            cachedHomeWaveHead = null
            cachedHomeKey = null
            cachedHomeRows = null
            homeLoaded = false
            details = null
            paths.values.forEach { it.clear() }
            roots.values.forEach { it.position = null }
            displayedRoute = null
            tab = Tab.HOME
            searchText = ""
            searchDraft = ""
            searchPages.clear()
            searchHints = null
            searchFilter = 0
            discovery = emptyList()
            reduceAi = null
            settingsStorageJob?.cancel()
            settingsStorage = null
            homeError = null
            loadingHome = false
        }
        if (account == null) {
            waveHead = null
        shakeGesture.listen(false)
            cachedHomeWaveHead = null
            cachedHomeKey = null
            cachedHomeRows = null
            updateCheck?.cancel()
            updatePrompt?.dismiss()
            availableUpdate = null
            announcedUpdate = 0
            lastUpdateCheck = 0L
            userId = null
            showLogin(loginJob?.isActive == true)
        } else if (account.uid != userId) {
            userId = account.uid
            render()
            checkForUpdates()
            applyPendingLink()
            applyShortcut()
            applyVoiceSearch()
        }
    }

    private fun applyVoiceSearch() {
        if (userId == null) return
        val query = pendingVoiceSearch ?: return
        pendingVoiceSearch = null
        if (mediaWaveRequest(query)) startWave(listOf(MY_WAVE), "Моя волна")
        else action {
            val found = store.mediaSearch(query)
            val first = found.indexOfFirst { !it.unavailable }
            if (first < 0) toast("Ничего не найдено") else playTracks(found, first, PlayContext("search", query, "Поиск"))
        }
    }

    private fun applyShortcut() {
        if (userId == null) return
        val command = pendingShortcut ?: return
        pendingShortcut = null
        when (command) {
            WIDGET_SHORTCUT -> {
                closePlayer()
                WidgetShelf.handle(this, pendingWidgetTarget, home, { push(Screen.HISTORY) }) { card ->
                    if (card.kind == Kind.PLAYLIST && card.id == "3" && card.owner == userId) push(Screen.LIKES)
                    else openCard(card)
                }
                pendingWidgetTarget = null
            }
            "music.tune.android.SHORTCUT_WAVE" -> {
                if (tab != Tab.HOME) switchTab(Tab.HOME)
                startWave(listOf(MY_WAVE), "Моя волна")
            }
            "music.tune.android.SHORTCUT_SEARCH" -> {
                tab = Tab.SEARCH
                stack.clear()
                render()
                searchField?.let { field ->
                    field.requestFocus()
                    field.post { getSystemService(InputMethodManager::class.java).showSoftInput(field, InputMethodManager.SHOW_IMPLICIT) }
                }
            }
            "music.tune.android.SHORTCUT_LIKES" -> {
                tab = Tab.LIBRARY
                stack.clear()
                push(Screen.LIKES)
            }
            OPEN_DOWNLOADS -> {
                tab = Tab.LIBRARY
                stack.clear()
                push(Screen.DOWNLOADS)
            }
        }
    }

    private fun applySystemInsets() {
        val bars = systemInsets
        val bottom = maxOf(bars.bottom, imeBottom)
        if (::content.isInitialized && content.isAttachedToWindow) {
            content.setPadding(bars.left, if (homeHeader != null) 0 else bars.top, bars.right, 0)
            homeHeader?.let { it.setPadding(it.paddingLeft, bars.top, it.paddingRight, 0) }
        }
        bottomDock?.setPadding(bars.left, 0, bars.right, bottom)
        loginView?.takeIf { it.isAttachedToWindow }?.setPadding(bars.left, bars.top, bars.right, bottom)
        playerPanel?.applyInsets(bars)
        videoPanel?.applyInsets(bars)
        if (::navigation.isInitialized) {
            navigation.visibility = if (imeBottom > bars.bottom) View.GONE else View.VISIBLE
        }
        updateDockInsets()
        if (imeBottom > bars.bottom) {
            lyricsMirrorField?.takeIf { it.hasFocus() }?.let { field ->
                field.post {
                    if (field.isAttachedToWindow && field.hasFocus()) {
                        field.requestRectangleOnScreen(
                            android.graphics.Rect(0, 0, field.width, field.height + ui.dp(16)),
                            false
                        )
                    }
                }
            }
        }
    }

    private val navHeight: Int get() = with(resources.configuration) {
        if (carMode) 68 else if (isBookWindow(screenWidthDp, screenHeightDp)) 56 else 64
    }

    private fun updateDockInsets() {
        val bottom = maxOf(systemInsets.bottom, imeBottom)
        val navVisible = ::navigation.isInitialized && navigation.visibility == View.VISIBLE
        val miniVisible = ::mini.isInitialized && mini.visibility == View.VISIBLE
        val selVisible = selectionBar?.visibility == View.VISIBLE
        val dockH = (if (navVisible) ui.dp(navHeight + 4) else 0) +
            (if (miniVisible) ui.dp(if (carMode) 74 else 66) else 0) +
            (if (selVisible) ui.dp(66) else 0)
        val scrollBottom = bottom + dockH + ui.dp(10)
        scene?.bottomSpace = bottom + dockH
        list?.let { it.setPadding(it.paddingLeft, it.paddingTop, it.paddingRight, scrollBottom) }
        settingsScroll?.let { it.setPadding(it.paddingLeft, it.paddingTop, it.paddingRight, scrollBottom) }
        settingsDirectory?.bottomPadding(scrollBottom)
        libraryTop?.let { top ->
            val params=top.layoutParams as FrameLayout.LayoutParams
            if (params.bottomMargin != scrollBottom) {
                params.bottomMargin=scrollBottom
                top.layoutParams=params
            }
        }
        bottomFade?.let { blur ->
            blur.visibility = if (dockH > 0) View.VISIBLE else View.GONE
            val h = bottom + dockH + ui.dp(if (miniVisible) 5 else 26)
            if (blur.layoutParams?.height != h) {
                blur.layoutParams = FrameLayout.LayoutParams(-1, h, Gravity.BOTTOM)
            }
        }
    }

    private fun showLogin(connecting: Boolean = false) {
        root.removeAllViews()
        scene = null
        stage = null
        bottomFade = null
        bottomDock = null
        dockTabs = null
        selectionBar = null
        searchFilters = null
        searchFiltersKey = null
        searchTopFade = null
        toastHost = null
        toastPill = null
        root.setBackgroundColor(Color.BLACK)
        val landing = loginLanding(this, connecting, loginFailed) {
            if (loginFailed) {
                loginFailed = false
                showLogin()
            }
            login.launch(Intent(this, LoginActivity::class.java))
        }
        loginView = landing
        root.addView(landing, FrameLayout.LayoutParams(-1, -1))
        applySystemInsets()
        ViewCompat.requestApplyInsets(root)
        updateSystemBars()
    }

    private fun applyPendingLink() {
        val uri = pendingLink ?: return
        if (store.profile.value == null || userId == null) return
        pendingLink = null
        openLink(uri)
    }

    private fun openLink(uri: Uri) {
        linkLookup?.cancel()
        if (uri.scheme == "asis" || asisLinks.owns(uri.host)) {
            val link = asisLinks.canonical(uri.toString())
            if (link == null) toast("Не удалось распознать ссылку ASIS")
            else openLink(Uri.parse(link))
            return
        }
        val segments = uri.pathSegments.toMutableList()
        when (uri.scheme) {
            "tune", "yandexmusic", "music-application" -> {
                if (uri.host in setOf("album", "artist", "track", "users", "clip", "multivibe")) {
                    segments.add(0, uri.host.orEmpty())
                } else if (uri.scheme == "tune") {
                    toast("Ссылка Tune не распознана")
                    return
                }
            }
            "https" -> if (uri.host !in setOf("music.yandex.ru", "music.yandex.com", "music.yandex.kz")) {
                toast("Введите ссылку на Яндекс Музыку или Tune")
                return
            }
            else -> {
                toast("Введите ссылку на Яндекс Музыку или Tune")
                return
            }
        }
        val type = segments.firstOrNull()
        val id = segments.getOrNull(1)
        if (type == "video" && uri.getQueryParameter("ids").isNullOrBlank()) {
            push(Screen.CLIPS)
            return
        }
        if (type == "multivibe" && id?.matches(ROOM_ID) == true) {
            action {
                val room = store.online { waveRoom(id) }
                showRoom(room, invite = true)
            }
            return
        }
        val trackId = when {
            type == "track" -> id
            type == "album" && segments.getOrNull(2) == "track" -> segments.getOrNull(3)
            else -> null
        }
        if (trackId?.matches(ID) == true) {
            val release = id?.takeIf { type == "album" && it.matches(ID) }
            val link = LinkedTrack(trackId)
            if (release != null) {
                // Open the exact edition directly, including a cached album when offline.
                push(Screen.DETAILS, Card(Kind.ALBUM, release, "Альбом"), link)
            } else {
                val origin = route
                val owner = userId
                linkLookup = action {
                    val track = resolveLinkedTrack(link)
                    if (owner == userId && origin === route) push(Screen.DETAILS, track.album, link)
                }
            }
            return
        }
        if (type == "playlists" && id != null && id.matches(Regex("[a-fA-F0-9]{8}(-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12}"))) {
            val owner = userId
            action {
                val playlist = store.online { playlistByUuid(id) }
                if (owner == userId) openCard(playlist)
            }
            return
        }
        val card = when (type) {
            "album" -> id?.takeIf { it.matches(ID) }?.let { Card(Kind.ALBUM, it, "Альбом") }
            "artist" -> id?.takeIf { it.matches(ID) }?.let { Card(Kind.ARTIST, it, "Исполнитель") }
            "users" -> if (segments.getOrNull(2) == "playlists") segments.getOrNull(3)?.takeIf { it.matches(ID) }
                ?.let { Card(Kind.PLAYLIST, it, "Плейлист", owner = id) } else null
            "clip" -> id?.takeIf { it.matches(ID) }?.let { Card(Kind.CLIP, it, "Клип") }
            "video" -> selectedClipId(uri.getQueryParameter("ids"), uri.getQueryParameter("activeIndex"))
                ?.let { Card(Kind.CLIP, it, "Клип") }
            else -> null
        }
        if (card == null) toast("Ссылка не распознана") else openCard(card)
    }

    private fun switchTab(next: Tab) {
        hideKeyboard()
        closePlayer()
        if (tab == next) {
            if (stack.isEmpty()) {
                list?.smoothScrollToPosition(0)
                return
            }
            stack.clear()
        } else {
            val destination = paths.getValue(next)
            if (destination.any { it.screen == Screen.SETTINGS }) destination.clear()
        }
        searchDraft = searchField?.text?.toString() ?: searchDraft
        tab = next
        render()
    }

    private fun hasNetwork(): Boolean = getSystemService(android.net.ConnectivityManager::class.java)?.let { cm ->
        cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    } == true

    private fun push(screen: Screen, card: Card? = null, link: LinkedTrack? = null) {
        hideKeyboard()
        closePlayer()
        val trackListScreen = screen == Screen.LIKES ||
            screen == Screen.HISTORY ||
            (screen == Screen.DETAILS && card?.kind != Kind.ARTIST) ||
            screen == Screen.ARTIST_TRACKS ||
            screen == Screen.ARTIST_COLLECTION ||
            screen == Screen.ARTIST_WAVE
        val offlineTrackList = trackListScreen && (store.offline || !hasNetwork())
        stack.addLast(Route(screen, card).apply {
            linkedTrack = link
            downloadedOnly = link == null && offlineTrackList
        })
        render()
    }

    private fun render() {
        saveSearchPosition()
        saveTrackPage()
        val previousScreen = displayedRoute?.screen
        val current = route
        displayedRoute = current
        restorePosition = current.position
        pageHasRows = false
        pageJob?.cancel()
        downloadsDiskJob?.cancel()
        downloadsDiskJob = null
        listHasContent = false
        suggestionJob?.cancel()
        details = null
        reordering = false
        detailMenu = null
        reorderDone = null
        waveHead = null
        shakeGesture.listen(false)
        trackList = null
        trackFilter = current.filter
        trackOrder = current.order
        onlyDownloaded = current.downloadedOnly
        trackChipsJob?.cancel()
        trackChipsJob = null
        trackChips = emptyList()
        trackChipsKey = null
        selectedTrackChip = current.chipId
        filterField = null
        genreSearch = null
        filterBar = null
        filterLauncher = null
        selecting = false
        selectedTracks.clear()
        if (stage == null) selectionBar = null
        else {
            selectionBar?.removeAllViews()
            selectionBar?.visibility = View.GONE
        }
        searchField = null
        searchFilters = null
        searchFiltersKey = null
        searchTopFade = null
        suggestions = null
        toolbarTitle = null
        topAnimation?.cancel()
        topAnimation = null
        libraryTop = null
        detailToolbar = null
        homeHeader = null
        pcShortcut = null
        homeReturn = null
        homeSpinner = null
        homeOutput = null
        detailTone = null
        detailChrome = Color.TRANSPARENT
        statsClearButton = null
        loginView = null
        if (previousScreen == Screen.SETTINGS) {
            lyricsMirrorField?.let { field -> saveLyricsMirror(field, quiet = true) }
            hideKeyboard()
        }
        settingsScroll = null
        settingsBody = null
        themeDimSlider = null
        settingsDirectory = null
        lyricsMirrorField = null
        pendingSettingsRefresh = false
        list?.adapter = null
        refreshLayout = null
        root.setBackgroundColor(ui.palette.background)
        if (stage == null) {
            root.removeAllViews()
            scene = MusicBackdrop(this, store.preferences).also {
                root.addView(it, FrameLayout.LayoutParams(-1, -1))
            }
            stage = FrameLayout(this).also { root.addView(it, FrameLayout.LayoutParams(-1, -1)) }
            val fadeColor = if (ui.palette.light) Color.WHITE else 0xff090909.toInt()
            bottomFade = View(this).apply {
                background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, intArrayOf(fadeColor, ColorUtils.setAlphaComponent(fadeColor, 245), ColorUtils.setAlphaComponent(fadeColor, 191), Color.TRANSPARENT))
                isClickable = false
                isFocusable = false
            }
            bottomDock = ui.column().apply {
                clipChildren = false
                clipToPadding = false
            }.also { dock ->
                root.addView(dock, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
            }
            val selBar = ui.row().apply {
                background = ui.glassSurface(20, panel = true)
                clipToOutline = true
                visibility = View.GONE
            }
            selectionBar = selBar
            bottomDock!!.addView(selBar, ui.full(60).apply { setMargins(ui.dp(10), 0, ui.dp(10), ui.dp(6)) })
            addMini()
            addNavigation()
        } else {
            stage!!.removeAllViews()
        }
        content = ui.column().apply {
            if (current.screen == Screen.HOME) {
                clipChildren = false
                clipToPadding = false
            }
        }
        stage!!.addView(content, FrameLayout.LayoutParams(-1, -1))
        val homeStage: FrameLayout? = if (current.screen == Screen.HOME) {
            FrameLayout(this).apply {
                clipChildren = false
                clipToPadding = false
            }.also { content.addView(it, LinearLayout.LayoutParams(-1, 0, 1f)) }
        } else null
        var searchStage: FrameLayout? = null
        var searchBackdropContainer: FrameLayout? = null
        var searchTopBlur: View? = null
        var searchHeaderView: LinearLayout? = null
        val topBar = if (current.screen == Screen.SEARCH) {
            content.isFocusableInTouchMode = true
            content.requestFocus()
            searchStage = FrameLayout(this).apply {
                clipChildren = false
                clipToPadding = false
            }.also { content.addView(it, LinearLayout.LayoutParams(-1, 0, 1f)) }
            searchBackdropContainer = FrameLayout(this).apply {
                setBackgroundColor(Color.TRANSPARENT)
            }.also {
                searchStage.addView(it, FrameLayout.LayoutParams(-1, -1))
            }
            val fadeColor = ColorUtils.setAlphaComponent(ui.palette.background, if (ui.palette.light) 200 else 220)
            searchTopBlur = View(this).apply {
                background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(fadeColor, ColorUtils.setAlphaComponent(fadeColor, 245), ColorUtils.setAlphaComponent(fadeColor, 191), Color.TRANSPARENT))
                isClickable = false
                isFocusable = false
            }
            searchTopFade = searchTopBlur
            val searchHeader = ui.column().apply {
                clipChildren = false
                clipToPadding = false
                addView(searchBar(), ui.full())
            }
            searchHeaderView = searchHeader
            searchStage.addView(searchHeader, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
            null
        } else {
            toolbar(current).also { bar ->
                if (current.screen in TONE_CHROME_SCREENS) detailToolbar = bar
                if (homeStage == null) content.addView(bar, ui.full(56))
            }
        }
        if (current.screen == Screen.STATIONS) {
            content.isFocusableInTouchMode = true
            content.requestFocus()
            content.addView(genreSearchBar(current), ui.full(48).apply {
                setMargins(ui.dp(16), ui.dp(3), ui.dp(16), ui.dp(8))
            })
        }
        if (current.screen == Screen.SETTINGS) {
            val body = ui.column().apply { setPadding(0, 0, 0, ui.dp(20)) }
            val scroll = ScrollView(this).apply {
                isVerticalScrollBarEnabled = false
                overScrollMode = View.OVER_SCROLL_NEVER
                clipToPadding = false
                isNestedScrollingEnabled = true
                addView(body, FrameLayout.LayoutParams(-1, -2))
            }
            list = null
            adapter = null
            settingsScroll = scroll
            scroll.setOnScrollChangeListener { view, _, _, _, _ -> updateTopButton(view) }
            body.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateTopButton(scroll) }
            settingsBody = body
            content.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
            settingsDirectory = SettingsDirectory(ui, openSettingsGroups, scroll, content,
                getSystemService(InputMethodManager::class.java)).also { it.install(topBar as FrameLayout) }
        } else {
            val pageAdapter = PageAdapter()
            val pageList = (if (current.screen == Screen.DETAILS && current.card?.kind == Kind.PLAYLIST)
                PlaylistTrackList(this, ui) else ListView(this)).apply {
                if (current.screen == Screen.SEARCH) {
                    val searchScrollHeader = ui.column().apply {
                        layoutParams = android.widget.AbsListView.LayoutParams(-1, -2)
                        addView(ui.column().also { suggestions = it }, ui.full())
                        addView(ui.column().also { searchFilters = it }, ui.full())
                    }
                    addHeaderView(searchScrollHeader, null, false)
                }
                adapter = pageAdapter
                divider = null
                selector = android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
                overScrollMode = View.OVER_SCROLL_NEVER
                cacheColorHint = Color.TRANSPARENT
                val topPad = when {
                    current.screen == Screen.HOME -> 0
                    current.screen == Screen.SEARCH -> ui.dp(58)
                    else -> 0
                }
                setPadding(0, topPad, 0, ui.dp(8))
                clipToPadding = false
                if (current.screen == Screen.HOME) {
                    clipChildren = false
                    isVerticalScrollBarEnabled = false
                }
                isNestedScrollingEnabled = true
                run {
                    setOnScrollListener(object : android.widget.AbsListView.OnScrollListener {
                        override fun onScrollStateChanged(view: android.widget.AbsListView, state: Int) {
                            if (current.screen == Screen.SEARCH &&
                                state == android.widget.AbsListView.OnScrollListener.SCROLL_STATE_TOUCH_SCROLL &&
                                searchField?.hasFocus() == true) {
                                hideKeyboard()
                            }
                        }
                        override fun onScroll(view: android.widget.AbsListView, first: Int, visible: Int, total: Int) {
                            if (current.screen == Screen.HOME && view === list) { syncDock(); syncShake() }
                            updateTopButton(view)
                            if (current.screen in HEADER_FADE_SCREENS) {
                                updateHeaderTitle(current, view, first)
                                if (current.screen in TONE_CHROME_SCREENS) updateDetailChrome()
                            }
                        }
                    })
                }
            }
            list = pageList
            adapter = pageAdapter
            val pageContainer: View = if (current.screen in REFRESHABLE_SCREENS) {
                TuneRefreshLayout(
                    ui,
                    pageList,
                    { !reordering && !selecting },
                    onPullOffset = null,
                    moveContent = current.screen !in TONE_CHROME_SCREENS,
                    overlayHeader = homeHeader,
                    onRefresh = ::refreshCurrentPage,
                ).apply {
                    if (current.screen == Screen.HOME) {
                        clipChildren = false
                        clipToPadding = false
                    }
                }.also {
                    refreshLayout = it
                }
            } else {
                pageList
            }
            if (homeStage != null) {
                homeStage.addView(pageContainer, FrameLayout.LayoutParams(-1, -1))
                topBar?.let { homeStage.addView(it, FrameLayout.LayoutParams(-1, -2, Gravity.TOP)) }
            } else if (searchBackdropContainer != null) {
                searchBackdropContainer.addView(pageContainer, FrameLayout.LayoutParams(-1, -1))
                searchTopBlur?.let { blur ->
                    searchBackdropContainer.addView(blur, FrameLayout.LayoutParams(-1, ui.dp(72), Gravity.TOP))
                }
                updateSearchFilters()
                updateSuggestions(searchText)
                searchHeaderView?.addOnLayoutChangeListener { header, _, _, _, _, _, _, _, _ ->
                    val headerH = header.height
                    if (headerH <= 0) return@addOnLayoutChangeListener
                    searchTopFade?.let { fade ->
                        val fadeH = headerH + ui.dp(14)
                        if (fade.layoutParams?.height != fadeH) {
                            fade.layoutParams = FrameLayout.LayoutParams(-1, fadeH, Gravity.TOP)
                        }
                    }
                    val oldPad = pageList.paddingTop
                    if (oldPad != headerH) {
                        val wasAtTop = pageList.childCount == 0 ||
                            (pageList.firstVisiblePosition == 0 && (pageList.getChildAt(0)?.top ?: oldPad) >= oldPad - ui.dp(2))
                        pageList.setPadding(pageList.paddingLeft, headerH, pageList.paddingRight, pageList.paddingBottom)
                        if (wasAtTop) pageList.setSelectionFromTop(0, 0)
                    }
                }
            } else {
                content.addView(pageContainer, LinearLayout.LayoutParams(-1, 0, 1f))
            }
        }
        if (current.filterVisible) showTrackFilter(focus = false)
        bottomFade?.let { blur ->
            stage!!.addView(blur, FrameLayout.LayoutParams(-1, ui.dp(150), Gravity.BOTTOM))
        }
        libraryTop = ui.glassCircleIcon(Symbol.ARROW_UP, "Наверх", TOP_BUTTON_DP, 21, click = ::returnToTop).apply {
            visibility = View.INVISIBLE
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> settingsScroll?.let(::updateTopButton) }
            stage!!.addView(this, FrameLayout.LayoutParams(ui.dp(TOP_BUTTON_DP),ui.dp(TOP_BUTTON_DP),Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
            post { (list ?: settingsScroll)?.let(::updateTopButton) }
        }
        dockTabs?.let { nav ->
            if (nav.selectedIndex != tab.ordinal) nav.setSelectedQuietly(tab.ordinal)
        }
        bottomDock?.bringToFront()
        playerPanel?.view?.bringToFront()
        closingPlayer?.bringToFront()
        videoPanel?.view?.bringToFront()
        applySystemInsets()
        if (systemInsets == Insets.NONE) ViewCompat.requestApplyInsets(root)
        updatePlaying()
        updateSystemBars()
        if (current.screen == Screen.HOME) updateWaveContent()
        load(current)
        reattachToast()
    }

    private fun toolbar(current: Route): View = if (current.screen == Screen.SETTINGS) {
        FrameLayout(this).apply {
            addView(ui.line(current.screen.label, 17, bold = true), FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
            addView(ui.glassCircleIcon(Symbol.BACK, "Назад", sizeDp = 40, iconDp = 18) { onBackPressedDispatcher.onBackPressed() },
                FrameLayout.LayoutParams(ui.dp(40), ui.dp(40), Gravity.START or Gravity.CENTER_VERTICAL).apply { marginStart = ui.dp(10) })
        }
    } else ui.row().apply {
        if (current.screen == Screen.HOME) {
            homeHeader = this
            setPadding(ui.dp(8), systemInsets.top, ui.dp(8), 0)
            if (AsisThemes.selected(store.preferences) == AsisThemes.STANDARD) {
                setBackgroundColor(ui.palette.background)
            } else {
                // At rest this is transparent. Scrolling adds contrast behind the
                // toolbar without cutting a solid strip out of the illustration.
                background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                    intArrayOf(0xe7090912.toInt(), 0xee090912.toInt(), 0xf4090912.toInt(),
                        0xf6090912.toInt(), 0xf6090912.toInt(), 0xec090912.toInt(), 0x00090912))
            }
            background.alpha = 0
            val cell = if (resources.configuration.screenWidthDp < 360) 37 else 41
            fun action(icon: Symbol, label: String, run: () -> Unit): IconView =
                ui.glassCircleIcon(icon, label, cell, 20, click = run).apply {
                    background = ui.touch()
                    addView(this, LinearLayout.LayoutParams(ui.dp(cell), ui.dp(48)))
                }
            addView(object : android.widget.ImageView(context), AppAccents.Listener {
                override fun paletteChanged() {
                    imageTintList = android.content.res.ColorStateList.valueOf(ui.palette.accentText)
                }
            }.apply {
                setImageResource(R.drawable.asis_wordmark)
                AppAccents.observe(this)
                paletteChanged()
                contentDescription = "ASIS"
                setOnLongClickListener { toast("ASIS made by texnic customs"); true }
                scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                setPadding(ui.dp(4), 0, ui.dp(4), 0)
            }, LinearLayout.LayoutParams(ui.dp(cell), ui.dp(34)))
            // Use the reserved space beside the logo, keeping the heading centred on a closed Fold.
            pcShortcut = action(Symbol.OUTPUT, "Пульт компьютера") { pcRemotePanel() }.apply {
                tint = ui.palette.accentText
                val link = store.pcRemote.state.value
                visibility = if (link.connected || link.connecting) View.VISIBLE else View.INVISIBLE
            }
            val heading = ui.line(HOME_IDLE_TITLE, 23, ui.palette.text, true).apply {
                // A Bluetooth input can move focus here without a user tap.
                setDefaultFocusHighlightEnabled(false)
                gravity = Gravity.CENTER
                typeface = ui.display
                letterSpacing = -.018f
                hyphenationFrequency = android.text.Layout.HYPHENATION_FREQUENCY_NONE
                setAutoSizeTextTypeUniformWithConfiguration(10, 25, 1, android.util.TypedValue.COMPLEX_UNIT_DIP)
                pressFeedback(.97f)
                isFocusable = true
                setOnClickListener {
                    if (!trending && controlsPc) {
                        startWave(listOf(MY_WAVE), HOME_LABEL)
                        return@setOnClickListener
                    }
                    if (isActivated) {
                        waveSettings()
                        return@setOnClickListener
                    }
                    if (trending) {
                        trending = false
                        showHome()
                        updateWaveContent()
                    }
                    list?.setSelection(0)
                }
            }
            val back = ui.glassCircleIcon(Symbol.CLOSE, "Вернуться к Моей волне", 38, 15, ui.palette.accentText) {
                returnToWave()
            }.apply {
                background = android.graphics.drawable.InsetDrawable(ui.touch(AppAccents.tint(0x20), 13), ui.dp(5))
                visibility = View.GONE
            }
            homeReturn = back
            val spinner = ProgressBar(this@MainActivity, null, android.R.attr.progressBarStyleSmall).apply {
                indeterminateTintList = android.content.res.ColorStateList.valueOf(ui.palette.accentText)
                visibility = View.GONE
            }
            homeSpinner = spinner
            val output = if (BuildConfig.IS_WATCH) null else PlayerOutputLabel(this@MainActivity, ui)
            homeOutput = output
            output?.update(displayedPc)
            heading.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            toolbarTitle = heading
            // A centered label and a fixed action follow its real width, even on a narrow cover screen.
            addView(object : FrameLayout(this@MainActivity) {
                init {
                    addView(heading, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
                    addView(back, FrameLayout.LayoutParams(ui.dp(36), ui.dp(36), Gravity.END or Gravity.CENTER_VERTICAL))
                    addView(spinner, FrameLayout.LayoutParams(ui.dp(18), ui.dp(18), Gravity.END or Gravity.CENTER_VERTICAL))
                    output?.let {
                        // Center the Bluetooth drawable and device name as a single unit.
                        addView(it.line, FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT, ui.dp(19), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                        ))
                    }
                }
                override fun onMeasure(w: Int, h: Int) {
                    val inset = if (back.visibility == VISIBLE) ui.dp(36) else if (spinner.visibility == VISIBLE) ui.dp(20) else 0
                    val lp = heading.layoutParams as FrameLayout.LayoutParams
                    lp.width = if (heading.isActivated) minOf(MeasureSpec.getSize(w), ui.dp(184)) else -1
                    lp.leftMargin = inset
                    lp.rightMargin = inset
                    val device = output?.line?.takeIf { it.visibility == VISIBLE }
                    lp.bottomMargin = device?.let {
                        val row = it.layoutParams as FrameLayout.LayoutParams
                        row.leftMargin = inset
                        row.rightMargin = inset
                        row.height = maxOf(it.lineHeight, it.compoundDrawables[0]?.bounds?.height() ?: 0)
                            .coerceAtMost(MeasureSpec.getSize(h) / 2)
                        row.height
                    } ?: 0
                    super.onMeasure(w, h)
                }

                private val ink = android.graphics.Rect()
                override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
                    super.onLayout(changed,l,t,r,b)
                    val lines = heading.layout ?: return
                    if (lines.lineCount == 0) return
                    val device = output?.line?.takeIf { it.visibility == VISIBLE }
                    val span = (0 until lines.lineCount).maxOfOrNull { lines.getLineWidth(it) } ?: 0f
                    // Align the visible text, allowing for the display font's asymmetric leading.
                    val text = heading.text.toString()
                    heading.paint.getTextBounds(text, 0, text.length, ink)
                    val first = heading.baseline + ink.top
                    val last = heading.baseline + ink.bottom +
                        lines.getLineBaseline(lines.lineCount - 1) - lines.getLineBaseline(0)
                    val group = last - first + (device?.let { it.height + ui.dp(2) } ?: 0)
                    val dy = (height - group) / 2 - first
                    heading.offsetTopAndBottom(dy - heading.top)
                    device?.offsetTopAndBottom(last + dy + ui.dp(2) - device.top)
                    val action = when {
                        back.visibility == VISIBLE -> back
                        spinner.visibility == VISIBLE -> spinner
                        else -> return
                    }
                    val x = ((width + span) * .5f).toInt() + ui.dp(4)
                    action.offsetLeftAndRight(x.coerceAtMost(width - action.width) - action.left)
                    action.offsetTopAndBottom((first + last - action.height) / 2 + dy - action.top)
                }
            }, LinearLayout.LayoutParams(0,ui.dp(HOME_HEADING_DP),1f))
            syncHomeTitle()
            action(Symbol.SETTINGS, "Настроить Мою волну") { waveSettings() }.apply {
                tint = ui.palette.accentText
            }
            action(Symbol.ACCOUNT, "Настройки и аккаунт") { push(Screen.SETTINGS) }
        } else if (stack.isNotEmpty()) {
            addView(ui.glassCircleIcon(Symbol.BACK, "Назад", sizeDp = 40, iconDp = 18) { onBackPressedDispatcher.onBackPressed() }.apply {
                layoutParams = LinearLayout.LayoutParams(ui.dp(40), ui.dp(40)).apply {
                    marginStart = ui.dp(10)
                    marginEnd = ui.dp(8)
                }
            })
        } else {
            setPadding(ui.dp(16), 0, 0, 0)
        }
        val title = when (current.screen) {
            Screen.DETAILS, Screen.HOME -> ""
            Screen.SHELF -> current.shelf?.title.orEmpty()
            Screen.ARTIST_TRACKS -> current.card?.title.orEmpty().ifBlank { current.screen.label }
            else -> current.screen.label
        }
        if (current.screen != Screen.HOME) addView(ui.line(title, if (stack.isEmpty()) 28 else 18, bold = true).also {
            if (current.screen in HEADER_FADE_SCREENS) {
                it.alpha = 0f
                it.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            toolbarTitle = it
        }, ui.weight())
        when (current.screen) {
            Screen.HOME -> Unit
            Screen.LIBRARY -> {
                addView(ui.glassCircleIcon(Symbol.GEAR, "Настройки", sizeDp = if (carMode) 52 else 40, iconDp = if (carMode) 25 else 19) { push(Screen.SETTINGS) }.apply {
                    val size = ui.dp(if (carMode) 52 else 40)
                    layoutParams = LinearLayout.LayoutParams(size, size).apply { marginEnd = ui.dp(if (carMode) 28 else 10) }
                })
            }
            Screen.CONCERTS -> addView(ui.button(concertCityLabel(), click = ::chooseCity).apply {
                id = CONCERT_CITY_BUTTON
                maxWidth = ui.dp(148)
                minHeight = ui.dp(38)
                setPadding(ui.dp(14), ui.dp(6), ui.dp(14), ui.dp(6))
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setTextColor(ui.palette.accentText)
                tooltipText = "Выбрать город"
            }, LinearLayout.LayoutParams(-2, ui.dp(38)).apply { marginEnd = ui.dp(10) })
            Screen.ALBUMS, Screen.ARTISTS, Screen.PODCASTS, Screen.BOOKS -> {
                addView(ui.glassCircleIcon(Symbol.SORT, "Сортировка", sizeDp = 40, iconDp = 18) {
                    val choices = if (current.screen == Screen.ARTISTS) listOf("Недавние", "По названию") else listOf("Недавние", "По названию", "По исполнителю")
                    val selected = store.preferences.getInt("collectionOrder:${current.screen.name}", 0).takeIf { it in choices.indices } ?: 0
                    choose("Сортировка", choices, selected) { order ->
                        store.preferences.edit().putInt("collectionOrder:${current.screen.name}", order).apply()
                        collection(current.screen)
                    }
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(ui.dp(40), ui.dp(40)).apply { marginEnd = ui.dp(10) }
                })
            }
            Screen.DETAILS -> {
                current.card?.takeIf { it.kind == Kind.ALBUM || it.kind == Kind.PLAYLIST && it.owner != userId }?.let { card ->
                    val liked = card.key in store.savedCards.value
                    val like = ui.glassCircleIcon(if (liked) Symbol.HEART_FILLED else Symbol.HEART, "В коллекцию", sizeDp = 40, iconDp = 19) { action {
                        val selected = store.save(details?.card?.takeIf { it.key == card.key } ?: card)
                        val icon = findViewById<IconView>(FAVORITE)
                        if (icon != null && route.card?.key == card.key) updateCardLike(icon, selected)
                    } }.apply {
                        id = FAVORITE
                        layoutParams = LinearLayout.LayoutParams(ui.dp(40), ui.dp(40)).apply { marginEnd = ui.dp(6) }
                    }
                    updateCardLike(like, liked)
                    addView(like)
                }
                if (current.card?.kind != Kind.ARTIST) addView(trackSearchButton())
                addView(menuButton { anchor -> details?.let { pageMenu(it, anchor) } ?: toast("Дождитесь загрузки") }
                    .apply {
                        layoutParams = LinearLayout.LayoutParams(ui.dp(40), ui.dp(40)).apply { marginEnd = ui.dp(10) }
                    }.also { detailMenu = it })
                if (current.card?.let { it.kind == Kind.PLAYLIST && it.owner == userId } == true) {
                    addView(ui.button("Готово") { setReordering(false) }.apply {
                        visibility = View.GONE
                        textSize = 15f
                        minHeight = ui.dp(40)
                        setPadding(ui.dp(14), 0, ui.dp(14), 0)
                        background = ui.glassTouch(20)
                        reorderDone = this
                    }, LinearLayout.LayoutParams(-2, ui.dp(40)).apply { marginEnd = ui.dp(10) })
                }
            }
            Screen.PERSONAL, Screen.LIKES, Screen.DISLIKES, Screen.DOWNLOADS, Screen.HISTORY, Screen.ARTIST_TRACKS, Screen.ARTIST_COLLECTION, Screen.ARTIST_WAVE -> {
                addView(trackSearchButton())
                addView(menuButton { anchor -> trackListMenu(anchor = anchor) }.apply {
                    layoutParams = LinearLayout.LayoutParams(ui.dp(40), ui.dp(40)).apply { marginEnd = ui.dp(10) }
                })
            }
            Screen.STATS -> addView(ui.glassCircleIcon(Symbol.TRASH, "Очистить статистику", sizeDp = 40, iconDp = 18) {
                confirm("Очистить статистику?", "Очистить", "Она хранится только на этом устройстве, вернуть её не получится.") {
                    action { userId?.let { store.listening.clear(it) }; stats() }
                }
            }.apply {
                isEnabled = false
                alpha = .38f
                layoutParams = LinearLayout.LayoutParams(ui.dp(40), ui.dp(40)).apply { marginEnd = ui.dp(10) }
                statsClearButton = this
            })
            else -> Unit
        }
    }

    private fun menuButton(open: (View) -> Unit) = ui.glassCircleIcon(Symbol.MORE, "Ещё", sizeDp = 40, iconDp = 19) {}.apply {
        setOnClickListener { open(it) }
    }

    private fun updateCardLike(button: IconView, liked: Boolean) {
        setIcon(button, if (liked) Symbol.HEART_FILLED else Symbol.HEART,
            if (liked) "Убрать из коллекции" else "В коллекцию", if (liked) ui.palette.accent else ui.palette.text)
    }

    private var coverMotion: ValueAnimator? = null
    private var coverTarget: AppAccents.Option? = null
    private var coverStrength = 0f
    private var lastCoverSample: Int? = null
    private var lastCoverBase: AppAccents.Option? = null

    private fun applyCoverColor(average: Int?) {
        val enabled = store.preferences.getBoolean(CoverSwatch.PREFERENCE, false)
        val base = AppAccents.base
        // The pager also publishes on play/pause and likes. Only convert a
        // new swatch, and commit its final colour before inflating settings.
        val sample = if (enabled) average else null
        val settingsOpen = route.screen == Screen.SETTINGS
        if (settingsOpen && coverMotion?.isRunning == true) coverMotion?.end()
        val target = if (lastCoverBase == base && lastCoverSample == sample) {
            coverTarget ?: base
        } else if (sample != null) {
            base.copy(color = CoverSwatch.accent(sample, false), paper = CoverSwatch.accent(sample, true),
                fill = CoverSwatch.fill(sample))
        } else base
        lastCoverBase = base
        lastCoverSample = sample
        if (target == coverTarget && (target == AppAccents.current || coverMotion?.isRunning == true)) return
        coverTarget = target
        coverMotion?.cancel()
        val start = AppAccents.current
        val strength = coverStrength
        fun paint(t: Float) {
            AppAccents.show(if (t >= 1f) target else target.copy(
                color = ColorUtils.blendARGB(start.color, target.color, t),
                paper = ColorUtils.blendARGB(start.paper, target.paper, t),
                fill = ColorUtils.blendARGB(start.fill, target.fill, t)))
            coverStrength = strength * (1f - t) + if (target == base) 0f else t
            root.setBackgroundColor(ColorUtils.blendARGB(ui.palette.background, ui.palette.accentText, coverStrength * .09f))
            dockTabs?.apply {
                selectedTintColor = ui.palette.accentText
                setSelectedQuietly(selectedIndex)
            }
            miniPager.retint()
            waveHead?.retint()
            if (t >= 1f) {
                homeSpinner?.indeterminateTintList = android.content.res.ColorStateList.valueOf(ui.palette.accentText)
                toolbarTitle?.takeIf { homeHeader != null && it.isActivated && store.waveTitleOutline }
                    ?.background = ui.waveTitleButton(5)
            }
            playerPanel?.retintCoverControls(t >= 1f)
        }
        if (start == target && strength == 0f && target == base) return
        if (settingsOpen || !enabled || !playbackMotion.enabled || !root.isShown || start == target) paint(1f)
        else coverMotion = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 220L
            addUpdateListener { paint(it.animatedValue as Float) }
            start()
        }
    }

    private fun addMini() {
        val miniUi = TuneUi(this, TuneColors(false))
        miniPager = MiniTrackPager(miniUi, openPlayer = ::openDisplayedPlayer, previous = { skipDisplayed(false) }, next = { skipDisplayed(true) },
            like = { displayedAction("like") { currentTrack()?.let { rate(it) } } },
            toggle = { displayedAction(if (displayedPc?.playing == true) "pause" else "play", ::toggle) }).apply { visibility = View.GONE }
        val attachedPager = miniPager
        miniPager.onSlide = { fraction, track ->
            if (miniPager === attachedPager) waveHead?.slide(fraction, track)
        }
        if (!BuildConfig.IS_WATCH) miniPager.onAccent = { color ->
            if (miniPager === attachedPager && !isDestroyed) applyCoverColor(color)
        }
        mini = miniPager
        bottomDock!!.addView(miniPager, miniUi.full(if (carMode) 66 else 58).apply { bottomMargin = miniUi.dp(8) })
    }

    private fun addNavigation() {
        val tabBar = DockTabs(this, ui).apply {
            selectedTintColor = ui.palette.accentText
            setTabs(Tab.entries.map { it.label to it.symbol })
            setSelectedQuietly(tab.ordinal)
            onTabSelected = { idx ->
                Tab.entries.getOrNull(idx)?.let(::switchTab)
            }
            onTabReselected = { idx ->
                Tab.entries.getOrNull(idx)?.let(::switchTab)
            }
        }
        dockTabs = tabBar
        navigation = tabBar
        bottomDock!!.addView(tabBar, LinearLayout.LayoutParams(-1, ui.dp(navHeight)).apply {
            setMargins(0, 0, 0, 0)
        })
    }

    private fun searchBar(): View = ui.row().apply {
        setPadding(ui.dp(16), ui.dp(6), ui.dp(16), ui.dp(6))
        val field = EditText(this@MainActivity).apply {
            hint = searchHint(this)
            addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
                if (right - left != oldRight - oldLeft) {
                    val fitted = searchHint(this)
                    if (hint?.toString() != fitted) hint = fitted
                }
            }
            setText(searchDraft)
            setSingleLine()
            setTextColor(ui.palette.text)
            setHintTextColor(ui.palette.muted)
            textSize = 17f
            setPadding(0, 0, ui.dp(4), 0)
            background = null
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setOnEditorActionListener { _, id, event ->
                if (id == EditorInfo.IME_ACTION_SEARCH || event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN) {
                    submitSearch(text.toString())
                    true
                } else false
            }
        }
        val clear = ui.icon(Symbol.CLOSE, "Очистить") { field.text.clear() }.apply { iconSize = 16 }
        val cancel = ui.line("Отмена", 15, bold = true).apply {
            gravity = Gravity.CENTER
            setPadding(ui.dp(14), 0, ui.dp(14), 0)
            background = ui.glassTouch(20)
            pressFeedback(.95f)
            isFocusable = true
            setOnClickListener {
                field.text.clear()
                searchType(0)
                hideKeyboard()
            }
        }
        fun syncActions() {
            clear.visibility = if (field.text.isNotEmpty()) View.VISIBLE else View.GONE
            cancel.visibility = if (field.hasFocus() || field.text.isNotEmpty()) View.VISIBLE else View.GONE
        }
        field.setOnFocusChangeListener { _, _ -> syncActions() }
        field.doAfterTextChanged { editable ->
            syncActions()
            val value = editable.toString()
            val query = value.trim()
            val link = asisLinks.extract(query) ?: SHARED_LINK.find(query)?.value ?: TUNE_LINK.find(query)?.value
            if (link != null) {
                searchDraft = ""
                searchText = ""
                searchHints = null
                field.text.clear()
                hideKeyboard()
                openLink(Uri.parse(link))
                return@doAfterTextChanged
            }
            searchDraft = value
            if (query == searchText) return@doAfterTextChanged
            searchText = query
            searchPages.clear()
            loadSearch(debounce = true)
            updateSuggestions(query)
        }
        searchField = field
        val inputRow = ui.row().apply {
            background = ui.shape(ui.palette.lifted, 7)
            addView(IconView(this@MainActivity, Symbol.SEARCH, ui.palette.muted).apply { iconSize = 17 },
                LinearLayout.LayoutParams(ui.dp(42), ui.dp(42)))
            addView(field, LinearLayout.LayoutParams(0, -1, 1f))
            addView(clear, LinearLayout.LayoutParams(ui.dp(36), -1))
        }
        addView(inputRow, LinearLayout.LayoutParams(0, ui.dp(46), 1f))
        addView(cancel, LinearLayout.LayoutParams(-2, ui.dp(42)).apply { marginStart = ui.dp(10) })
        syncActions()
    }

    private fun searchHint(field: EditText): String {
        val lyrics = FILTERS[searchFilter].second == "lyrics"
        val full = if (lyrics) "Строка из песни" else "Трек, альбом, исполнитель"
        val available = field.width - field.compoundPaddingLeft - field.compoundPaddingRight - ui.dp(3)
        if (field.width == 0 || field.paint.measureText(full) <= available) return full
        val short = if (lyrics) "По тексту" else "Трек, артист"
        return if (field.paint.measureText(short) <= available) short else "Поиск"
    }

    private fun submitSearch(value: String) {
        searchDraft = value
        val changed = searchText != value.trim()
        searchText = value.trim()
        searchField?.let { field ->
            if (field.text.toString() != value) field.setText(value)
            field.setSelection(value.length)
        }
        hideKeyboard()
        if (searchText.isNotEmpty()) {
            val recent = listOf(searchText) + recentSearches().filterNot { it.equals(searchText, ignoreCase = true) }
            store.preferences.edit().putString(recentSearchKey, JSONArray(recent.take(10)).toString()).apply()
        }
        if (changed) searchPages.clear()
        loadSearch(refreshFirstPage = !changed && searchPages[searchFilter]?.number == 0)
        updateSuggestions(searchText)
    }

    // Older versions saved a shared list. Do not assign those queries to another profile.
    private val recentSearchKey get() = "recentSearches:" + digest(userId ?: "guest")

    private fun recentSearches() = optional {
        JSONArray(store.preferences.getString(recentSearchKey, "[]")).items().mapNotNull(Any?::asId)
    }.orEmpty()

    private fun updateSuggestions(query: String) {
        suggestionJob?.cancel()
        val rail = suggestions ?: return
        rail.removeAllViews()
        if (query.length < 2 || store.offline || "://" in query || FILTERS[searchFilter].second == "lyrics") return
        fun show(hints: List<String>) {
            if (hints.isNotEmpty()) rail.addView(horizontal(hints.map { hint ->
                ui.row().apply {
                    gravity = Gravity.CENTER
                    setPadding(ui.dp(12), 0, ui.dp(12), 0)
                    background = ui.glassTouch(17)
                    pressFeedback(.95f)
                    isFocusable = true
                    addView(IconView(this@MainActivity, Symbol.SEARCH, ColorUtils.setAlphaComponent(ui.palette.text, 217)).apply { iconSize = 12 },
                        LinearLayout.LayoutParams(ui.dp(13), ui.dp(13)).apply { marginEnd = ui.dp(6) })
                    addView(ui.line(hint, 14, ColorUtils.setAlphaComponent(ui.palette.text, 217), bold = true))
                    setOnClickListener { submitSearch(hint) }
                }.apply { layoutParams = LinearLayout.LayoutParams(-2, ui.dp(34)) }
            }))
        }
        searchHints?.takeIf { it.first == query }?.let { (_, hints) ->
            show(hints)
            return
        }
        suggestionJob = lifecycleScope.launch {
            delay(220)
            val hints = optional { store.online { suggest(query) } }
                ?.filterNot { it.equals(query, ignoreCase = true) }?.distinct()?.take(8) ?: return@launch
            searchHints = query to hints
            show(hints)
        }
    }

    private fun saveSearchPosition() {
        if (searchField == null) return
        val state = searchPages[searchFilter] ?: return
        val page = list ?: return
        state.firstVisible = page.firstVisiblePosition
        state.top = (page.getChildAt(0)?.top ?: page.paddingTop) - page.paddingTop
    }

    private fun updateSearchFilters() {
        val host = searchFilters ?: return
        val key = searchText.isEmpty() to searchFilter
        if (searchFiltersKey == key && host.childCount > 0) return
        searchFiltersKey = key
        host.removeAllViews()
        if (searchText.isEmpty()) {
            val byLyrics = FILTERS[searchFilter].second == "lyrics"
            host.addView(horizontal(listOf(ui.chip("По тексту", active = byLyrics) {
                searchType(if (byLyrics) 0 else FILTERS.lastIndex)
            })), ui.full())
        } else {
            val selected = searchFilter
            val filters = FILTERS.mapIndexed { index, (label, _) ->
                ui.chip(label, active = index == searchFilter) { searchType(index) }
            }
            host.addView(horizontal(filters).apply {
                addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                    val chip = filters[selected]
                    if (chip.right > scrollX + width || chip.left < scrollX) {
                        scrollTo(chip.left - ui.dp(16), 0)
                    }
                }
            }, ui.full())
        }
    }

    private fun loadSearch(append: Boolean = false, debounce: Boolean = false, refreshFirstPage: Boolean = false) {
        pageJob?.cancel()
        val query = searchText
        updateSearchFilters()
        if (query.isEmpty()) {
            fun showDiscovery() = rows(buildList {
                val recent = recentSearches()
                if (recent.isNotEmpty()) {
                    add(section("Вы искали", "Очистить") {
                        store.preferences.edit().remove(recentSearchKey).apply()
                        loadSearch()
                    })
                    add(Row.Layout {
                        horizontal(recent.map { item ->
                            ui.row().apply {
                                gravity = Gravity.CENTER
                                setPadding(ui.dp(13), 0, ui.dp(6), 0)
                                background = ui.glassTouch(18)
                                pressFeedback(.95f)
                                isFocusable = true
                                addView(ui.line(item, 14, ui.palette.text, bold = true).apply {
                                    maxWidth = ui.dp(200)
                                })
                                addView(ui.icon(Symbol.CLOSE, "Удалить запрос «$item»", ui.palette.muted) {
                                    val updated = recentSearches().filterNot { it.equals(item, ignoreCase = true) }
                                    store.preferences.edit().putString(recentSearchKey, JSONArray(updated).toString()).apply()
                                    loadSearch()
                                }.apply {
                                    iconSize = 11
                                    background = null
                                }, LinearLayout.LayoutParams(ui.dp(28), ui.dp(34)).apply { marginStart = ui.dp(2) })
                                setOnClickListener { submitSearch(item) }
                            }.apply { layoutParams = LinearLayout.LayoutParams(-2, ui.dp(36)) }
                        })
                    })
                }
                discovery.forEach { shelf ->
                    add(heading(shelf.title))
                    addAll(waveGridRows(shelf.cards))
                }
                val picks = home?.personal.orEmpty().flatMap { it.cards }.filter { it.kind == Kind.PLAYLIST }.distinctBy { it.key }.take(12)
                if (picks.isNotEmpty()) addAll(shelfRows(listOf(Shelf("Подборки", picks))))
                else if (recent.isEmpty() && discovery.isEmpty()) add(Row.Layout { emptySearch() })
            })
            showDiscovery()
            if ((discovery.isEmpty() || home == null) && userId != null) pageJob = action(onError = {}) {
                if (home == null) {
                    home = store.cachedHome()
                    showDiscovery()
                    if (!store.offline) {
                        val loaded = store.home()
                        if (loaded.hasContent) home = loaded
                    }
                }
                if (discovery.isEmpty() && !store.offline) {
                    discovery = store.online { stations() }.filter { it.title == "Жанры" }
                }
                showDiscovery()
            }
            return
        }
        val type = FILTERS[searchFilter].second
        val filter = searchFilter
        val previous = searchPages[filter]
        if (append && (previous?.results?.hasMore != true || store.offline)) return
        val page = if (append) requireNotNull(previous).number + 1 else 0
        if (!append && previous != null && !refreshFirstPage) {
            searchRows(pagination = if (previous.retry) SearchPagination.RETRY else SearchPagination.MORE)
            list?.setSelectionFromTop(previous.firstVisible, previous.top)
            return
        }
        var visibleResults = previous != null
        when {
            append -> searchRows(keepScroll = true, pagination = SearchPagination.LOADING)
            visibleResults -> searchRows(keepScroll = true)
        }
        pageJob = action(onError = { error ->
            when {
                append -> {
                    previous?.retry = true
                    toast(error)
                    searchRows(keepScroll = true, pagination = SearchPagination.RETRY)
                }
                visibleResults -> if (!store.offline) toast(error)
                else -> rows(listOf(Row.Layout {
                    ui.pagePlaceholder(Symbol.WIFI_OFF, "Не удалось выполнить поиск", error) { loadSearch() }
                }))
            }
        }) {
            val uri = Uri.parse(query)
            if (uri.scheme in setOf("https", "asis", "tune", "music-application", "yandexmusic") && !append) {
                rows(listOf(shortcut(Symbol.LINK, query) { openLink(uri) }))
                return@action
            }
            if (!append && previous == null) {
                val cached = if (type == "lyrics") null else store.cachedSearch(query, type)
                if (cached != null) {
                    val hasMore = cached.hasMore ?: (cached.tracks.size + cached.cards.size >= 25)
                    searchPages[filter] = SearchPage(cached.copy(hasMore = hasMore), 0)
                    searchRows()
                    visibleResults = true
                } else rows(listOf(Row.Layout { ui.loadingRows(8) }))
                if (store.offline && cached != null) return@action
            }
            if (debounce) delay(300)
            val found = if (type == "lyrics") {
                val player = controller
                val queue = if (player == null) emptyList() else (0 until minOf(player.mediaItemCount, 500)).mapNotNull { QueueItems.track(player.getMediaItemAt(it)) }
                val local = if (page == 0) store.localLyricsSearch(query, queue) else emptyList()
                val external = if (page == 0 && !store.offline) optional { store.lyricsMatches(query) }.orEmpty() else emptyList()
                val highlights = local + external
                val remote = if (store.offline) null else try {
                    store.online { search(query, "track", page) }
                } catch (error: java.io.IOException) {
                    if (highlights.isEmpty()) throw error
                    null
                }
                SearchResults((highlights + remote?.tracks.orEmpty()).distinctBy { it.id }, emptyList(),
                    hasMore = remote?.let { it.hasMore ?: (it.tracks.size >= 25) } ?: false)
            } else store.searchPage(query, type, page)
            val more = found.hasMore ?: (found.tracks.size + found.cards.size >= 25)
            val base = previous?.results
            val result = if (append && base != null) SearchResults(
                (base.tracks + found.tracks).distinctBy { it.id },
                (base.cards + found.cards).distinctBy { it.key },
                base.best, more
            ) else found.copy(hasMore = more)
            searchPages[filter] = SearchPage(result, page)
            searchRows(keepScroll = visibleResults)
        }
    }

    private fun searchType(index: Int) {
        if (index == searchFilter) return
        saveSearchPosition()
        searchFilter = index
        searchField?.let { it.hint = searchHint(it) }
        loadSearch()
        updateSuggestions(searchText)
    }

    private fun emptySearch() = ui.pagePlaceholder(Symbol.SEARCH, "Найдётся всё", "Треки, альбомы, исполнители и плейлисты")

    private fun searchRows(keepScroll: Boolean = false, pagination: SearchPagination = SearchPagination.MORE) {
        val searchResult = searchPages[searchFilter]?.results ?: return
        val all = searchFilter == 0
        val podcastFilter = searchFilter == PODCAST_FILTER
        val songs = searchResult.songs
        val episodes = searchResult.episodes
        val podcasts = searchResult.podcasts
        val searchContext = PlayContext("search", searchText, "Поиск")
        val podcastContext = PlayContext("search", searchText, "Подкасты")
        rows(buildList {
            if (all || searchFilter == 1) {
                val query = searchText.trim()
                if (query.isNotEmpty() && PersonalSongs.search(listOf(PersonalSongs.now), query).isNotEmpty() &&
                    !store.personal.hasBundled(PersonalSongs.NOW) && songs.none { it.title.equals("СЕЙЧАС", true) && it.artistText.contains("NEWLIGHTCHILD",true) }) {
                    add(shortcut(Symbol.LINK, "NEWLIGHTCHILD · СЕЙЧАС", "IN MY DNA · 1:39 · Открыть на YouTube") {
                        browser("https://www.youtube.com/watch?v=2J1ZVI2vwi0")
                    })
                }
                if (query.isNotEmpty()) add(shortcut(Symbol.SEARCH, "Искать в SoundCloud", query) {
                    browser("https://soundcloud.com/search/sounds?q=" + android.net.Uri.encode(query))
                })
            }
            if (all) searchResult.best?.let { best ->
                add(heading("Лучший результат"))
                val podcast = (best as? SearchBest.Song)?.track?.isPodcastEpisode == true
                add(Row.Layout { bestResult(best, if (podcast) episodes else songs, if (podcast) podcastContext else searchContext) })
            }
            if ((all || searchFilter == 1 || FILTERS[searchFilter].second == "lyrics") && songs.isNotEmpty()) {
                if (all) add(if (songs.size > 5 || searchResult.hasMore == true) section("Треки", "Все") { searchType(1) } else heading("Треки"))
                val tracks = trackRows(songs, searchContext)
                addAll(if (all) tracks.take(5) else tracks)
            }
            listOf(Kind.ARTIST, Kind.ALBUM, Kind.PLAYLIST).forEachIndexed { index, kind ->
                if (!all && searchFilter != index + 2) return@forEachIndexed
                val group = searchResult.cards.filter { it.kind == kind && !it.isPodcast }
                if (group.isNotEmpty()) {
                    val label = when (kind) {
                        Kind.ARTIST -> "Исполнители"; Kind.ALBUM -> "Альбомы"; Kind.PLAYLIST -> "Плейлисты"
                        else -> kind.label
                    }
                    if (all) {
                        add(if (group.size > 3 || searchResult.hasMore == true) section(label, "Все") { searchType(index + 2) } else heading(label))
                        add(shelfRow(group))
                    } else addAll(gridRows(group))
                }
            }
            if (all || podcastFilter) {
                if (podcasts.isNotEmpty()) {
                    if (all) {
                        add(section("Подкасты", "Все") { searchType(PODCAST_FILTER) })
                        add(shelfRow(podcasts))
                    } else addAll(gridRows(podcasts))
                }
                if (episodes.isNotEmpty()) {
                    add(if (all) section("Выпуски", "Все") { searchType(PODCAST_FILTER) } else heading("Выпуски"))
                    val tracks = trackRows(episodes, podcastContext)
                    addAll(if (all) tracks.take(5) else tracks)
                }
            }
            if (isEmpty()) add(Row.Layout {
                ui.pagePlaceholder(Symbol.SEARCH, "Ничего не найдено",
                    if (FILTERS[searchFilter].second == "lyrics") "Попробуйте другую строку из песни." else "")
            })
            if (searchResult.hasMore == true && searchFilter != 0 && !store.offline) add(Row.Layout {
                if (pagination == SearchPagination.LOADING) ui.searchPageProgress()
                else ui.row().apply {
                    gravity = Gravity.CENTER
                    val label = if (pagination == SearchPagination.RETRY) "Повторить загрузку" else "Показать ещё"
                    addView(ui.button(label) {
                        if (pageJob?.isActive != true) loadSearch(append = true)
                    }.apply {
                        setTextColor(ui.palette.accentText)
                        background = ui.touch()
                    })
                }
            })
        }, keepScroll)
    }

    private fun bestResult(best: SearchBest, tracks: List<Track>, context: PlayContext): View {
        val card = (best as? SearchBest.Entry)?.card
        val track = (best as? SearchBest.Song)?.track
        val title = card?.title ?: track?.title.orEmpty()
        val subtitle = if (card == null) listOfNotNull(
            if (track?.isPodcastEpisode == true) "Выпуск" else "Трек", track?.artistText?.takeIf(String::isNotBlank)
        ).joinToString(" · ") else listOf(if (card.isPodcast) "Подкаст" else card.kind.label, card.subtitle)
            .filter(String::isNotBlank).distinct().joinToString(" · ")
        val open = {
            if (card != null) openCard(card)
            else if (track != null) {
                val index = tracks.indexOfFirst { it.id == track.id && it.album?.id == track.album?.id }
                if (index < 0) playTracks(listOf(track), 0, context) else playTracks(tracks, index, context)
            }
        }
        return ui.column().apply {
            setPadding(ui.dp(16), ui.dp(4), ui.dp(16), ui.dp(8))
            addView(ui.row().apply {
                setPadding(ui.dp(12), ui.dp(12), ui.dp(12), ui.dp(12))
                background = ui.touch(ui.palette.panel, 20)
                pressFeedback(.97f)
                addView(ui.art(card?.cover ?: track?.cover, 180, card?.kind == Kind.ARTIST, 12),
                    LinearLayout.LayoutParams(ui.dp(76), ui.dp(76)))
                addView(ui.column().apply {
                    setPadding(ui.dp(14), 0, ui.dp(8), 0)
                    addView(ui.text(title, 19, bold = true).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END })
                    addView(ui.space(4)); addView(ui.line(subtitle, 14, ui.palette.muted))
                }, ui.weight())
                if (track != null) {
                    fun selected(): Boolean {
                        val now = displayedTrack() ?: return false
                        return now.id == track.id && now.album?.id == track.album?.id &&
                            (controlsPc || QueueItems.context(controller?.currentMediaItem).kind == context.kind)
                    }
                    val icon = ui.icon(Symbol.PLAY, "Воспроизвести", Color.BLACK) {
                        if (selected()) toggle() else open()
                    }.apply { iconSize = 15 }
                    val bars = PlayingBars(this@MainActivity, Color.BLACK)
                    addView(FrameLayout(this@MainActivity).apply {
                        background = ui.touch(ui.palette.accent, 19)
                        pressFeedback(.92f)
                        isFocusable = true
                        addView(icon, FrameLayout.LayoutParams(-1, -1))
                        addView(bars, FrameLayout.LayoutParams(ui.dp(16), ui.dp(16), Gravity.CENTER))
                        setOnClickListener { if (selected()) toggle() else open() }
                        observePlayback {
                            val active = selected() && displayedPlaying()
                            icon.visibility = if (active) View.GONE else View.VISIBLE
                            bars.visibility = if (active) View.VISIBLE else View.GONE
                            bars.running = active
                        }
                    }, LinearLayout.LayoutParams(ui.dp(38), ui.dp(38)))
                } else {
                    addView(IconView(this@MainActivity, Symbol.BACK, ui.palette.muted).apply {
                        rotation = 180f
                        iconSize = 14
                    }, LinearLayout.LayoutParams(ui.dp(24), ui.dp(38)))
                }
                setOnClickListener { open() }
                isFocusable = true
            }, ui.full())
        }
    }

    private fun load(current: Route = route) {
        when (current.screen) {
            Screen.HOME -> homePage()
            Screen.SEARCH -> loadSearch()
            Screen.LIBRARY -> library()
            Screen.DOWNLOADS -> downloads()
            Screen.SETTINGS -> settings()
            Screen.PERSONAL, Screen.LIKES, Screen.DISLIKES, Screen.HISTORY -> loadTracks(current.screen)
            Screen.ALBUMS, Screen.ARTISTS, Screen.PODCASTS, Screen.BOOKS -> collection(current.screen)
            Screen.DETAILS -> {
                val card = current.card
                if (card != null) loadDetails(card)
                else current.linkedTrack?.let { link -> loadRows { linkedTrackRows(link) } }
            }
            Screen.ARTIST_TRACKS -> current.card?.let { card ->
                preloadTrackChips("artist-tracks:${card.id}")
                val context = PlayContext("artist", card.id, card.title)
                loadRows(loading = {
                    listOf(Row.Layout { listHeader(emptyList(), context, null, card = card, loading = true) }, Row.Layout { ui.loadingRows() })
                }) {
                    val tracks = store.personal.localPage(card)?.tracks ?: store.online { artistTracks(card.id) }
                    loadTrackChips("artist-tracks:${card.id}", tracks)
                    trackList = TrackList(tracks, context, card = card)
                    listRows(requireNotNull(trackList))
                }
            }
            Screen.ARTIST_COLLECTION, Screen.ARTIST_WAVE -> current.card?.let { artist -> artistFamiliar(artist, current.screen == Screen.ARTIST_WAVE) }
            Screen.SHELF -> {
                val disc = current.artistReleases
                if (disc != null) loadArtistShelf(disc,current.shelf?.title.orEmpty())
                else rows(gridRows(current.shelf?.cards.orEmpty()))
            }
            Screen.CHART -> {
                val entries = home?.chart.orEmpty()
                if (entries.isNotEmpty()) rows(chartRows(entries))
                else loadRows { chartRows(store.online { musicChart() }) }
            }
            Screen.CLIPS -> loadRows { store.online { clips() }.map(::entry).ifEmpty { listOf(note("Клипов пока нет")) } }
            Screen.CONCERTS -> loadConcerts()
            Screen.WAVE_ROOMS -> loadRooms()
            Screen.STATIONS -> loadRows {
                val cards = store.waveExtras.wheel.value.mapNotNull { it.card }.distinctBy { it.key }
                val groups = optional { store.online { stations() } } ?: if (cards.isEmpty()) throw MusicError("Не удалось загрузить подборки") else emptyList()
                val ordered = groups.sortedBy { if (it.title == "Занятие") 0 else 1 }
                    .map { if (it.title == "Занятие") Shelf("По занятиям",it.cards) else it }
                val index = GenreSearch(listOfNotNull(cards.takeIf { it.isNotEmpty() }?.let { Shelf("Для вас",it) }) + ordered, true)
                genreSearch = index
                stationRows(index)
            }
            Screen.KIDS -> loadKids()
            Screen.STATS -> stats()
            Screen.HIDDEN_ARTISTS -> hiddenArtists()
            Screen.STORAGE -> storage()
            Screen.REPLACEMENT -> current.replacement?.let(::replacement)
            Screen.CHANGES -> changes()
            Screen.ERROR_LOG -> errorLogRows()
        }
    }

    private fun homePage(force: Boolean = false) {
        showHome()
        if (homeLoaded && !force) return
        pageJob?.cancel()
        pageJob = action(onError = {
            refreshLayout?.setRefreshing(false)
            homeError = it
            showHome(keepScroll = true)
        }) {
            loadingHome = true
            val initial = firstHomeLoad && !force && !store.offline
            firstHomeLoad = false
            var marked: HomeWaveHead? = null
            val onSlowStart = Runnable {
                if (!isDestroyed && loadingHome && route.screen == Screen.HOME && !trending && home?.hasContent != true) {
                    marked = waveHead
                    marked?.startupCredit(true)
                }
            }
            if (initial) root.postDelayed(onSlowStart,650L)
            try {
                if (home == null) {
                    home = store.cachedHome()
                    showHome(keepScroll = true)
                }
                if (store.offline) return@action
                val loaded = store.home()
                if (loaded.hasContent || home?.hasContent != true) home = loaded
                if (home?.hasTrends != true) trending = false
                homeLoaded = true
                homeError = null
            } finally {
                if (initial) root.removeCallbacks(onSlowStart)
                marked?.startupCredit(false)
                loadingHome = false
                refreshLayout?.setRefreshing(false)
            }
            showHome(keepScroll = true)
        }
    }

    private fun syncHomeTitle() {
        if (homeHeader == null) return
        val item = controller?.currentMediaItem
        val station = QueueItems.context(item).homeStation(hasTrack = QueueItems.track(item) != null)
        val local = !trending && !controlsPc
        val loading = local && returningHome
        val title = when {
            loading -> "Загружаем Мою волну…"
            trending -> "Тренды"
            !local -> "Моя волна · ПК"
            else -> station.title
        }
        val custom = local && !loading && station.canReturn
        val shortcut = local && !loading && station.settingsShortcut
        toolbarTitle?.let {
            val label = stationHeading(title, custom && resources.configuration.screenWidthDp < 540)
            val lines = if (loading || custom && title.length > 10) 2 else 1
            if (it.maxLines != lines) it.maxLines = lines
            if (it.text != label) it.text = label
            val hint = if (shortcut) "Настроить Мою волну" else title
            if (it.tooltipText != hint) it.tooltipText = hint
            val outlined = shortcut && store.waveTitleOutline
            if (it.isActivated != shortcut || (it.background != null) != outlined) {
                it.isActivated = shortcut
                it.background = if (outlined) ui.waveTitleButton(5) else null
                val pad = if (shortcut) ui.dp(9) else 0
                it.setPadding(pad, 0, pad, 0)
                it.requestLayout()
            }
        }
        homeReturn?.visibility = if (custom) View.VISIBLE else View.GONE
        homeSpinner?.visibility = if (loading) View.VISIBLE else View.GONE
    }

    private fun finishHomeReturn() {
        homePhase = HomeReturnPhase.IDLE
        syncHomeTitle()
    }

    private fun homeFailed(message: String) {
        finishHomeReturn()
        val failed = playRequest
        confirm("Не удалось включить Мою волну", "Повторить", message) {
            if (failed == playRequest) returnToWave()
        }
    }

    private fun returnToWave() {
        startWave(listOf(MY_WAVE), HOME_LABEL, resumeHome = true)
        if (route.screen == Screen.HOME) list?.setSelection(0)
    }

    private fun showHome(keepScroll: Boolean = false) {
        val page = home ?: HomePage()
        val offlineOrError = store.offline || homeError != null
        val downloaded = if (!trending && offlineOrError) store.files.downloaded().size else -1
        val showWheel = store.preferences.getBoolean("waveWheel", true)
        syncHomeTitle()
        syncDock()
        val key = HomeRowsKey(home, trending, store.offline, homeError, downloaded, loadingHome, showWheel)
        val cached = cachedHomeRows
        if (cachedHomeKey == key && cached != null) {
            if (keepScroll && pageHasRows && adapter?.count == cached.size) {

                return
            }
            rows(cached, keepScroll)

            return
        }
        val shelves = if (trending) page.trends else page.personal
        val stations = shelves.flatMap { it.cards }.filter { it.kind == Kind.WAVE }.distinctBy { it.key }
        val built = buildList {
            if (!trending) {
                add(Row.WaveHead)
            } else {
                add(Row.Layout { View(this@MainActivity).apply { minimumHeight = systemInsets.top + ui.dp(54) } })
            }
            if (page.hasTrends) {
                add(Row.Layout(cache = true) {
                    ui.row().apply {
                        setPadding(ui.dp(16),0,ui.dp(12),0)
                        addView(homeTabs())
                    }
                })
            }
            if (!trending) {
                if (offlineOrError) {
                    add(shortcut(Symbol.DOWNLOAD, "Слушать скачанное",
                        if (downloaded <= 0) "Скачанной музыки пока нет" else "Скачано: ${trackCount(downloaded)}") { push(Screen.DOWNLOADS) })
                }
                if (!showWheel && stations.isNotEmpty()) add(Row.Layout(cache = true) {
                    val allWaves = ui.row().apply {
                        gravity = Gravity.CENTER
                        setPadding(ui.dp(15), 0, ui.dp(15), 0)
                        background = ui.glassTouch(20)
                        pressFeedback(.95f)
                        isFocusable = true
                        addView(IconView(this@MainActivity, Symbol.GRID, ui.palette.text).apply { iconSize = 12 },
                            LinearLayout.LayoutParams(ui.dp(13), ui.dp(13)).apply { marginEnd = ui.dp(7) })
                        addView(ui.line("Все волны", 15, ui.palette.text, bold = true))
                        setOnClickListener { push(Screen.STATIONS) }
                    }.apply { layoutParams = LinearLayout.LayoutParams(-2, ui.dp(40)) }
                    val stationCovers = MutableList<CoverView?>(stations.size + 1) { null }
                    val stationTiles = listOf(allWaves) + stations.mapIndexed { index, station ->
                        stationChip(station, lazy = true) { stationCovers[index + 1] = it }
                    }
                    horizontal(stationTiles).also { scroll ->
                        lazyHorizontalCovers(scroll, stationTiles, stationCovers, listOf<String?>(null) + stations.map { it.cover }, 100)
                    }
                })
                if (page.recent.isNotEmpty()) {
                    add(section("Вы недавно слушали", "Все") { push(Screen.HISTORY) })
                    add(Row.Layout(cache = true) {
                        val recentCovers = page.recent.map { ui.art(null, 300) }
                        val recentTiles = page.recent.mapIndexed { index, track ->
                            ui.column().apply {
                                layoutParams = LinearLayout.LayoutParams(ui.dp(116), -2)
                                addView(recentCovers[index], ui.full(116))
                                addView(ui.space(8))
                                addView(ui.line(track.title, 14, bold = true))
                                addView(ui.space(4))
                                addView(ui.line(track.artistText, 12, ui.palette.muted))
                                background = ui.touch()
                                setOnClickListener { openRecent(page.recent, index, PlayContext(name = Screen.HISTORY.label)) }
                                isFocusable = true
                            }
                        }
                        horizontal(recentTiles).also { scroll ->
                            lazyHorizontalCovers(scroll, recentTiles, recentCovers, page.recent.map { it.cover }, 300)
                        }
                    })
                }
            }
            val visible = shelves.map { it.copy(cards = it.cards.filterNot { card -> card.kind == Kind.WAVE }) }
                .filter { it.cards.isNotEmpty() }
            if (trending && page.chart.isNotEmpty()) {
                addAll(shelfRows(visible.take(2)))
                add(section(Screen.CHART.label, "Все") { push(Screen.CHART) })
                addAll(chartRows(page.chart, preview = true))
                addAll(shelfRows(visible.drop(2)))
            } else addAll(shelfRows(visible))
            if (loadingHome && shelves.isEmpty() && !store.offline) add(Row.Layout(make = ::homeSkeleton))
            if (homeError != null && !store.offline) add(shortcut(Symbol.REPEAT, "Обновить главную") { homePage(force = true) })
            if (!trending) add(Row.Layout(cache = true,make = ::waveCredits))
        }
        cachedHomeKey = key
        cachedHomeRows = built
        rows(built, keepScroll)

    }

    private fun openRecent(tracks: List<Track>, index: Int, source: PlayContext) = withPlayer {
        openRecentTrack(tracks[index], displayedTrack(), ::showPlayer) { playTracks(tracks, index, source) }
    }

    private fun chartRows(entries: List<ChartEntry>, preview: Boolean = false): List<Row> = buildList {
        if (entries.isEmpty()) {
            add(note("Чарт пока недоступен"))
            return@buildList
        }
        val queue = ChartQueue(entries)
        val source = PlayContext(name = Screen.CHART.label)
        fun play(index: Int) = queue.play(index) { tracks, start, shuffle -> playTracks(tracks, start, source, shuffle) }
        if (!preview) add(shortcut(Symbol.PLAY, "Слушать по порядку", trackCount(entries.size)) {
            val first = queue.tracks.indexOfFirst { store.canPlay(it) }
            if (first < 0) toast("Нет доступных треков") else play(first)
        })
        val displayed = if (preview) queue.ranked.take(5) else queue.ranked
        displayed.forEachIndexed { index, entry ->
            add(Row.Music(entry.track, { play(index) }, { trackMenu(entry.track, anchor = it) },
                chartPosition = entry.position))
        }
    }

    private fun shelfRows(shelves: List<Shelf>) = buildList {
        for (shelf in shelves.filter { it.cards.isNotEmpty() }) {
            add(if (shelf.cards.size > 3) section(shelf.title, "Все") { openShelf(shelf) } else heading(shelf.title))
            add(shelfRow(shelf.cards))
        }
    }

    private fun homeTabs(): View = ui.row().apply {
        val tiny = resources.configuration.screenWidthDp < 370 || resources.configuration.fontScale > 1.2f
        listOf("Для вас","Тренды").forEachIndexed { i,name ->
            val active = trending == (i == 1)
            addView(ui.column().apply {
                gravity = Gravity.CENTER
                isSelected = active
                isFocusable = true
                pressFeedback(.96f)
                addView(ui.line(name,if(tiny) 16 else 19,
                    if(active) ui.palette.text else ui.palette.muted,bold=true),LinearLayout.LayoutParams(-2,-2))
                addView(ui.space(6))
                addView(View(this@MainActivity).apply {
                    background = ui.shape(if(active) ui.palette.accent else Color.TRANSPARENT,2)
                },LinearLayout.LayoutParams(ui.dp(25),ui.dp(3)))
                setOnClickListener {
                    if (!active) {
                        trending = i == 1
                        showHome()
                        if (!trending) updateWaveContent()
                    }
                    val feed = list ?: return@setOnClickListener
                    if (i == 1) feed.setSelection(0)
                    else {
                        // Row zero is the hero. Keep the tabs just below the fixed app header.
                        val top = homeHeader?.height?.takeIf { it > 0 } ?: (systemInsets.top + ui.dp(HOME_HEADING_DP))
                        feed.setSelectionFromTop(feed.headerViewsCount + 1, top + ui.dp(3))
                    }
                }
            },LinearLayout.LayoutParams(-2,ui.dp(47)).apply { marginEnd = ui.dp(if(tiny) 12 else 22) })
        }
    }

    private fun updateWordCard() {
        val track = if (!controlsPc) currentTrack() else null
        val card = if (store.preferences.getBoolean("waveWords", false)) store.waveExtras.cards.value[track?.id] else null
        waveHead?.words?.bind(track, card)
    }

    private fun updateWaveContent() {
        if (route.screen != Screen.HOME || userId == null || trending) return
        val player = controller
        val context = QueueItems.context(player?.currentMediaItem)
        val seeds = context.item?.split(',')?.filter(String::isNotBlank).orEmpty().ifEmpty { listOf(MY_WAVE) }
        store.waveExtras.loadWheel(if (context.kind == "radio") seeds else listOf(MY_WAVE))
        if (player != null && context.wave != null) {
            val start = player.currentMediaItemIndex.coerceAtLeast(0)
            val upcoming = (start until minOf(start + 10, player.mediaItemCount)).mapNotNull { index ->
                val item = player.getMediaItemAt(index)
                if (QueueItems.context(item).wave == context.wave) QueueItems.track(item) else null
            }
            store.waveExtras.prefetch(context.wave, upcoming)
        } else store.waveExtras.prefetch(null, emptyList())
        updateWordCard()
    }

    private val applyDock = Runnable { if (!isDestroyed) syncDock() }

    private fun syncDock() {
        if (root.isInLayout) {
            // Changing dock visibility during ListView.onLayout can leave its old height cached.
            root.removeCallbacks(applyDock)
            root.post(applyDock)
            return
        }
        val home = homeHeader
        val header = waveHead?.takeIf { home != null && !trending && it.view.parent === list && it.view.isAttachedToWindow }
        val offset = header?.view?.top ?: -ui.dp(120)
        home?.background?.alpha = (-offset * 255 / ui.dp(72)).coerceIn(0, 255)
        if (!::mini.isInitialized) return
        val show = hasMiniTrack
        if ((mini.visibility == View.VISIBLE) == show) return
        mini.visibility = if (show) View.VISIBLE else View.GONE
        if (show) updateProgress()
        updateDockInsets()
    }

    private data class HeroState(
        val station: HomeStation,
        val playing: Boolean,
        val settings: List<String>,
        val track: Track?,
    )

    private inner class HomeWaveHead {
        private val themeId = AsisThemes.selected(store.preferences)
        // A dark-to-dark theme switch keeps the activity alive. A recycled
        // standard deck would draw its opaque animation over the new wallpaper.
        fun matchesTheme() = themeId == AsisThemes.selected(store.preferences)
        val view = ui.column().apply {
            clipChildren = false
            clipToPadding = false
        }
        val words = WaveWordsView(this@MainActivity)
        private val window = resources.configuration
        private val geometry = with(resources.displayMetrics) {
            val bars = ViewCompat.getRootWindowInsets(root)?.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            ) ?: systemInsets
            val safeWidth = (window.screenWidthDp - (bars.left + bars.right) / density).toInt()
            HomeGeometry(safeWidth, window.screenHeightDp, store.preferences.getBoolean("waveWheel",true),
                if (bars == Insets.NONE) 24 else kotlin.math.ceil(bars.top / density).toInt(),
                if (bars == Insets.NONE) 24 else kotlin.math.ceil(bars.bottom / density).toInt(),
                themeId)
        }
        private var currentActive = false
        private val filterInfo=ui.text("",13,ui.palette.accentText).apply {
            setPadding(ui.dp(14),ui.dp(8),ui.dp(14),ui.dp(8))
            gravity=Gravity.CENTER
            background=ui.glassTouch(14).apply { if (geometry.illustrated) alpha=175 }
            if (geometry.split) {
                // Very long server notices must leave room for at least one shortcut.
                maxLines = ((geometry.railHeight - 42 - 62 - 16) / 18).coerceIn(1, 3)
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
            visibility=View.GONE
            isFocusable=true
            setOnClickListener { waveSettings() }
        }
        private val filterRow = ui.row()
        private val filterSlot = HorizontalScrollView(this@MainActivity).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(filterRow)
            setPadding(ui.dp(16),ui.dp(8),ui.dp(16),0)
            clipToPadding = false
        }
        private val deck = HomeDeck(this@MainActivity,geometry,
            { startWave(listOf(MY_WAVE), "Моя волна", resumeHome = true) }, ::openDisplayedPlayer)
        private val signal get() = deck.signal
        private val side = if (geometry.split) FoldWaveRail(ui, ::openMix,
            { store.waveExtras.wheelEvent(it,"VIEW") }) else null
        private val rail = object : LinearLayout(this@MainActivity) {
            init {
                orientation = VERTICAL
                visibility = GONE
            }

            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                // In the single-column layout the deck and filter have already been measured.
                val row = if (filterInfo.visibility == VISIBLE) filterInfo else filterSlot
                val filterHeight = if (row.visibility == VISIBLE && !geometry.book && !geometry.split) {
                    val params = row.layoutParams as LinearLayout.LayoutParams
                    val pixels = row.measuredHeight + params.topMargin + params.bottomMargin
                    kotlin.math.ceil(pixels / resources.displayMetrics.density).toInt()
                } else 0
                val reduction = geometry.mixTileReduction(filterHeight)
                wheelTiles.forEach { it.fitFilter(reduction) }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }
        private var heroState: HeroState? = null
        private var lastSettings: List<String>? = null
        private var wheelState: List<WheelItem> = emptyList()
        private var wheelTiles = emptyList<HomeMixTile>()
        private fun mixHeader() = ui.row().apply {
            setPadding(ui.dp(if (geometry.split) 1 else 16),0,ui.dp(if (geometry.split) 3 else 16),0)
            addView(ui.line("Подборки", 19, bold=true).apply {
                typeface = ui.display
                setAutoSizeTextTypeUniformWithConfiguration(12,20,1, android.util.TypedValue.COMPLEX_UNIT_SP)
                gravity = Gravity.CENTER_VERTICAL
            }, LinearLayout.LayoutParams(0,ui.dp(42),1f))
            addView(ui.line("Все",14,ui.palette.accentText,true).apply {
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                background = ui.touch()
                isFocusable = true
                setOnClickListener { push(Screen.STATIONS) }
            },LinearLayout.LayoutParams(ui.dp(42),ui.dp(42)))
        }
        init {
            val first = FrameLayout(this@MainActivity)
            val left = ui.column().apply {
                addView(deck,ui.full(geometry.stage))
                if (!geometry.book && !geometry.split) {
                    addView(filterInfo,ui.full().apply { setMargins(ui.dp(16),0,ui.dp(16),0) })
                    addView(filterSlot,ui.full())
                }
                if (!geometry.book || geometry.split) addView(words,ui.full())
            }
            first.addView(left,FrameLayout.LayoutParams(-1,-2).apply { marginEnd = ui.dp(geometry.rail) })
            if (side != null) {
                val column = ui.column().apply {
                    setPadding(ui.dp(3),0,ui.dp(14),0)
                    // On Fold the deck fills the left column down to the player.
                    addView(filterInfo,ui.full())
                    addView(filterSlot,ui.full())
                    addView(mixHeader(),ui.full(42))
                    addView(side,LinearLayout.LayoutParams(-1,0,1f))
                }
                first.addView(column,FrameLayout.LayoutParams(ui.dp(geometry.rail),ui.dp(geometry.railHeight),Gravity.END).apply {
                    topMargin = ui.dp(geometry.railTop)
                })
            }
            view.addView(first,ui.full())
            view.addView(rail,ui.full())
            if (geometry.book && !geometry.split) {
                view.addView(filterInfo,ui.full().apply { setMargins(ui.dp(16),ui.dp(6),ui.dp(16),0) })
                view.addView(filterSlot,ui.full())
                view.addView(words,ui.full())
            }
            if (side != null) view.addView(ui.space(10))
            view.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> syncDock() }
        }

        fun startupCredit(visible: Boolean) = deck.startupCredit(visible)
        fun resumeGlow() { signal.covered = false; signal.invalidate() }
        fun pauseArt() { signal.covered = true }
        fun refreshVolume() = signal.invalidate()

        private fun filterGenres() = discovery.flatMap { it.cards }.mapNotNull { card ->
            card.stationSeeds().firstOrNull { it.startsWith("genre:") }?.let { card.title to it }
        }

        private fun syncFilterChips(settings: List<String>) {
            if (lastSettings == settings) return
            val animated = lastSettings != null && playbackMotion.enabled && filterSlot.isAttachedToWindow
            lastSettings = settings
            if (animated) {
                val transition = android.transition.TransitionSet().apply {
                    addTransition(android.transition.Fade(android.transition.Fade.IN or android.transition.Fade.OUT))
                    addTransition(android.transition.ChangeBounds())
                    duration = 220
                }
                android.transition.TransitionManager.beginDelayedTransition(filterSlot, transition)
            }
            filterRow.removeAllViews()
            if (settings.isEmpty()) {
                filterSlot.visibility = View.GONE
                return
            }
            filterSlot.visibility = View.VISIBLE
            settings.forEachIndexed { idx, seed ->
                val title = WAVE_SETTING_LABELS[seed] ?: HomeWaveFilters.summary(setOf(seed),null,filterGenres())
                val chip = ui.row().apply {
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(ui.dp(11), ui.dp(6), ui.dp(9), ui.dp(6))
                    background = ui.glassTouch(16).apply { if (geometry.illustrated) alpha=175 }
                    pressFeedback(.94f)
                    isFocusable = true
                    addView(ui.line(title, 13, ui.palette.accentText, bold = true))
                    addView(IconView(this@MainActivity, Symbol.CLOSE, ui.palette.muted).apply { iconSize = 10 },
                        LinearLayout.LayoutParams(ui.dp(11), ui.dp(11)).apply { marginStart = ui.dp(5) })
                    setOnClickListener {
                        val updated = store.preferences.getStringSet("waveSettings", emptySet()).orEmpty()
                            .filterNot { it == seed }.toSet()
                        if (seed == WaveMoodPrefs.CHIP) WaveMoodPrefs.save(store.preferences,updated,null)
                        else store.preferences.edit().putStringSet("waveSettings", updated).apply()
                        waveReturn.clear()
                        bindHero()
                        if (currentActive)applyHomeFilters(HomeWaveFilters.summary(updated,WaveMoodPrefs.get(store.preferences),filterGenres()))
                    }
                }
                filterRow.addView(chip, LinearLayout.LayoutParams(-2, -2).apply {
                    if (idx > 0) marginStart = ui.dp(6)
                })
            }
        }

        fun slide(fraction: Float, neighbor: Track?) = deck.slide(fraction, neighbor)

        fun retint() {
            if (filterProblem == null) filterInfo.setTextColor(ui.palette.accentText)
            signal.invalidate()
        }

        fun bindHero() {
            val pc = displayedPc
            val player = controller
            val item = player?.currentMediaItem
            val track = if (controlsPc) pc?.displayTrack() else QueueItems.track(item)
            val context=QueueItems.context(item)
            val station = context.homeStation(hasTrack = track != null)
            val active = station.showsTrack
            val playingWave = pc?.playing ?: (active && player?.isPlaying == true)
            val notice=if (pc != null) null else HomeWaveFilters.notice(requestedFilters,filterProblem,
                activeFilters?.takeIf { context.kind=="radio" && context.item==MY_WAVE && it.first==context.wave }?.second)
            if(filterInfo.text.toString()!=notice.orEmpty())filterInfo.text=notice.orEmpty()
            val noticeColor=if(filterProblem==null)ui.palette.accentText else ui.palette.text
            if(filterInfo.currentTextColor!=noticeColor)filterInfo.setTextColor(noticeColor)
            filterInfo.visibility=if(notice==null)View.GONE else View.VISIBLE
            val settings = if (pc != null || station.canReturn || notice!=null) emptyList() else buildList {
                val saved=store.preferences.getStringSet("waveSettings",emptySet()).orEmpty()
                WAVE_SETTING_ORDER.filterTo(this) { it in saved }
                HomeWaveFilters.selectedGenre(saved)?.let { add(it) }
                if (WaveMoodPrefs.get(store.preferences) != null) add(WaveMoodPrefs.CHIP)
            }
            currentActive = pc == null && active && !station.canReturn

            signal.covered = playerPanel != null || videoPanel != null
            signal.hasTrack = track != null
            signal.playing = playingWave
            val state = HeroState(station, playingWave, settings, track)
            if (state == heroState) return
            heroState = state

            deck.bind(track)
            syncFilterChips(settings)
        }

        private val shakeBounds = android.graphics.Rect()
        // A detached ListView header can still report its old visible rect.
        fun shakeAvailable() = view.isAttachedToWindow && view.parent === list &&
            (side ?: rail).visibility == View.VISIBLE && (side ?: rail).getGlobalVisibleRect(shakeBounds) &&
            store.preferences.getBoolean("waveWheel", true)

        fun shake() {
            if (!shakeAvailable()) return
            val item = store.waveExtras.wheel.value.firstOrNull {
                it.title.contains("встрях", true) || it.card?.title?.contains("встрях",true) == true
            }
            if (item?.card == null || store.offline) toast("Подборка сейчас недоступна")
            else openMix(item)
        }

        private fun openMix(item: WheelItem) {
            store.waveExtras.wheelEvent(item,"CLICK")
            val card = item.card
            val current = QueueItems.context(controller?.currentMediaItem)
            when {
                isHomeReturn(item.title) || (card?.kind == Kind.WAVE && isHomeReturn(card.title)) -> returnToWave()
                card == null -> waveSettings()
                card.kind == Kind.ALBUM -> openCard(card)
                !controlsPc && card.matchesStation(current) -> {
                    cancelWaveRequest()
                    toggle()
                }
                else -> startWave(card.stationSeeds(), card.title, item.color ?: card.color, card.lookupArtist)
            }
        }

        fun bindWheel() {
            val player = controller
            val ctx = QueueItems.context(player?.currentMediaItem)
            val showing = store.preferences.getBoolean("waveWheel", true)
            view.post { syncShake() }
            val items = if (showing) store.waveExtras.wheel.value.ifEmpty {
                val stations = home?.personal.orEmpty().flatMap { it.cards }.filter { it.kind == Kind.WAVE && it.id != MY_WAVE }
                listOf(WheelItem("SETTING", "", "Настроить волну", null)) +
                    stations.distinctBy { it.id }.map { WheelItem("WAVE", it.id, it.title, it, it.color) }
            }.take(20) else emptyList()
            val key = items.firstOrNull { it.card?.matchesStation(ctx) == true }?.card?.id
            if (side != null) {
                side.bind(items,key)
                return
            }
            if (items == wheelState) {
                wheelTiles.forEach { tile -> tile.active(tile.item.card?.kind == Kind.WAVE && tile.item.card.id == key) }
                return
            }
            wheelState = items
            rail.removeAllViews()
            wheelTiles = emptyList()
            rail.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
            if (items.isEmpty()) return
            val tiles = items.mapIndexed { index, item ->
                HomeMixTile(ui, item, index).apply {
                    active(item.card?.kind == Kind.WAVE && item.card.id == key)
                    setOnClickListener { openMix(item) }
                }
            }
            wheelTiles = tiles
            val lane = horizontal(tiles)
            rail.addView(mixHeader(), ui.full(42))
            rail.addView(lane)
            rail.addView(ui.space(if (geometry.book) 4 else 16))
            val seen = BooleanArray(tiles.size)
            val visible = android.graphics.Rect()
            val report = Runnable {
                if (lane.isShown) tiles.forEachIndexed { index, tile ->
                    if (!seen[index] && tile.getLocalVisibleRect(visible) && visible.width() > tile.width / 2) {
                        seen[index] = true
                        store.waveExtras.wheelEvent(tile.item, "VIEW")
                    }
                }
            }
            lazyHorizontalCovers(lane, tiles, tiles.map { it.cover }, items.map { it.card?.cover }, 144, prefetch = 3) {
                lane.removeCallbacks(report)
                lane.postDelayed(report, 120)
            }
        }
    }

    private fun openShelf(shelf: Shelf) {
        hideKeyboard()
        stack.addLast(Route(Screen.SHELF, shelf = shelf))
        render()
    }

    private object WaveFooter

    private fun waveCredits() = ui.column().apply {
        tag = WaveFooter
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(ui.dp(16),ui.dp(24),ui.dp(16),ui.dp(TOP_BUTTON_DP + 12))
        addView(ui.text("ASIS made by texnic customs",12,ui.palette.muted).apply {
            gravity = Gravity.CENTER
        },ui.full())
        addView(ui.row().apply {
            background = ui.glassTouch(22)
            setPadding(ui.dp(16),0,ui.dp(16),0)
            isFocusable = true
            contentDescription = "Открыть проект ASIS на GitHub"
            pressFeedback(.96f)
            addView(IconView(context,Symbol.LINK,ui.palette.accentText).apply { iconSize = 15 },
                LinearLayout.LayoutParams(ui.dp(18),ui.dp(18)).apply { marginEnd = ui.dp(7) })
            addView(ui.line("GitHub ↗",13,ui.palette.accentText,true))
            setOnClickListener { browser("https://github.com/texnic-customs/ASIS") }
        },LinearLayout.LayoutParams(-2,ui.dp(44)).apply { topMargin = ui.dp(9) })
    }

    private fun homeSkeleton() = ui.row().apply {
        setPadding(ui.dp(16), ui.dp(16), ui.dp(16), ui.dp(12))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        repeat(3) {
            addView(View(this@MainActivity).apply { background = ui.shape(ui.palette.panel, 14) },
                LinearLayout.LayoutParams(0, ui.dp(105), 1f).apply { if (it > 0) marginStart = ui.dp(10) })
        }
        pulseWhileAttached()
    }

    private fun library() {
        val byName = store.preferences.getBoolean("playlistsByName", false)
        val sort = if (byName) compareBy<Card, String>(ruCollator) { it.title } else null
        val items = when (libraryPlaylistFilter) {
            1 -> store.ownPlaylists.value
            2 -> store.savedPlaylists.value
            else -> store.ownPlaylists.value + store.savedPlaylists.value
        }
        val displayed = (if (sort != null) items.sortedWith(sort) else items).map { card ->
            val sub = if (card.owner == userId) {
                if (card.trackCount > 0) trackCount(card.trackCount) else card.subtitle
            } else {
                val author = card.subtitle.takeUnless { it.isBlank() || it == "Плейлист" } ?: "В коллекции"
                if (card.trackCount > 0) "$author · ${trackCount(card.trackCount)}" else author
            }
            if (card.subtitle == sub) card else card.copy(subtitle = sub)
        }
        val count = store.likes.value.size
        val downloaded = store.files.downloaded().size
        val queued = store.files.status.value.values.count { it.error == null }
        libraryQueuedCount = queued
        val downloadsValue = when {
            queued > 0 -> "в очереди: $queued"
            downloaded > 0 -> trackCount(downloaded)
            else -> "пока пусто"
        }
        fun playLikesQuick(shuffled: Boolean) {
            val uid = userId ?: return
            val ctx = PlayContext("playlist", "$uid:3", "Мне нравится")
            val currentCtx = QueueItems.context(controller?.currentMediaItem)
            if (!controlsPc && !shuffled && currentTrack() != null && currentCtx.kind == "playlist" && currentCtx.item == ctx.item) {
                toggle()
                return
            }
            action {
                val tracks = store.likedTracks()
                val playable = tracks.indices.filter { store.canPlay(tracks[it]) }
                val start = if (shuffled) playable.randomOrNull() else playable.firstOrNull()
                if (start != null) playTracks(tracks, start, ctx, shuffle = shuffled) else toast("Нет доступных треков")
            }
        }
        fun gridTile(symbol: Symbol, title: String, subtitle: String?, click: () -> Unit): View = ui.row().apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ui.dp(12), ui.dp(12), ui.dp(12), ui.dp(12))
            background = ui.touch(ui.palette.panel, 16)
            pressFeedback(.96f)
            isFocusable = true
            addView(IconView(this@MainActivity, symbol, ui.palette.text).apply {
                iconSize = 18
                background = ui.shape(ui.palette.lifted, 12)
            }, LinearLayout.LayoutParams(ui.dp(40), ui.dp(40)))
            addView(ui.column().apply {
                setPadding(ui.dp(10), 0, 0, 0)
                addView(ui.line(title, 15, ui.palette.text, bold = true).apply {
                    setAutoSizeTextTypeUniformWithConfiguration(11, 15, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
                    gravity = Gravity.CENTER_VERTICAL
                }, ui.full(19))
                subtitle?.takeIf(String::isNotBlank)?.let {
                    addView(ui.space(2))
                    addView(ui.line(it, 12, ui.palette.muted))
                }
            }, ui.weight())
            setOnClickListener { click() }
        }
        fun gridRow(left: () -> View, right: () -> View) = Row.Layout {
            ui.row().apply {
                setPadding(ui.dp(16), ui.dp(5), ui.dp(16), ui.dp(5))
                addView(left(), LinearLayout.LayoutParams(0, ui.dp(68), 1f))
                gap(this, 10)
                addView(right(), LinearLayout.LayoutParams(0, ui.dp(68), 1f))
            }
        }
        rows(buildList {
            availableUpdate?.let { update ->
                add(libraryEntry(Symbol.DOWNLOAD, "Доступна версия ${update.version}", "Обновить") { showUpdate(update) })
            }
            add(libraryEntry(Symbol.FILE, "Мои треки", "Личные записи") { push(Screen.PERSONAL) })
            add(gridRow(
                { gridTile(Symbol.DOWNLOAD_CIRCLE, "Скачанное", downloadsValue) { push(Screen.DOWNLOADS) } },
                { gridTile(Symbol.LIBRARY, "Альбомы", savedCount(Kind.ALBUM)?.let { plural(it.toInt(), "альбом", "альбома", "альбомов") } ?: "коллекция") { push(Screen.ALBUMS) } },
            ))
            add(gridRow(
                { gridTile(Symbol.MIC_MUSIC, "Исполнители", savedCount(Kind.ARTIST) ?: "подписки") { push(Screen.ARTISTS) } },
                { gridTile(Symbol.HISTORY, "История", "прослушанное") { push(Screen.HISTORY) } },
            ))
            add(Row.Layout {
                ui.column().apply {
                    setPadding(ui.dp(16), ui.dp(6), ui.dp(16), ui.dp(10))
                    addView(ui.row().apply {
                        setPadding(ui.dp(12), ui.dp(12), ui.dp(12), ui.dp(12))
                        background = ui.touch(ui.palette.panel, 20)
                        pressFeedback(.98f)
                        isFocusable = true
                        addView(ui.symbolCover(Symbol.HEART_FILLED, 64, 14), LinearLayout.LayoutParams(ui.dp(64), ui.dp(64)))
                        addView(ui.column().apply {
                            setPadding(ui.dp(14), 0, ui.dp(8), 0)
                            addView(ui.line("Мне нравится", 20, bold = true))
                            addView(ui.space(4))
                            addView(ui.line(trackCount(count), 14, ui.palette.muted))
                        }, ui.weight())
                        addView(ui.icon(Symbol.SHUFFLE, "Перемешать «Мне нравится»", ui.palette.text) { playLikesQuick(true) }.apply {
                            iconSize = 15
                            background = ui.glassTouch(19)
                        }, LinearLayout.LayoutParams(ui.dp(38), ui.dp(38)))
                        gap(this, 8)
                        val likesPlay = ui.icon(Symbol.PLAY, "Слушать «Мне нравится»", Color.BLACK) { playLikesQuick(false) }.apply {
                            iconSize = 15
                            background = ui.touch(ui.palette.accent, 19)
                        }
                        val likesBars = PlayingBars(this@MainActivity, Color.BLACK).apply { visibility = View.INVISIBLE }
                        val likesPlaySlot = FrameLayout(this@MainActivity).apply {
                            background = ui.touch(ui.palette.accent, 19)
                            pressFeedback(.92f)
                            isFocusable = true
                            addView(likesPlay, FrameLayout.LayoutParams(-1, -1))
                            addView(likesBars, FrameLayout.LayoutParams(ui.dp(15), ui.dp(15), Gravity.CENTER))
                            setOnClickListener { playLikesQuick(false) }
                            observePlayback {
                                val now = QueueItems.context(controller?.currentMediaItem)
                                val active = currentTrack() != null && now.kind == "playlist" && now.item == "${userId.orEmpty()}:3" &&
                                    controller?.isPlaying == true
                                likesPlay.visibility = if (active) View.INVISIBLE else View.VISIBLE
                                likesBars.visibility = if (active) View.VISIBLE else View.INVISIBLE
                                likesBars.running = active
                                contentDescription = if (active) "Пауза" else "Слушать «Мне нравится»"
                            }
                        }
                        addView(likesPlaySlot, LinearLayout.LayoutParams(ui.dp(38), ui.dp(38)))
                        setOnClickListener { push(Screen.LIKES) }
                    }, ui.full())
                }
            })
            val extraChips = buildList {
                add(Triple(Symbol.STATS, "Статистика") { push(Screen.STATS) })
                add(Triple(Symbol.MIC, "Подкасты") { push(Screen.PODCASTS) })
                add(Triple(Symbol.BOOK, "Аудиокниги") { push(Screen.BOOKS) })
                add(Triple(Symbol.BALLOON, "Детям") { push(Screen.KIDS) })
                add(Triple(Symbol.CONCERT, "Концерты") { push(Screen.CONCERTS) })
                val dislikesCount = store.dislikes.value.size
                if (dislikesCount > 0) add(Triple(Symbol.THUMB_DOWN, "Не нравится · $dislikesCount") { push(Screen.DISLIKES) })
                add(Triple(Symbol.PERSON_MINUS, "Скрытые") { push(Screen.HIDDEN_ARTISTS) })
            }
            add(Row.Layout {
                horizontal(extraChips.map { (symbol, title, click) ->
                    ui.row().apply {
                        gravity = Gravity.CENTER
                        setPadding(ui.dp(12), 0, ui.dp(14), 0)
                        background = ui.glassTouch(19)
                        pressFeedback(.95f)
                        isFocusable = true
                        addView(IconView(this@MainActivity, symbol, ui.palette.text).apply { iconSize = 15 },
                            LinearLayout.LayoutParams(ui.dp(16), ui.dp(16)).apply { marginEnd = ui.dp(6) })
                        addView(ui.line(title, 14, ui.palette.text, bold = true))
                        setOnClickListener { click() }
                    }.apply { layoutParams = LinearLayout.LayoutParams(-2, ui.dp(if (carMode) 52 else 38)) }
                }).apply { setPadding(0, ui.dp(8), 0, ui.dp(2)) }
            })
            add(Row.Layout {
                ui.row().apply {
                    setPadding(ui.dp(16), ui.dp(20), ui.dp(16), ui.dp(8))
                    addView(ui.text("Плейлисты", 22, bold = true), ui.weight())
                    addView(ui.row().apply {
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(ui.dp(8), ui.dp(10), ui.dp(8), ui.dp(10))
                        background = ui.touch()
                        addView(IconView(this@MainActivity, Symbol.SORT, ui.palette.muted).apply { iconSize = 13 },
                            LinearLayout.LayoutParams(ui.dp(14), ui.dp(14)).apply { marginEnd = ui.dp(4) })
                        addView(ui.text(if (byName) "По названию" else "Недавние", 14, ui.palette.muted, bold = true))
                        setOnClickListener { store.preferences.edit().putBoolean("playlistsByName", !byName).apply(); library() }
                        isFocusable = true
                    })
                    addView(ui.icon(Symbol.ADD, "Создать или импортировать плейлист", click = ::playlistActions).apply {
                        iconSize = 18
                        background = ui.glassTouch(18)
                    }, LinearLayout.LayoutParams(ui.dp(36), ui.dp(36)))
                }
            })
            add(Row.Layout {
                val options = listOf("Все", "Мои", "Понравившиеся")
                horizontal(options.mapIndexed { idx, title ->
                    ui.chip(title, libraryPlaylistFilter == idx) {
                        if (idx == libraryPlaylistFilter) return@chip
                        libraryPlaylistFilter = idx
                        library()
                    }
                })
            })
            if (displayed.isEmpty()) add(note(when (libraryPlaylistFilter) {
                1 -> "Здесь появятся созданные вами плейлисты."
                2 -> "Нажмите на сердце в чужом плейлисте, чтобы сохранить его здесь."
                else -> "Создайте плейлист или добавьте чужой в коллекцию."
            }))
            else addAll(displayed.map(::entry))
        }, keepScroll = true)
    }

    private fun savedCount(kind: Kind) =
        store.savedCards.value.count { it.startsWith("${kind.name}:") }.takeIf { it > 0 }?.toString()

    private fun libraryEntry(symbol: Symbol, label: String, value: String? = null, click: () -> Unit) = Row.Layout {
        ui.row().apply {
            minimumHeight = ui.dp(58)
            setPadding(ui.dp(16), ui.dp(7), ui.dp(16), ui.dp(7))
            addView(IconView(this@MainActivity, symbol, ui.palette.text).apply {
                iconSize = 20
                background = ui.shape(ui.palette.lifted, 13)
            }, LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)))
            addView(ui.line(label, 17).apply { setPadding(ui.dp(14), 0, 0, 0) }, ui.weight())
            value?.let { addView(ui.line(it, 15, ui.palette.muted).apply { setPadding(0, 0, ui.dp(8), 0) }) }
            addView(IconView(this@MainActivity, Symbol.BACK, ui.palette.muted).apply { rotation = 180f; iconSize = 14 },
                LinearLayout.LayoutParams(ui.dp(18), ui.dp(36)))
            background = ui.touch()
            setOnClickListener { click() }
            isFocusable = true
        }
    }

    private fun loadTracks(screen: Screen) {
        val uid = userId ?: return
        val chipPlace = when (screen) {
            Screen.LIKES -> "likes"
            Screen.HISTORY -> "history"
            else -> null
        }
        chipPlace?.let(::preloadTrackChips)
        val context = PlayContext(if (screen == Screen.LIKES) "playlist" else "various",
            if (screen == Screen.LIKES) "$uid:3" else null, screen.label)
        val symbol = when (screen) {
            Screen.PERSONAL -> Symbol.FILE
            Screen.LIKES -> Symbol.HEART_FILLED
            Screen.DISLIKES -> Symbol.THUMB_DOWN
            else -> Symbol.CLOCK
        }
        fun trackRowsForPage(tracks: List<Track>): List<Row> {
            val data = TrackList(tracks, context, symbol)
            trackList = data
            chipPlace?.let { loadTrackChips(it, tracks) }
            return listRows(data)
        }
        loadRows(loading = {
            listOf(Row.Layout { listHeader(emptyList(), context, symbol, loading = true) }, Row.Layout { ui.loadingRows() })
        }) { showCached ->
            val onCached = showCached?.let { display -> { cached: List<Track> -> display(trackRowsForPage(cached)) } }
            val tracks = when (screen) {
                Screen.PERSONAL -> kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { store.personal.all().distinctBy { it.id } }
                Screen.LIKES -> store.likedTracks(onCached)
                Screen.DISLIKES -> store.dislikedTracksList()
                else -> store.cachedTracks("history", onCached?.let { cb -> { cb(it) } }) { store.online { history() } }
            }
            trackRowsForPage(tracks)
        }
    }

    private fun artistFamiliar(artist: Card, wave: Boolean) {
        val chipPlace = "artist-familiar:${artist.id}:$wave"
        preloadTrackChips(chipPlace)
        val context = PlayContext("artist", "${artist.id}:$wave", artist.title)
        loadRows(loading = {
            listOf(Row.Layout { listHeader(emptyList(), context, null, card = artist, loading = true) }, Row.Layout { ui.loadingRows() })
        }) {
            val account = store.requireUser()
            val catalog = store.versions.artistInsertions(artist.id).first.toSet()
            val local = if (wave) store.listening.recentWave(account.uid, artist, catalog) else {
                catalog.mapNotNull { store.versions.synthetic(it) }.filter { track ->
                    track.id in store.likes.value || track.album?.key in store.savedCards.value
                }
            }
            val remote = try {
                store.cachedTracks("artist-familiar:${artist.id}:$wave") { store.online { artistFamiliar(artist.id, wave) } }
            } catch (error: java.io.IOException) {
                if (local.isEmpty()) throw error
                emptyList()
            }
            val selected = (remote + local).distinctBy { it.id }
            loadTrackChips(chipPlace, selected)
            val data = TrackList(selected, context, card = artist)
            trackList = data
            listRows(data)
        }
    }

    private fun collection(screen: Screen) = loadRows(
        loading = { listOf(Row.Layout { ui.loadingGrid(circle = screen == Screen.ARTISTS) }) }
    ) { showCached ->
        if (screen == Screen.ARTISTS) {
            var cachedTop = emptyList<Card>()
            var cachedLiked = emptyList<Card>()
            fun publishCached() {
                if (cachedTop.isNotEmpty() || cachedLiked.isNotEmpty()) {
                    showCached?.invoke(collectionRows(screen, cachedLiked, cachedTop))
                }
            }
            coroutineScope {
                val topDeferred = async {
                    try {
                        store.topArtists(onCached = showCached?.let {
                            { cached -> cachedTop = cached; publishCached() }
                        })
                    } catch (_: java.io.IOException) {
                        emptyList()
                    }
                }
                val likedDeferred = async {
                    store.collection(Kind.ARTIST, onCached = showCached?.let {
                        { cached -> cachedLiked = cached; publishCached() }
                    })
                }
                collectionRows(screen, likedDeferred.await(), topDeferred.await())
            }
        } else {
            val cards = store.collection(Kind.ALBUM, onCached = showCached?.let { display ->
                { cached -> if (cached.isNotEmpty()) display(collectionRows(screen, cached)) }
            })
            collectionRows(screen, cards)
        }
    }

    private fun collectionRows(screen: Screen, cards: List<Card>, topArtists: List<Card> = emptyList()): List<Row> {
        val filtered = cards.filter { card ->
            when (screen) {
                Screen.PODCASTS -> card.releaseType == "podcast"
                Screen.BOOKS -> card.releaseType == "audiobook"
                Screen.ALBUMS -> card.releaseType !in setOf("podcast", "audiobook")
                else -> true
            }
        }
        val collator = java.text.Collator.getInstance(Locale.forLanguageTag("ru"))
        val ordered = when (store.preferences.getInt("collectionOrder:${screen.name}", 0)) {
            1 -> filtered.sortedWith(compareBy(collator) { it.title })
            2 -> filtered.sortedWith(compareBy(collator) { it.subtitle })
            else -> filtered
        }
        if (screen == Screen.ARTISTS && topArtists.isNotEmpty()) {
            return buildList {
                add(section("Ваш топ месяца"))
                addAll(gridRows(topArtists))
                if (ordered.isNotEmpty()) {
                    add(section("Вам нравятся"))
                    addAll(gridRows(ordered))
                }
            }
        }
        return gridRows(ordered).ifEmpty { listOf(note("В коллекции пока пусто")) }
    }

    private fun hiddenArtists(): Unit = loadRows {
        val uid = store.requireUser().uid
        val cards = store.online { dislikedArtists(uid) }
        cards.map { card ->
            shortcut(Symbol.PERSON_MINUS, card.title, "Вернуть в рекомендации") {
                action { store.hideArtist(card.id, false); if (route.screen == Screen.HIDDEN_ARTISTS) hiddenArtists() }
            }
        }.ifEmpty { listOf(note("Вы ещё не скрывали исполнителей")) }
    }

    /** One request at a time. Tapping «Все» while a page is loading reuses that request.
     * Very large catalogues can continue in batches without blocking the artist header. */
    private suspend fun extendArtist(disc: ArtistDiscography) {
        repeat(6) {
            val page = disc.next ?: return
            if (store.offline || disc.account != store.profile.value?.uid || disc.account == null ||
                android.os.SystemClock.elapsedRealtime() < disc.limitedUntil) return
            val job = disc.pending ?: lifecycleScope.async {
                try {
                    val result = store.online { artistAlbums(disc.artist,page) }
                    if (store.profile.value?.uid == disc.account) disc.accept(result)
                } catch (error: Exception) {
                    if (error is CancellationException || error is MusicError && error.status == 401) throw error
                    disc.failed((error as? MusicError)?.status ?: 0,android.os.SystemClock.elapsedRealtime())
                }
            }.also { disc.pending = it }
            try { job.await() } finally {
                if (job.isCompleted && disc.pending === job) disc.pending = null
            }
            if (disc.incomplete) return
        }
    }

    private fun moreReleases(disc: ArtistDiscography, click: () -> Unit): Row? {
        if (disc.next == null || store.offline) return null
        val label = if (disc.incomplete) "Повторить загрузку релизов" else "Загрузить ещё релизы"
        return libraryEntry(Symbol.REPEAT,label) {
            if (android.os.SystemClock.elapsedRealtime() < disc.limitedUntil) toast("Яндекс ограничил запросы. Попробуйте через минуту")
            else click()
        }
    }

    private fun loadArtistShelf(disc: ArtistDiscography, title: String): Unit = loadRows { preview ->
        fun cards() = disc.shelves().firstOrNull { it.title == title }?.cards.orEmpty()
        if (disc.next != null && !store.offline) {
            preview?.invoke(gridRows(cards()) + note("Загружаем дискографию…"))
            extendArtist(disc)
        }
        gridRows(cards()).ifEmpty { listOf(note("В этом разделе пока нет релизов")) } +
            listOfNotNull(moreReleases(disc) { loadArtistShelf(disc,title) })
    }

    private suspend fun resolveLinkedTrack(link: LinkedTrack): Track {
        link.resolved?.let { return it }
        val offline = store.offline || !hasNetwork()
        val track = if (offline) withContext(Dispatchers.IO) {
            store.files.downloaded().firstOrNull { it.id == link.id }
        } else store.online { tracks(listOf(link.id)).firstOrNull { it.id == link.id } }
        if (track == null) throw MusicError(if (offline) "Трек не скачан" else "Трек не найден")
        link.resolved = track
        return track
    }

    private suspend fun linkedTrackRows(link: LinkedTrack): List<Row> {
        val track = resolveLinkedTrack(link)
        return listOf(heading("Трек по ссылке")) + trackRows(listOf(track), PlayContext(name = track.title))
    }

    private fun loadDetails(card: Card) = run {
        val link = route.linkedTrack
        val disc = if (card.kind == Kind.ARTIST) {
            route.artistReleases?.takeIf { it.artist == card.id && it.account == userId }
                ?: ArtistDiscography(card.id,userId).also { route.artistReleases = it }
        } else null
        if (card.kind == Kind.PLAYLIST || (card.kind == Kind.ALBUM && !card.isPodcast) || card.kind == Kind.ARTIST) {
            preloadTrackChips("details:${card.key}")
        }
        loadRows(
        loading = { listOf(Row.Layout { pageHeader(MusicPage(card, emptyList()), context = null) }, Row.Layout { ui.loadingRows() }) }
    ) { showCached ->
        reorderJob?.join()
        val cachedPage: ((MusicPage) -> Unit)? = showCached?.let { display ->
            cached@{ cached ->
                if (link != null && cached.tracks.none { it.id == link.id }) return@cached
                val initial = disc?.seed(cached) ?: cached
                details = initial
                if (card.kind == Kind.PLAYLIST || (card.kind == Kind.ALBUM && !card.isPodcast) || card.kind == Kind.ARTIST) {
                    loadTrackChips("details:${card.key}", cached.tracks)
                }
                display(detailRows(initial))
            }
        }
        val page = try {
            store.details(card, onCached = cachedPage)
        } catch (e: java.io.IOException) {
            if (link == null || (e is MusicError && e.status in setOf(401, 403))) throw e
            if ((e as? MusicError)?.status != 404 && !store.offline && hasNetwork()) throw e
            return@loadRows linkedTrackRows(link)
        }
        if (link != null && page.tracks.none { it.id == link.id }) return@loadRows linkedTrackRows(link)
        val initial = disc?.seed(page) ?: page
        details = initial
        if (card.kind == Kind.PLAYLIST || (card.kind == Kind.ALBUM && !card.isPodcast) || card.kind == Kind.ARTIST) {
            loadTrackChips("details:${card.key}", page.tracks)
        }
        if (disc != null && disc.next != null && !store.offline) {
            showCached?.invoke(detailRows(initial))
            extendArtist(disc)
            val complete = page.copy(shelves = disc.shelves())
            details = complete
            detailRows(complete)
        } else detailRows(initial)
    }
    }

    private fun detailRows(originalPage: MusicPage): List<Row> {
        val page = if (originalPage.card.kind == Kind.ARTIST && originalPage.extraTracks.isNotEmpty()) {
            val local = originalPage.extraTracks.filter { store.personal.hasBundled(it.id) || PersonalSongs.personalId(it.id) }
            originalPage.copy(tracks = (local + originalPage.tracks).distinctBy { it.id },
                extraTracks = originalPage.extraTracks - local.toSet())
        } else originalPage
        val context = PlayContext(page.card.kind.name.lowercase(Locale.ROOT),
            if (page.card.kind == Kind.PLAYLIST) "${page.card.owner}:${page.card.id}" else page.card.id, page.card.title)
        if (page.card.kind != Kind.ARTIST) {
            val own = page.card.takeIf { it.kind == Kind.PLAYLIST && it.owner == userId }
            trackSearchRows(page.tracks, context, own)?.let { return it }
        }
        val displayed = if (page.card.kind == Kind.ARTIST) page.tracks else visibleTracks(page.tracks)
        return buildList {
            add(Row.Layout(cache = true) { pageHeader(page, context) })
            if (page.card.kind != Kind.ARTIST && !reordering && page.tracks.size > 1) {
                add(trackControlsRow(page.tracks, showDownloadedToggle = true))
            }
            if (page.card.kind != Kind.ARTIST && !reordering && hasActiveTrackFilter()) {
                add(filterStatusRow(page.tracks.size, displayed.size))
            }
            page.latestRelease?.let {
                add(heading("Последний релиз"))
                add(shelfRow(listOf(it)))
            }
            if (displayed.isNotEmpty()) {
                val owned = page.card.takeIf { it.kind == Kind.PLAYLIST && it.owner == userId }
                if (page.card.kind == Kind.ARTIST) {
                    add(popularTracksHeader(page.card, page.tracks.size))
                    if (trackChips.isNotEmpty()) add(trackChipsRow())
                    val chipIds = activeChipTracks()
                    if (chipIds != null) {
                        val filtered = page.tracks.filter { it.id in chipIds }
                        addAll(trackRows(filtered, context))
                    } else {
                        addAll(trackRows(page.tracks, context).take(5))
                    }
                } else if (page.card.isPodcast) {
                    add(heading("Выпуски"))
                    addAll(trackRows(displayed, context))
                } else if (page.card.kind == Kind.ALBUM && trackFilter.isBlank() && !onlyDownloaded && trackOrder == TrackOrder.ORIGINAL && selectedTrackChip == null) {
                    val disks = page.disks.takeIf { it.sum() == page.tracks.size } ?: listOf(page.tracks.size)
                    var start = 0
                    disks.forEachIndexed { disk, count ->
                        if(count==0)return@forEachIndexed
                        if (disks.size > 1) add(heading("Диск ${disk + 1}"))
                        repeat(count) { number ->
                            val index = start + number
                            val track = page.tracks[index]
                            add(Row.Music(track, {
                                if (displayedTrack()?.id == track.id && (controlsPc || currentTrack()?.album?.id == track.album?.id)) toggle()
                                else playTracks(page.tracks, index, context)
                            }, { trackMenu(track, anchor = it) }, number + 1))
                        }
                        start += count
                    }
                    add(Row.Layout {
                        ui.column().apply {
                            setPadding(ui.dp(16), ui.dp(14), ui.dp(16), ui.dp(6))
                            page.description?.takeIf(String::isNotBlank)?.let { label ->
                                addView(ui.text(label, 13, ui.palette.muted))
                                addView(ui.space(4))
                            }
                            addView(ui.text("${trackCount(page.tracks.size)} · ${durationSummary(page.tracks.sumOf { it.duration })}",
                                13, ui.palette.muted))
                            if (page.tracks.any { it.alternate && !it.catalog }) {
                                addView(ui.space(6))
                                addView(ui.row().apply {
                                    gravity = Gravity.CENTER_VERTICAL
                                    addView(IconView(this@MainActivity, Symbol.UNLOCK, ui.palette.muted).apply { iconSize = 13 },
                                        LinearLayout.LayoutParams(ui.dp(14), ui.dp(14)).apply { marginEnd = ui.dp(6) })
                                    addView(ui.text("Есть треки без цензуры", 13, ui.palette.muted))
                                })
                            }
                        }
                    })
                } else addAll(trackRows(displayed, context, owned))
            } else if (page.card.kind != Kind.ARTIST) add(Row.Layout {
                val ownPlaylist = page.card.kind == Kind.PLAYLIST && page.card.owner == userId
                when {
                    page.tracks.isNotEmpty() -> ui.pagePlaceholder(Symbol.SEARCH, "Ничего не найдено")
                    ownPlaylist -> ui.pagePlaceholder(Symbol.QUEUE, "В плейлисте пока пусто",
                        "Добавляйте треки через их меню: «Добавить в плейлист».")
                    else -> ui.pagePlaceholder(Symbol.QUEUE, "Здесь пока пусто")
                }
            })
            if (page.card.kind == Kind.ARTIST) {
                add(libraryEntry(Symbol.HEART, "У вас в коллекции") { push(Screen.ARTIST_COLLECTION, page.card) })
                add(libraryEntry(Symbol.WAVE, "Слушали в Волне") { push(Screen.ARTIST_WAVE, page.card) })
            }
            page.shelves.filter { it.cards.isNotEmpty() }.forEach { shelf ->
                if (shelf.cards.all { it.kind == Kind.CONCERT }) {
                    add(heading(shelf.title))
                    addAll(shelf.cards.map(::concertRow))
                } else {
                    val disc = route.artistReleases?.takeIf {
                        page.card.kind == Kind.ARTIST && it.artist == page.card.id && ArtistDiscography.isReleases(shelf.title)
                    }
                    add(if (disc != null) section(shelf.title, "Все") {
                        hideKeyboard()
                        stack.addLast(Route(Screen.SHELF,shelf = shelf).apply { artistReleases = disc })
                        render()
                    } else if (shelf.cards.size > 3 || page.card.kind==Kind.ARTIST && ArtistDiscography.isReleases(shelf.title)) section(shelf.title, "Все") { openShelf(shelf) } else heading(shelf.title))
                    add(shelfRow(shelf.cards))
                }
            }
            if (page.card.kind == Kind.ARTIST) route.artistReleases?.let { disc ->
                moreReleases(disc) {
                    loadRows {
                        extendArtist(disc)
                        val expanded = originalPage.copy(shelves = disc.shelves())
                        details = expanded
                        detailRows(expanded)
                    }
                }?.let { add(it) }
            }
            if (page.card.kind == Kind.ARTIST && page.extraTracks.isNotEmpty()) {
                add(if (page.extraTracks.size > 5) section("Ещё треки", "Все") { push(Screen.ARTIST_TRACKS, page.card) } else heading("Ещё треки"))
                addAll(trackRows(page.extraTracks, context).take(5))
            }
            if (page.card.kind == Kind.ARTIST) page.description?.takeIf(String::isNotBlank)?.let { about ->
                add(heading("Об исполнителе"))
                add(Row.Layout {
                    var expanded = false
                    lateinit var bio: TextView
                    lateinit var more: TextView
                    ui.column().apply {
                        setPadding(ui.dp(16), ui.dp(4), ui.dp(16), ui.dp(14))
                        bio = ui.text(about, 15, ColorUtils.setAlphaComponent(ui.palette.text, 196)).apply {
                            maxLines = 3
                            ellipsize = android.text.TextUtils.TruncateAt.END
                            setLineSpacing(ui.dp(2).toFloat(), 1f)
                        }
                        more = ui.text("Читать дальше", 15, ui.palette.accentText, bold = true).apply {
                            setPadding(0, ui.dp(8), 0, 0)
                            visibility = View.GONE
                        }
                        addView(bio, ui.full())
                        addView(more)
                        bio.post {
                            val truncated = bio.layout?.let { layout ->
                                layout.lineCount > 0 && layout.getEllipsisCount(layout.lineCount - 1) > 0
                            } == true
                            if (truncated && !expanded) more.visibility = View.VISIBLE
                        }
                        background = ui.touch()
                        setOnClickListener {
                            if (more.visibility != View.VISIBLE && !expanded) return@setOnClickListener
                            expanded = !expanded
                            bio.maxLines = if (expanded) Int.MAX_VALUE else 3
                            bio.ellipsize = if (expanded) null else android.text.TextUtils.TruncateAt.END
                            more.text = if (expanded) "Свернуть" else "Читать дальше"
                            more.visibility = View.VISIBLE
                        }
                    }
                })
            }
        }
    }

    private fun pageHeader(page: MusicPage, context: PlayContext?): View = ui.column().apply {
        val card = page.card
        val artist = card.kind == Kind.ARTIST
        val gradient = SmoothGradientDrawable(ui.palette.panel, ui.palette.background)
        background = gradient
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(10))
        val w = resources.configuration.screenWidthDp
        val h = resources.configuration.screenHeightDp
        val book = isBookWindow(w,h)
        val horizontal = book && w >= 552 && w * 10 >= h * 11
        if (horizontal) {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val portraitSize = (h - 446).coerceIn(122, if (book) 164 else 190)
        val size = when {
            horizontal -> (h * .26f).toInt().coerceIn(112, 166)
            else -> minOf(if (artist) portraitSize else 168, w - 60).coerceAtLeast(100)
        }
        val aura = if (artist) SignalArt(this@MainActivity).apply {
            alpha = .86f
            hasTrack = true
            observePlayback { playing = controller?.isPlaying == true }
        } else null
        val portrait = ui.art(card.cover, 800, artist, 18) { tone ->
            aura?.coverTone(tone)
            val top = when {
                artist -> ui.palette.background
                ui.palette.light -> ColorUtils.blendARGB(tone, ui.palette.background, .70f)
                else -> tone
            }
            gradient.setColors(top, ui.palette.background)
            if (route.card?.key == card.key) {
                detailTone = top
                updateDetailChrome()
            }
        }.apply {
            elevation = ui.dp(11).toFloat()
            if (artist) {
                contentDescription="Фотографии исполнителя"
                importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_YES
                setOnClickListener { showArtistGallery(card) }
            }
            if (context != null && card.kind == Kind.PLAYLIST && card.owner == userId) {
                contentDescription = "Сменить обложку"
                setOnClickListener { mediaPickerPlaylist = card; playlistCoverDocument.launch("image/*") }
                isFocusable = true
                pressFeedback(.96f)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            }
        }
        val imageWidth = if (horizontal) (w * .36f).toInt().coerceAtMost(350) else minOf(w - 32, 490)
        val frame = FrameLayout(this@MainActivity).apply {
            clipChildren = false
            if (aura != null) addView(aura, FrameLayout.LayoutParams(-1, -1))
            addView(portrait, FrameLayout.LayoutParams(ui.dp(size), ui.dp(size), Gravity.CENTER))
        }
        addView(frame, LinearLayout.LayoutParams(ui.dp(imageWidth), ui.dp(size + if (artist) 34 else 0)))
        val info = if (horizontal) ui.column().also {
            it.gravity = Gravity.CENTER_HORIZONTAL
            addView(it, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = ui.dp(12) })
        } else this
        bindPageInfo(info, page, context, artist, horizontal)
    }

    private fun bindPageInfo(info: LinearLayout, page: MusicPage, context: PlayContext?, artist: Boolean, horizontal: Boolean) {
        val card = page.card
        with(info) {
            if (!horizontal) addView(ui.space(if (artist) 4 else 14))
            val kind = when (card.releaseType) {
                "single" -> "Сингл"
                "ep" -> "EP"
                "compilation" -> "Сборник"
                "podcast" -> "Подкаст"
                else -> card.kind.label
            }
            addView(ui.text(kind.uppercase(Locale.forLanguageTag("ru")), 11, ui.palette.muted, bold = true).apply {
                gravity = Gravity.CENTER
                letterSpacing = .09f
            })
            addView(ui.space(6))
            addView(ui.text(card.title, if (horizontal) 24 else if (artist) 30 else 26, bold = true).apply {
                id = DETAIL_HEADER_TITLE
                if (artist || card.kind == Kind.ALBUM) typeface = ui.display
                gravity = Gravity.CENTER
                maxLines = 3
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            if (card.kind != Kind.PLAYLIST && card.subtitle.isNotBlank() && !(artist && card.subtitle == "Исполнитель")) {
                addView(ui.space(6))
                val mainArtist = if (card.kind == Kind.ALBUM) {
                    page.tracks.firstOrNull()?.artists?.firstOrNull { it.id.isNotBlank() && card.subtitle.contains(it.title, ignoreCase = true) }
                } else null
                addView(ui.text(card.subtitle, 15, ui.palette.muted, bold = true).apply {
                    if (artist) {
                        typeface = ui.strong
                        fontFeatureSettings = "tnum"
                    }
                    gravity = Gravity.CENTER
                    if (mainArtist != null) {
                        background = ui.touch()
                        pressFeedback(.96f)
                        setOnClickListener { openCard(mainArtist) }
                    }
                })
            }
            if (!artist && context == null) {
                addView(ui.space(6))
                addView(ui.loadingShape(), LinearLayout.LayoutParams(ui.dp(102), ui.dp(13)))
            } else if (!artist && page.tracks.isNotEmpty()) {
                val parts = buildList {
                    if (card.kind == Kind.PLAYLIST && card.owner != userId && card.subtitle.isNotBlank() && card.subtitle != "Плейлист") add(card.subtitle)
                    add(trackCount(page.tracks.size, episodes = card.isPodcast))
                    if (card.kind != Kind.ALBUM) add(durationSummary(page.tracks.sumOf { it.duration }))
                }
                addView(ui.space(6))
                addView(ui.text(parts.joinToString(" · "), 13, ui.palette.muted).apply { gravity = Gravity.CENTER })
            }
            page.description?.takeIf { !artist && it.isNotBlank() }?.let { addView(ui.text(it, 14, ui.palette.muted).apply {
                maxLines = 3
                gravity = Gravity.CENTER
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(0, ui.dp(4), 0, 0)
            }) }
            addView(ui.space(14))
            val readyContext = context ?: run {
                addView(ui.loadingTrackControls(), ui.full())
                return
            }
            addView(ui.row().apply {
                gravity = Gravity.CENTER
                if (artist) {
                    val liked = card.key in store.savedCards.value
                    addView(roundIcon(if (liked) Symbol.HEART_FILLED else Symbol.HEART, if (liked) "Убрать из коллекции" else "В коллекцию",
                        if (liked) ui.palette.accent else ui.palette.text) { action { store.save(card) } })
                    gap(this, 14)
                    addView(playPill({ activeChipTracks()?.let { ids -> page.tracks.filter { it.id in ids } } ?: page.tracks }, readyContext))
                    gap(this, 14)
                    addView(roundIcon(Symbol.WAVE, "Волна исполнителя") { startWave(listOf("artist:${card.id}"), card.title) })
                } else addTrackControls(this, page.tracks, readyContext) { visibleTracks(page.tracks) }
            }, ui.full())
        }
    }

    private fun updateHeaderTitle(current: Route, page: android.widget.AbsListView, first: Int) {
        val title = toolbarTitle ?: return
        val caption = when (current.screen) {
            Screen.DETAILS -> details?.card?.title ?: current.card?.title.orEmpty()
            Screen.ARTIST_TRACKS -> current.card?.title.orEmpty().ifBlank { current.screen.label }
            else -> current.screen.label
        }
        if (title.text != caption) title.text = caption
        val header = page.getChildAt(0)
        val heading = header?.findViewById<TextView>(DETAIL_HEADER_TITLE)
        val alpha = when {
            first > 0 -> 1f
            heading == null -> 0f
            else -> {
                var bottom = header.top + heading.bottom
                var ancestor = heading.parent as? View
                while (ancestor != null && ancestor !== header) {
                    bottom += ancestor.top - ancestor.scrollY
                    ancestor = ancestor.parent as? View
                }
                val range = ui.dp(34)
                if (playbackMotion.enabled) (1f - bottom.toFloat() / range).coerceIn(0f, 1f)
                else if (bottom <= 0) 1f else 0f
            }
        }
        title.alpha = alpha
        title.importantForAccessibility = if (alpha >= .5f) View.IMPORTANT_FOR_ACCESSIBILITY_YES else View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private fun updateDetailChrome() {
        val bar = detailToolbar ?: return
        val list = list ?: return
        val offset = -(list.getChildAt(0)?.top ?: 0)
        val blend = if (list.firstVisiblePosition > 0) 1f else (offset.toFloat() / ui.dp(132)).coerceIn(0f, 1f)
        val background = ui.palette.background
        val color = if (filterBar != null) background
            else androidx.core.graphics.ColorUtils.blendARGB(detailTone ?: background, background, blend)
        if (detailChrome == color) return
        detailChrome = color
        bar.setBackgroundColor(color)
        updateSystemBars()
    }

    private fun downloads() {
        val running = store.files.status.value.values.toList()
        downloadRows = running.map { it.track.id to it.error }
        val saved = store.files.downloaded()
        preloadTrackChips("downloads")
        loadTrackChips("downloads", saved)
        val diskKey = saved.size to store.files.revision.value
        if (saved.isEmpty()) {
            downloadsDiskBytes = 0L
            downloadsDiskKey = diskKey
        } else if (downloadsDiskKey != diskKey) {
            downloadsDiskKey = diskKey
            downloadsDiskJob?.cancel()
            downloadsDiskJob = action(onError = {}) {
                val total = store.files.diskUsage().sumOf { it.second }
                downloadsDiskBytes = total
                if (route.screen == Screen.DOWNLOADS) downloads()
            }
        }
        val downloadContext = PlayContext(name = Screen.DOWNLOADS.label)
        trackSearchRows(saved, downloadContext)?.let { results ->
            rows(results, keepScroll = true)
            return
        }
        rows(buildList {
            add(Row.Layout { listHeader(saved, downloadContext, Symbol.DOWNLOAD, diskBytes = downloadsDiskBytes) })
            add(trackControlsRow(saved, showDownloadedToggle = false))
            if (running.isNotEmpty()) {
                val paused = store.files.paused.value
                val active = running.any { it.error == null }
                val failed = running.filter { it.error != null }
                val label = when {
                    !active -> "Не удалось скачать"
                    paused -> "На паузе"
                    else -> store.files.networkWait.value?.label ?: "Скачивание"
                }
                add(when {
                    active -> section(label, if (paused) "Продолжить" else "Пауза") { store.files.setPaused(!paused) }
                    failed.isNotEmpty() -> section(label, "Повторить все") { action { store.files.enqueue(failed.map { it.track }) } }
                    else -> heading(label)
                })
                running.forEach { state ->
                    add(Row.Layout {
                        val latest = store.files.status.value[state.track.id] ?: state
                        shortcut(if (state.error == null) Symbol.DOWNLOAD else Symbol.REPEAT, state.track.title,
                            downloadLabel(latest), subtitleTag = DOWNLOAD_PROGRESS) {
                            if (state.error != null) action { store.files.enqueue(listOf(state.track)) }
                        }.make().apply { tag = state.track.id }
                    })
                }
                if (active && failed.isNotEmpty()) add(shortcut(Symbol.REPEAT, "Повторить ошибки") {
                    action { store.files.enqueue(failed.map { it.track }) }
                })
                if (active) add(shortcut(Symbol.CLOSE, "Отменить загрузки") { store.files.cancelDownloads() })
            }
            if (saved.isEmpty() && running.isEmpty()) add(Row.Layout {
                ui.pagePlaceholder(Symbol.DOWNLOAD_CIRCLE, "Пока ничего не скачано",
                    "Выберите «Скачать» в меню трека, чтобы слушать его без интернета.")
            })
            else {
                val displayed = visibleTracks(saved)
                if (hasActiveTrackFilter()) add(filterStatusRow(saved.size, displayed.size))
                if (displayed.isEmpty() && saved.isNotEmpty()) add(Row.Layout {
                    ui.pagePlaceholder(Symbol.SEARCH, "Ничего не найдено")
                })
                else addAll(trackRows(displayed, downloadContext))
            }
        }, keepScroll = true)
    }

    private fun downloadLabel(state: DownloadStatus) =
        state.error ?: state.percent?.let { "Скачивается · $it%" } ?: "В очереди"

    private fun updateDownloadRows() {
        val states = store.files.status.value
        if (downloadRows != states.values.map { it.track.id to it.error }) {
            downloads()
            return
        }
        val page = list ?: return
        for (index in 0 until page.childCount) {
            val row = page.getChildAt(index)
            val id = row.tag as? String ?: continue
            val state = states[id] ?: continue
            val label = row.findViewWithTag<TextView>(DOWNLOAD_PROGRESS) ?: continue
            val text = downloadLabel(state)
            if (label.text != text) label.text = text
        }
    }

    private fun listRows(data: TrackList): List<Row> = trackSearchRows(data.tracks, data.context) ?: buildList {
        add(Row.Layout { listHeader(data.tracks, data.context, data.art, data.card, diskBytes = data.diskBytes) })
        if (!reordering) {
            add(trackControlsRow(data.tracks, showDownloadedToggle = route.screen != Screen.DOWNLOADS))
        }
        val visible = visibleTracks(data.tracks)
        if (hasActiveTrackFilter()) {
            add(filterStatusRow(data.tracks.size, visible.size))
        }
        if (visible.isEmpty()) add(Row.Layout {
            if (data.tracks.isEmpty()) ui.pagePlaceholder(Symbol.QUEUE, "Здесь пока пусто")
            else ui.pagePlaceholder(Symbol.SEARCH, "Ничего не найдено")
        })
        else {
            val rows = trackRows(visible, data.context)
            var lastDate: String? = null
            rows.forEach { row ->
                val date = row.track.historyDate
                if (route.screen == Screen.HISTORY && trackOrder == TrackOrder.ORIGINAL && date != null && date != lastDate) {
                    add(heading(historyDate(date)))
                    lastDate = date
                }
                add(row)
            }
        }
    }

    private fun historyDate(value: String): String {
        val date = optional { java.time.LocalDate.parse(value) } ?: return value
        val today = java.time.LocalDate.now()
        if (date == today) return "Сегодня"
        if (date == today.minusDays(1)) return "Вчера"
        val format = java.time.format.DateTimeFormatter.ofPattern(if (date.year == today.year) "d MMMM" else "d MMMM yyyy",
            Locale.forLanguageTag("ru"))
        return date.format(format)
    }

    private fun activeChipTracks(): Set<String>? =
        selectedTrackChip?.let { id -> trackChips.firstOrNull { it.id == id }?.trackIds }

    private fun hasActiveTrackFilter(): Boolean =
        trackFilter.isNotBlank() || onlyDownloaded || selectedTrackChip != null || trackOrder != TrackOrder.ORIGINAL

    private fun clearTrackFilter() {
        trackOrder = TrackOrder.ORIGINAL
        onlyDownloaded = false
        selectedTrackChip = null
        if (filterBar != null) hideTrackFilter()
        else {
            trackFilter = ""
            updateTrackFilter()
        }
    }

    private fun filterStatusRow(total: Int, visible: Int): Row.Layout = Row.Layout {
        val filtered = onlyDownloaded || selectedTrackChip != null || trackFilter.isNotBlank()
        val label = if (filtered) "Показано $visible из $total" else "Сортировка: ${trackOrder.label}"
        ui.column().apply {
            setPadding(ui.dp(16), 0, ui.dp(16), ui.dp(8))
            addView(ui.row().apply {
                setPadding(ui.dp(12), ui.dp(8), ui.dp(12), ui.dp(8))
                background = ui.shape(ui.palette.panel, 12)
                addView(ui.line(label, 13, ui.palette.muted).apply {
                    fontFeatureSettings = "tnum"
                }, ui.weight())
                addView(ui.text(if (filtered) "Сбросить фильтр" else "Сбросить порядок", 13, ui.palette.accentText, bold = true).apply {
                    minHeight = ui.dp(48)
                    gravity = Gravity.CENTER
                    setPadding(ui.dp(10), ui.dp(2), 0, ui.dp(2))
                    background = ui.touch()
                    isFocusable = true
                    setOnClickListener { clearTrackFilter() }
                })
            }, ui.full())
        }
    }

    private fun chooseTrackOrder(all: List<Track>) {
        val hasDates = all.any { item -> item.addedAt != null }
        val choices = TrackOrder.entries.filter { it !in setOf(TrackOrder.RECENT, TrackOrder.OLDEST) || hasDates }
        val currentIdx = choices.indexOf(trackOrder).coerceAtLeast(0)
        choose("Сортировка", choices.map { it.label }, currentIdx) {
            trackOrder = choices[it]
            updateTrackFilter()
        }
    }

    private fun trackControlsRow(allTracks: List<Track>, showDownloadedToggle: Boolean = true): Row.Layout = Row.Layout {
        val sortActive = trackOrder != TrackOrder.ORIGINAL
        val buttons = mutableListOf<View>()
        fun pill(icon: Symbol?, label: String, active: Boolean, iconSizeDp: Int = 12, click: () -> Unit): View {
            val fg = if (active) Color.BLACK else ui.palette.text
            return ui.row().apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = ui.dp(32)
                setPadding(ui.dp(12), 0, ui.dp(12), 0)
                background = ui.glassTouch(16, active = active)
                pressFeedback(.95f)
                isFocusable = true
                if (icon != null) {
                    addView(IconView(this@MainActivity, icon, fg).apply { iconSize = iconSizeDp },
                        LinearLayout.LayoutParams(ui.dp(iconSizeDp + 1), ui.dp(iconSizeDp + 1)).apply { marginEnd = ui.dp(5) })
                }
                addView(ui.line(label, 13, fg, bold = true))
                setOnClickListener { click() }
            }.apply {
                layoutParams = LinearLayout.LayoutParams(-2, ui.dp(32))
            }
        }
        buttons += pill(Symbol.SORT, if (sortActive) trackOrder.label else "Порядок", sortActive, iconSizeDp = 11) {
            chooseTrackOrder(allTracks)
        }
        if (showDownloadedToggle) {
            buttons += pill(Symbol.DOWNLOAD_CIRCLE, "Скачанные", onlyDownloaded, iconSizeDp = 12) {
                onlyDownloaded = !onlyDownloaded
                updateTrackFilter()
            }
        }
        val activeChipIndexStart = buttons.size
        trackChips.forEach { filter ->
            buttons += pill(null, filter.name, selectedTrackChip == filter.id) {
                selectedTrackChip = if (selectedTrackChip == filter.id) null else filter.id
                updateTrackFilter()
            }
        }
        val selectedIdx = selectedTrackChip?.let { id ->
            trackChips.indexOfFirst { it.id == id }.takeIf { it >= 0 }?.let { activeChipIndexStart + it }
        }
        horizontal(buttons).apply {
            setPadding(0, ui.dp(2), 0, ui.dp(8))
            if (selectedIdx != null) addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                val chip = buttons.getOrNull(selectedIdx) ?: return@addOnLayoutChangeListener
                if (chip.right > scrollX + width || chip.left < scrollX) {
                    scrollTo((chip.left - ui.dp(16)).coerceAtLeast(0), 0)
                }
            }
        }
    }

    private fun preloadTrackChips(key: String) {
        if (trackChips.isEmpty()) {
            val cached = store.cachedTrackFiltersInMemory(key).orEmpty()
            if (cached.isNotEmpty()) {
                trackChips = cached
                if (selectedTrackChip != null && cached.none { it.id == selectedTrackChip }) {
                    selectedTrackChip = null
                }
            }
        }
    }

    private fun loadTrackChips(key: String, tracks: List<Track>) {
        val ids = tracks.asSequence().map { it.id }.filter { it.isNotBlank() && it.all(Char::isDigit) }.distinct().toList()
        val cacheKey = "$key:${ids.size}:${ids.firstOrNull().orEmpty()}:${ids.lastOrNull().orEmpty()}"
        if (trackChipsKey == cacheKey) return
        trackChipsKey = cacheKey
        trackChipsJob?.cancel()
        if (ids.size < 4) {
            trackChips = emptyList()
            selectedTrackChip = null
            return
        }
        val cached = trackChipsCache[cacheKey] ?: store.cachedTrackFiltersInMemory(key)
        if (cached != null) {
            trackChipsCache[cacheKey] = cached
            trackChips = cached
            if (selectedTrackChip != null && cached.none { it.id == selectedTrackChip }) selectedTrackChip = null
        }
        val offlineOrDisconnected = store.offline || !hasNetwork()
        if (cached != null && offlineOrDisconnected) return
        trackChipsJob = lifecycleScope.launch {
            if (cached == null) {
                val disk = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    store.cachedTrackFilters(key)
                }
                if (disk != null && trackChipsKey == cacheKey) {
                    trackChipsCache[cacheKey] = disk
                    val changedDisk = disk != trackChips
                    trackChips = disk
                    if (selectedTrackChip != null && disk.none { it.id == selectedTrackChip }) selectedTrackChip = null
                    if (changedDisk) updateTrackFilter()
                }
            }
            if (offlineOrDisconnected) return@launch
            val loaded = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                optional { store.online { trackFilters(ids) } }
            } ?: return@launch
            if (trackChipsKey != cacheKey) return@launch
            val changed = loaded != trackChips
            trackChipsCache[cacheKey] = loaded
            store.saveTrackFilters(key, loaded)
            trackChips = loaded
            if (selectedTrackChip != null && loaded.none { it.id == selectedTrackChip }) selectedTrackChip = null
            if (changed) updateTrackFilter()
        }
    }

    private fun trackChipsRow(): Row.Layout = Row.Layout {
        val current = selectedTrackChip
        val buttons = mutableListOf<View>()
        buttons += ui.chip("Всё", active = current == null) {
            if (selectedTrackChip != null) {
                selectedTrackChip = null
                updateTrackFilter()
            }
        }
        trackChips.forEach { filter ->
            buttons += ui.chip(filter.name, active = current == filter.id) {
                selectedTrackChip = if (selectedTrackChip == filter.id) null else filter.id
                updateTrackFilter()
            }
        }
        val activeIndex = if (current == null) 0 else (trackChips.indexOfFirst { it.id == current } + 1).coerceAtLeast(0)
        horizontal(buttons).apply {
            setPadding(0, ui.dp(2), 0, ui.dp(4))
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                val chip = buttons.getOrNull(activeIndex) ?: return@addOnLayoutChangeListener
                if (chip.right > scrollX + width || chip.left < scrollX) {
                    scrollTo((chip.left - ui.dp(16)).coerceAtLeast(0), 0)
                }
            }
        }
    }

    private fun visibleTracks(tracks: List<Track>): List<Track> {
        val query = TrackListQuery(trackFilter)
        val chipTracks = activeChipTracks()
        if (query.empty && !onlyDownloaded && chipTracks == null && trackOrder == TrackOrder.ORIGINAL) {
            return tracks
        }
        val filtered = if (query.empty && !onlyDownloaded && chipTracks == null) tracks else tracks.filter { track ->
            (!onlyDownloaded || store.files.has(track)) &&
                (chipTracks == null || track.id in chipTracks) &&
                (query.empty || query.matches(track.title, track.artistText))
        }
        return when (trackOrder) {
            TrackOrder.ORIGINAL -> filtered
            TrackOrder.TITLE -> filtered.sortedWith(compareBy(ruCollator) { it.title })
            TrackOrder.ARTIST -> filtered.sortedWith(compareBy(ruCollator) { it.artistText })
            TrackOrder.RECENT -> filtered.sortedWith(compareBy<Track> { it.addedAt == null }.thenByDescending { it.addedAt ?: Long.MIN_VALUE })
            TrackOrder.OLDEST -> filtered.sortedWith(compareBy<Track> { it.addedAt == null }.thenBy { it.addedAt ?: Long.MAX_VALUE })
        }
    }

    private fun updateTrackFilter() {
        when (route.screen) {
            Screen.DOWNLOADS -> downloads()
            Screen.DETAILS -> details?.let { rows(detailRows(it), keepScroll = true) }
            else -> trackList?.let { rows(listRows(it), keepScroll = true) }
        }
    }

    private fun popularTracksHeader(artist: Card, count: Int) = Row.Layout {
        ui.row().apply {
            setPadding(ui.dp(16), ui.dp(14), ui.dp(8), ui.dp(5))
            addView(ui.text("Популярные треки", 21, bold = true), ui.weight())
            if (TrackListQuery.useful(count)) {
                addView(ui.icon(Symbol.SEARCH, "Найти трек исполнителя") {
                    // Open the full artist list, not just the five preview rows.
                    push(Screen.ARTIST_TRACKS, artist)
                    route.returnToArtist = true
                    showTrackFilter()
                }.apply { iconSize = 18 })
            }
            addView(ui.line("Все", 14, ui.palette.accentText, bold = true).apply {
                setPadding(ui.dp(8), 0, ui.dp(8), 0)
                minimumWidth = ui.dp(48)
                minimumHeight = ui.dp(48)
                gravity = Gravity.CENTER
                background = ui.touch()
                isFocusable = true
                setOnClickListener { push(Screen.ARTIST_TRACKS, artist) }
            })
        }
    }

    private fun trackSearchButton() =
        ui.glassCircleIcon(Symbol.SEARCH, "Найти трек", sizeDp = 40, iconDp = 18) {
            showTrackFilter()
        }.apply {
            visibility = View.GONE // Wait for the actual list, including cached pages.
            layoutParams = LinearLayout.LayoutParams(ui.dp(40), ui.dp(40)).apply { marginEnd = ui.dp(6) }
            filterLauncher = this
        }

    private fun trackSearchRows(all: List<Track>, context: PlayContext, owned: Card? = null): List<Row>? {
        val useful = TrackListQuery.useful(all.size) && !reordering
        filterLauncher?.visibility = if (useful) View.VISIBLE else View.GONE
        if (filterBar == null) return null
        if (!useful) {
            hideTrackFilter(refresh = false)
            return null
        }
        val matches = visibleTracks(all)
        val scope = route.card?.title?.takeIf { it.isNotBlank() } ?: route.screen.label
        return buildList {
            add(Row.Layout {
                ui.row().apply {
                    setPadding(ui.dp(16), ui.dp(10), ui.dp(16), ui.dp(12))
                    addView(ui.line(scope, 16, bold = true), ui.weight())
                    addView(ui.line("${matches.size} из ${all.size}", 13, ui.palette.accentText, bold = true).apply {
                        setPadding(ui.dp(10), 0, 0, 0)
                        fontFeatureSettings = "tnum"
                    })
                }
            })
            if (onlyDownloaded || selectedTrackChip != null) {
                add(trackControlsRow(all, showDownloadedToggle = route.screen != Screen.DOWNLOADS))
            }
            if (matches.isEmpty()) add(Row.Layout {
                ui.pagePlaceholder(Symbol.SEARCH, "Ничего не найдено", "Попробуйте другое название или имя исполнителя.")
            })
            else addAll(trackRows(matches, context, owned))
        }
    }

    private fun showTrackFilter(focus: Boolean = true) {
        if (filterBar != null || reordering) return
        val toolbar = filterLauncher?.parent as? View ?: return
        val page = route
        if (focus) page.beforeFilter = listPosition()
        val field = EditText(this).apply {
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            hint = when {
                page.card?.isPodcast == true -> "Название выпуска"
                resources.configuration.screenWidthDp < 350 || resources.configuration.fontScale > 1.2f -> "Найти трек"
                else -> "Трек или исполнитель"
            }
            typeface = ui.regular
            textSize = 16f
            setTextColor(ui.palette.text)
            setHintTextColor(ui.palette.muted)
            setPadding(0, 0, 0, 0)
            background = null
            setText(trackFilter)
            setSelection(length())
            setOnEditorActionListener { _, id, event ->
                if (id == EditorInfo.IME_ACTION_SEARCH ||
                    (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)) {
                    hideKeyboard()
                    true
                } else false
            }
        }
        fun edit() {
            field.requestFocus()
            field.post {
                if (filterField === field && field.isAttachedToWindow && field.hasFocus()) {
                    getSystemService(InputMethodManager::class.java).showSoftInput(field, InputMethodManager.SHOW_IMPLICIT)
                }
            }
        }
        val clear = ui.icon(Symbol.CLOSE, "Очистить запрос", ui.palette.muted) {
            field.text.clear()
            edit()
        }.apply {
            iconSize = 16
            visibility = if (trackFilter.isEmpty()) View.GONE else View.VISIBLE
        }
        field.doAfterTextChanged { value ->
            if (filterField !== field || route !== page) return@doAfterTextChanged
            trackFilter = value.toString()
            clear.visibility = if (trackFilter.isEmpty()) View.GONE else View.VISIBLE
            // Typing narrows the list. Never leave the first match above the viewport.
            restorePosition = TrackListPosition(0, 0, null)
            updateTrackFilter()
        }
        val bar = ui.row().apply {
            setPadding(ui.dp(4), 0, ui.dp(14), 0)
            addView(ui.icon(Symbol.BACK, "Закрыть поиск") { closeTrackSearch() }.apply { iconSize = 19 })
            addView(ui.row().apply {
                background = ui.shape(ui.palette.panel, 12)
                addView(IconView(this@MainActivity, Symbol.SEARCH, ui.palette.muted).apply { iconSize = 17 },
                    LinearLayout.LayoutParams(ui.dp(40), -1))
                addView(field, LinearLayout.LayoutParams(0, -1, 1f))
                addView(clear, LinearLayout.LayoutParams(ui.dp(44), -1))
            }, LinearLayout.LayoutParams(0, ui.dp(46), 1f))
        }
        toolbar.visibility = View.GONE
        filterField = field
        filterBar = bar
        content.addView(bar, 0, ui.full(56))
        updateDetailChrome()
        if (focus) {
            restorePosition = TrackListPosition(0, 0, null)
            updateTrackFilter()
            if (filterField === field) edit()
        }
    }

    private fun closeTrackSearch() {
        if (route.returnToArtist && stack.size > 1) {
            hideKeyboard()
            stack.removeLast()
            render()
        } else hideTrackFilter()
    }

    private fun hideTrackFilter(refresh: Boolean = true) {
        hideKeyboard()
        filterBar?.let(content::removeView)
        (filterLauncher?.parent as? View)?.visibility = View.VISIBLE
        filterBar = null
        filterField = null
        trackFilter = ""
        restorePosition = route.beforeFilter ?: TrackListPosition(0, 0, null)
        route.beforeFilter = null
        route.returnToArtist = false
        updateDetailChrome()
        if (refresh) updateTrackFilter()
    }

    private fun trackListMenu(page: MusicPage? = null, anchor: View) {
        val all = page?.tracks ?: trackList?.tracks ?: store.files.downloaded().takeIf { route.screen == Screen.DOWNLOADS }.orEmpty()
        val options = buildList {
            if (all.isNotEmpty() && route.screen != Screen.DOWNLOADS) add(MenuAction("Скачать всё", Symbol.DOWNLOAD) {
                action { store.files.enqueue(all); toast("Загрузки добавлены") }
            })
            if (store.files.status.value.values.any { it.error == null }) add(MenuAction("Отменить загрузки", Symbol.CLOSE) {
                store.files.cancelDownloads()
                toast("Загрузки отменены")
            })
            if (all.isNotEmpty()) add(MenuAction("Экспортировать списком", Symbol.SHARE) {
                getSystemService(android.content.ClipboardManager::class.java)
                    .setPrimaryClip(android.content.ClipData.newPlainText(route.card?.title ?: route.screen.label,
                        all.joinToString("\n") { "${it.artistText} — ${it.title}" }))
                toast("Список скопирован")
            })
            if (route.screen == Screen.LIKES) add(MenuAction(if (store.autoDownload()) "Выключить автоскачивание" else "Скачивать новые лайки", Symbol.REPEAT) {
                store.setAutoDownload(enabled = !store.autoDownload())
            })
            if (route.screen == Screen.LIKES) add(MenuAction("Отправить аудио в Яндекс", Symbol.ARROW_UP) { uploadTo(null) })
            if (all.isNotEmpty()) add(MenuAction(if (selecting) "Закончить выбор" else "Выбрать треки", Symbol.CHECK_CIRCLE) {
                if (selecting) endSelection() else {
                    selecting = true
                    refreshRows()
                    updateSelectionBar()
                }
            })
            add(MenuAction("Сортировка · ${trackOrder.label}", Symbol.FILTER) {
                chooseTrackOrder(all)
            })
            if (route.screen != Screen.DOWNLOADS) add(MenuAction(if (onlyDownloaded) "Показать все треки" else "Только скачанные", Symbol.DOWNLOAD) {
                onlyDownloaded = !onlyDownloaded
                updateTrackFilter()
            })
        }
        actionMenu(anchor, options)
    }

    private fun selectedSource(): List<Track> = visibleTracks(
        details?.tracks ?: trackList?.tracks ?: store.files.downloaded().takeIf { route.screen == Screen.DOWNLOADS }.orEmpty()
    )

    private fun endSelection() {
        selecting = false
        selectedTracks.clear()
        updateSelectionBar()
        refreshRows()
    }

    private fun toggleSelected(track: Track) {
        if (!selectedTracks.add(track.id)) selectedTracks.remove(track.id)
        refreshRows()
        updateSelectionBar()
    }

    private fun updateSelectionBar() {
        val bar = selectionBar ?: return
        bar.visibility = if (selecting) View.VISIBLE else View.GONE
        updateDockInsets()
        bar.removeAllViews()
        if (!selecting) return
        val visible = selectedSource()
        val selected = visible.filter { it.id in selectedTracks }.distinctBy { it.id }
        fun button(symbol: Symbol, text: String, enabled: Boolean = true, click: () -> Unit) {
            val item = ui.column().apply {
                gravity = Gravity.CENTER
                background = ui.touch()
                addView(IconView(this@MainActivity, symbol, ui.palette.text).apply { iconSize = 21 },
                    LinearLayout.LayoutParams(ui.dp(24), ui.dp(24)))
                addView(ui.space(4))
                addView(ui.line(text, 10, bold = true))
                setOnClickListener { click() }
                isEnabled = enabled
                alpha = if (enabled) 1f else .4f
                isFocusable = true
                contentDescription = text
            }
            bar.addView(item, LinearLayout.LayoutParams(0, -1, 1f))
        }
        button(Symbol.CHECK, "${selected.size} · Все", visible.isNotEmpty()) {
            if (visible.all { it.id in selectedTracks }) selectedTracks.clear()
            else selectedTracks.addAll(visible.map { it.id })
            refreshRows()
            updateSelectionBar()
        }
        val removingDownloads = route.screen == Screen.DOWNLOADS
        button(if (removingDownloads) Symbol.TRASH else Symbol.DOWNLOAD, if (removingDownloads) "Удалить" else "Скачать", selected.isNotEmpty()) {
            if (removingDownloads) confirm("Удалить выбранные загрузки?", "Удалить") {
                action { selected.forEach { store.files.remove(it) }; endSelection() }
            } else action { store.files.enqueue(selected); endSelection() }
        }
        button(Symbol.PLAYLIST_ADD, "В плейлист", selected.isNotEmpty()) { pickPlaylist(selected, ::endSelection) }
        button(Symbol.QUEUE_NEXT, "Далее", selected.isNotEmpty()) { enqueue(selected, next = true); endSelection() }
        val own = details?.card?.takeIf { it.kind == Kind.PLAYLIST && it.owner == userId }
        if (own != null) button(Symbol.MINUS_CIRCLE, "Убрать", selected.isNotEmpty()) {
            action {
                store.editPlaylistTracks(own, selected, remove = true)
                endSelection()
                if (route.card?.key == own.key) loadDetails(own)
            }
        } else button(Symbol.CLOSE, "Готово", click = ::endSelection)
    }

    private fun listHeader(
        tracks: List<Track>,
        context: PlayContext,
        symbol: Symbol?,
        card: Card? = null,
        loading: Boolean = false,
        diskBytes: Long? = null,
    ) = ui.column().apply {
        val screen = route.screen
        val isSystemList = screen in setOf(Screen.PERSONAL, Screen.LIKES, Screen.DOWNLOADS, Screen.HISTORY, Screen.DISLIKES)
        val kindLabel = when (screen) {
            Screen.PERSONAL -> "На устройстве"
            Screen.LIKES -> "Плейлист"
            Screen.DOWNLOADS -> "На устройстве"
            Screen.HISTORY -> "Вы слушали"
            Screen.DISLIKES -> "Скрыто из рекомендаций"
            Screen.ARTIST_TRACKS -> "Все треки"
            Screen.ARTIST_COLLECTION, Screen.ARTIST_WAVE -> card?.title?.takeIf(String::isNotBlank) ?: context.name
            else -> ""
        }
        val summaryText = when {
            tracks.isEmpty() -> kindLabel.ifBlank { trackCount(0) }
            screen == Screen.DOWNLOADS -> if (diskBytes != null && diskBytes > 0L) {
                "${trackCount(tracks.size)} · ${fileSize(diskBytes)}"
            } else {
                trackCount(tracks.size)
            }
            else -> "${trackCount(tracks.size)} · ${durationSummary(tracks.sumOf { it.duration })}"
        }
        val metaColor = ColorUtils.setAlphaComponent(ui.palette.text, 153)
        if (isSystemList) {
            setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(10))
            addView(ui.row().apply {
                gravity = Gravity.CENTER_VERTICAL
                symbol?.let {
                    addView(ui.symbolCover(it, 82, 18).apply { elevation = ui.dp(6).toFloat() },
                        LinearLayout.LayoutParams(ui.dp(82), ui.dp(82)))
                }
                addView(ui.column().apply {
                    if (symbol != null) setPadding(ui.dp(14), 0, 0, 0)
                    if (kindLabel.isNotBlank()) {
                        addView(ui.line(kindLabel.uppercase(Locale.forLanguageTag("ru")), 11, metaColor, bold = true).apply {
                            letterSpacing = .09f
                        })
                        addView(ui.space(4))
                    }
                    addView(ui.text(context.name, 24, bold = true).apply {
                        id = DETAIL_HEADER_TITLE
                        maxLines = 2
                        ellipsize = android.text.TextUtils.TruncateAt.END
                    })
                    addView(ui.space(4))
                    if (loading) addView(ui.loadingShape(), LinearLayout.LayoutParams(ui.dp(96), ui.dp(13)))
                    else addView(ui.line(summaryText, 13, ui.palette.muted))
                }, ui.weight())
            }, ui.full())
            addView(ui.space(12))
            addView(if (loading) ui.loadingTrackControls() else ui.row().apply {
                gravity = Gravity.CENTER
                addTrackControls(this, tracks, context, downloaded = screen == Screen.DOWNLOADS) { visibleTracks(tracks) }
            }, ui.full())
        } else {
            val gradient = SmoothGradientDrawable(ui.palette.panel, ui.palette.background)
            background = gradient
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(10))
            val isArtistCover = card?.kind == Kind.ARTIST ||
                screen in setOf(Screen.ARTIST_TRACKS, Screen.ARTIST_COLLECTION, Screen.ARTIST_WAVE)
            val coverUri = card?.cover?.takeIf(String::isNotBlank) ?: tracks.firstOrNull()?.cover
            val coverSize = minOf(168, resources.configuration.screenWidthDp - 60).coerceAtLeast(100)
            addView(ui.art(coverUri, 800, circle = isArtistCover, corner = 18) { tone ->
                val top = if (ui.palette.light) ColorUtils.blendARGB(tone, ui.palette.background, .70f) else tone
                gradient.setColors(top, ui.palette.background)
                if (route.screen == screen && route.card?.key == card?.key) {
                    detailTone = top
                    updateDetailChrome()
                }
            }.apply {
                elevation = ui.dp(11).toFloat()
            }, LinearLayout.LayoutParams(ui.dp(coverSize), ui.dp(coverSize)))
            addView(ui.space(14))
            if (kindLabel.isNotBlank()) {
                addView(ui.text(kindLabel.uppercase(Locale.forLanguageTag("ru")), 11, metaColor, bold = true).apply {
                    gravity = Gravity.CENTER
                    letterSpacing = .09f
                })
                addView(ui.space(6))
            }
            val displayTitle = when (screen) {
                Screen.ARTIST_TRACKS -> card?.title?.takeIf(String::isNotBlank) ?: context.name
                Screen.ARTIST_COLLECTION, Screen.ARTIST_WAVE -> screen.label
                else -> context.name
            }
            addView(ui.text(displayTitle, 26, bold = true).apply {
                id = DETAIL_HEADER_TITLE
                gravity = Gravity.CENTER
                maxLines = 3
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            if (loading) {
                addView(ui.space(6))
                addView(ui.loadingShape(), LinearLayout.LayoutParams(ui.dp(102), ui.dp(13)))
            } else if (tracks.isNotEmpty()) {
                addView(ui.space(6))
                addView(ui.text(summaryText, 13, ui.palette.muted).apply { gravity = Gravity.CENTER })
            }
            addView(ui.space(14))
            addView(if (loading) ui.loadingTrackControls() else ui.row().apply {
                gravity = Gravity.CENTER
                addTrackControls(this, tracks, context) { visibleTracks(tracks) }
            }, ui.full())
        }
    }

    private fun addTrackControls(
        row: LinearLayout,
        tracks: List<Track>,
        context: PlayContext,
        downloaded: Boolean = false,
        playTracks: () -> List<Track> = { tracks }
    ) {
        row.addView(roundIcon(if (downloaded) Symbol.TRASH else Symbol.DOWNLOAD, if (downloaded) "Удалить загрузки" else "Скачать треки") {
            if (downloaded) confirm("Удалить скачанные треки?", "Удалить") { action { tracks.forEach { store.files.remove(it) } } }
            else action { store.files.enqueue(tracks); toast("Загрузки добавлены") }
        }.apply { isEnabled = tracks.isNotEmpty(); alpha = if (isEnabled) 1f else .4f })
        gap(row, 14)
        row.addView(playPill(playTracks, context))
        gap(row, 14)
        row.addView(roundIcon(Symbol.SHUFFLE, "Перемешать") {
            val current = playTracks().ifEmpty { tracks }
            val playable = current.indices.filter { store.canPlay(current[it]) }
            playable.randomOrNull()?.let { playTracks(current, it, context, shuffle = true) } ?: toast("Нет доступных треков")
        }.apply { isEnabled = tracks.isNotEmpty(); alpha = if (isEnabled) 1f else .4f })
    }

    private fun View.observePlayback(update: () -> Unit) {
        addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) { playbackBindings.add(update); update() }
            override fun onViewDetachedFromWindow(view: View) { playbackBindings.remove(update) }
        })
        update()
    }

    private fun playPill(tracks: () -> List<Track>, context: PlayContext): View = ui.row().apply {
            fun isActive(): Boolean {
                val now = QueueItems.context(controller?.currentMediaItem)
                return currentTrack() != null && now.kind == context.kind && now.item == context.item &&
                    (context.item != null || now.name == context.name)
            }
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, ui.dp(50), 1f)
            background = ui.touch(ui.palette.accent, 25)
            pressFeedback(.95f)
            val bars = PlayingBars(this@MainActivity, Color.BLACK)
            val play = IconView(this@MainActivity, Symbol.PLAY, Color.BLACK).apply { iconSize = 17 }
            addView(FrameLayout(this@MainActivity).apply {
                addView(play, FrameLayout.LayoutParams(-1, -1))
                addView(bars, FrameLayout.LayoutParams(-1, -1))
            }, LinearLayout.LayoutParams(ui.dp(17), ui.dp(17)))
            val label = ui.line("", 17, Color.BLACK, bold = true)
            addView(label, LinearLayout.LayoutParams(-2, -2).apply { marginStart = ui.dp(8) })
            var previous: Boolean? = null
            observePlayback {
                val active = isActive()
                val playing = active && controller?.isPlaying == true
                val text = if (playing) "Пауза" else if (active) "Продолжить" else "Слушать"
                if (label.text != text) label.text = text
                if (previous != playing) {
                    val shown = if (playing) bars else play
                    val hidden = if (playing) play else bars
                    shown.visibility = View.VISIBLE
                    hidden.visibility = View.INVISIBLE
                    bars.running = playing
                    if (previous != null && android.animation.ValueAnimator.areAnimatorsEnabled()) {
                        shown.animate().cancel()
                        shown.alpha = .45f
                        shown.scaleX = .7f
                        shown.scaleY = .7f
                        shown.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(200).start()
                    }
                    previous = playing
                }
            }
            setOnClickListener {
                if (!controlsPc && isActive()) toggle() else {
                    val current = tracks()
                    val start = current.indexOfFirst { store.canPlay(it) }
                    if (start >= 0) playTracks(current, start, context, shuffle = false) else toast("Нет доступных треков")
                }
            }
            isFocusable = true
            isEnabled = tracks().isNotEmpty()
            alpha = if (isEnabled) 1f else .5f
    }

    private fun roundIcon(symbol: Symbol, label: String, color: Int = ui.palette.text, action: () -> Unit) =
        ui.icon(symbol, label, color, action).apply {
            layoutParams = LinearLayout.LayoutParams(ui.dp(50), ui.dp(50))
            iconSize = 19
            background = ui.glassTouch(25)
        }

    private fun gap(row: LinearLayout, width: Int) {
        row.addView(View(this), LinearLayout.LayoutParams(ui.dp(width), 1))
    }

    private fun trackRows(
        tracks: List<Track>,
        context: PlayContext,
        playlist: Card? = null,
        numbered: Boolean = false,
        trailingLabels: List<String>? = null,
    ) =
        tracks.mapIndexed { index, track ->
            Row.Music(track, {
                if (route.screen == Screen.HISTORY) openRecent(tracks, index, context)
                else playTracks(tracks, index, context)
            }, { anchor -> trackMenu(track, playlist, anchor = anchor) },
                number = (index + 1).takeIf { numbered },
                reorderIndex = index.takeIf { reordering && playlist != null && tracks.size > 1 },
                trailingLabel = trailingLabels?.getOrNull(index))
        }

    private fun setReordering(enabled: Boolean) {
        val page = details ?: return
        if (reordering == enabled) return
        reordering = enabled
        if (enabled) {
            if (selecting) endSelection()
            trackOrder = TrackOrder.ORIGINAL
            onlyDownloaded = false
            selectedTrackChip = null
            if (filterBar != null) hideTrackFilter()
            trackFilter = ""
        } else {
            (list as? PlaylistTrackList)?.clearDrag()
        }
        detailMenu?.visibility = if (enabled) View.GONE else View.VISIBLE
        reorderDone?.visibility = if (enabled) View.VISIBLE else View.GONE
        rows(detailRows(page), keepScroll = true)
    }

    private fun reorderActions(anchor: View, index: Int) {
        val last = details?.tracks?.lastIndex ?: return
        val options = buildList {
            if (index > 0) add(MenuAction("Переместить выше", Symbol.ARROW_UP) { movePlaylistTrack(index, index - 1) })
            if (index < last) add(MenuAction("Переместить ниже", Symbol.ARROW_DOWN) { movePlaylistTrack(index, index + 1) })
        }
        if (options.isNotEmpty()) actionMenu(anchor, options)
    }

    private fun movePlaylistTrack(from: Int, to: Int) {
        val page = details ?: return
        if (!reordering || from == to || from !in page.tracks.indices || to !in page.tracks.indices) return
        if (reorderJob?.isActive == true) { toast("Сохраняется порядок треков"); return }
        if (store.offline) { toast("Включён офлайн-режим"); return }
        val owner = userId ?: return
        if (page.card.owner != owner || page.card.kind != Kind.PLAYLIST) return
        val localCount = page.tracks.count { store.versions.isSyntheticTrackId(it.id) }
        val effectiveTo = if (from < localCount) {
            to.coerceIn(0, (localCount - 1).coerceAtLeast(0))
        } else {
            to.coerceIn(localCount, page.tracks.lastIndex)
        }
        if (effectiveTo == from) return
        val changed = page.copy(tracks = page.tracks.toMutableList().apply { add(effectiveTo, removeAt(from)) })
        pageJob?.cancel()
        details = changed
        rows(detailRows(changed), keepScroll = true)
        reorderJob = action {
            try {
                store.movePlaylistTrack(page, changed, from, effectiveTo)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (details === changed && userId == owner) {
                    val actual = optional { store.details(page.card) } ?: page
                    if (details === changed && userId == owner) {
                        details = actual
                        rows(detailRows(actual), keepScroll = true)
                    }
                }
                throw error
            }
        }
    }

    private fun entry(card: Card) = Row.Entry(card) { openCard(card) }
    private fun note(label: String) = Row.Layout { ui.note(label) }
    private fun heading(label: String) = Row.Layout { ui.heading(label) }

    private fun section(label: String, button: String? = null, click: () -> Unit = {}) = Row.Layout {
        ui.row().apply {
            setPadding(ui.dp(16), ui.dp(17), ui.dp(16), ui.dp(6))
            addView(ui.line(label, 22, bold = true), ui.weight())
            if (button != null) addView(ui.text(button, 14, ui.palette.accentText, bold = true).apply {
                setPadding(ui.dp(10), ui.dp(10), 0, ui.dp(10))
                background = ui.touch()
                setOnClickListener { click() }
                isFocusable = true
            })
        }
    }

    private fun plural(count: Int, one: String, few: String, many: String): String {
        val noun = if (count % 100 in 11..14) many else when (count % 10) {
            1 -> one; in 2..4 -> few; else -> many
        }
        return "$count $noun"
    }

    private fun durationSummary(durationMs: Long): String {
        val minutes = (durationMs / 60_000L).coerceAtLeast(0L)
        return if (minutes >= 60) "${minutes / 60} ч ${minutes % 60} мин" else "$minutes мин"
    }

    private fun trackCount(count: Int, episodes: Boolean = false): String =
        if (episodes) plural(count, "выпуск", "выпуска", "выпусков") else plural(count, "трек", "трека", "треков")

    private fun shortcut(symbol: Symbol, label: String, sub: String? = null, subtitleTag: String? = null, action: () -> Unit) = Row.Layout {
        ui.row().apply {
            background = ui.touch()
            minimumHeight = ui.dp(60)
            setPadding(ui.dp(16), ui.dp(5), ui.dp(16), ui.dp(5))
            val glyph = IconView(this@MainActivity, symbol, if (symbol == Symbol.HEART_FILLED) ui.palette.accent else ui.palette.text)
            glyph.background = ui.shape(ui.palette.lifted)
            glyph.iconSize = 22
            addView(glyph, LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)))
            addView(ui.column().apply {
                setPadding(ui.dp(12), 0, 0, 0)
                addView(ui.line(label, 15, bold = true))
                if (sub != null) {
                    addView(ui.space(4))
                    addView(ui.line(sub, 12, ui.palette.muted).apply { tag = subtitleTag })
                }
            }, ui.weight())
            addView(IconView(this@MainActivity, Symbol.BACK, ui.palette.muted).apply { rotation = 180f; iconSize = 17 },
                LinearLayout.LayoutParams(ui.dp(22), ui.dp(34)))
            setOnClickListener { action() }
            isFocusable = true
        }
    }

    private fun waveDot(
        card: Card,
        size: Int = 24,
        lazy: Boolean = false,
        onCover: ((CoverView) -> Unit)? = null,
    ): FrameLayout {
        val shake = card.title.contains("встрях", true)
        val color = if (shake) Color.BLACK else parseHexColor(card.color) ?: ui.palette.lifted
        return FrameLayout(this).apply {
            background = ui.shape(color, size)
            if (shake) {
                addView(IconView(this@MainActivity, Symbol.SHUFFLE, ui.palette.accent).apply {
                    iconSize = (size * .55f).toInt()
                }, FrameLayout.LayoutParams(-1, -1))
            } else if (card.cover != null) {
                val art = ui.art(if (lazy) null else card.cover, 100, circle = true, backdrop = false)
                onCover?.invoke(art)
                addView(art, FrameLayout.LayoutParams(-1, -1))
            } else {
                clipToOutline = true
                val glyph = (size * .6f).toInt()
                addView(IconView(this@MainActivity, Symbol.WAVE, Color.WHITE).apply {
                    iconSize = (size * .48f).toInt()
                }, FrameLayout.LayoutParams(ui.dp(glyph), ui.dp(glyph), Gravity.CENTER))
            }
        }
    }

    private fun stationChip(
        station: Card,
        lazy: Boolean = false,
        onCover: ((CoverView) -> Unit)? = null,
    ): View {
        val bars = PlayingBars(this, Color.BLACK)
        val dot = waveDot(station, 24, lazy = lazy, onCover = onCover)
        val label = ui.line(station.title, 15, ui.palette.text, bold = true)
        val chip = ui.row().apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(-2, ui.dp(40))
            setPadding(ui.dp(10), 0, ui.dp(15), 0)
            pressFeedback(.95f)
            isFocusable = true
            addView(FrameLayout(this@MainActivity).apply {
                addView(dot, FrameLayout.LayoutParams(ui.dp(24), ui.dp(24), Gravity.CENTER))
                addView(bars, FrameLayout.LayoutParams(ui.dp(13), ui.dp(13), Gravity.CENTER))
            }, LinearLayout.LayoutParams(ui.dp(24), ui.dp(24)).apply { marginEnd = ui.dp(7) })
            addView(label)
            setOnClickListener {
                val now = QueueItems.context(controller?.currentMediaItem)
                if (!controlsPc && station.matchesStation(now)) { cancelWaveRequest(); toggle() } else openCard(station)
            }
        }
        var lastActive: Boolean? = null
        chip.observePlayback {
            val now = QueueItems.context(controller?.currentMediaItem)
            val active = currentTrack() != null && station.matchesStation(now)
            if (lastActive != active) {
                lastActive = active
                chip.background = ui.touch(if (active) ui.palette.accent else ui.palette.lifted, 20)
                label.setTextColor(if (active) Color.BLACK else ui.palette.text)
                dot.visibility = if (active) View.INVISIBLE else View.VISIBLE
                bars.visibility = if (active) View.VISIBLE else View.INVISIBLE
            }
            bars.running = active && controller?.isPlaying == true
        }
        return chip
    }

    private fun stationRows(index: GenreSearch): List<Row> {
        val shelves = index.filter(trackFilter)
        val shared = if (trackFilter.isBlank()) listOf(
            shortcut(Symbol.WAVE, Screen.WAVE_ROOMS.label, "Пригласить друга или открыть общую волну") {
                push(Screen.WAVE_ROOMS)
            }
        ) else emptyList()
        if (shelves.isEmpty()) return shared + listOf(Row.Layout {
            if (trackFilter.isBlank()) ui.pagePlaceholder(Symbol.WAVE, "Пока нет подборок", "Потяните вниз, чтобы обновить список.")
            else ui.pagePlaceholder(Symbol.SEARCH, "Подборка не найдена", "Попробуйте другое название или очистите поиск.")
        })
        val sections = shelves.map { listOf(heading(it.title)) + waveGridRows(it.cards) }
        val jumps = if (trackFilter.isNotBlank()) emptyList() else listOf(Row.Layout {
            horizontal(shelves.mapIndexed { i, shelf ->
                ui.button(shelf.title) { list?.setSelection(1 + shared.size + sections.take(i).sumOf { it.size }) }
            })
        })
        return jumps + shared + sections.flatten()
    }

    private fun genreSearchBar(page: Route): View {
        val field = EditText(this).apply {
            hint = "Поиск по всем подборкам"
            typeface = ui.regular
            textSize = 16f
            setTextColor(ui.palette.text)
            setHintTextColor(ui.palette.muted)
            background = null
            setSingleLine()
            setPadding(0, 0, 0, 0)
            filters = arrayOf(android.text.InputFilter.LengthFilter(120))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setText(trackFilter)
            setSelection(length())
            setOnEditorActionListener { _, action, event ->
                if (action == EditorInfo.IME_ACTION_SEARCH || event?.keyCode == KeyEvent.KEYCODE_ENTER) {
                    hideKeyboard()
                    true
                } else false
            }
        }
        filterField = field
        val clear = ui.icon(Symbol.CLOSE, "Очистить поиск по жанрам", ui.palette.muted) {
            field.text.clear()
            field.requestFocus()
        }.apply {
            iconSize = 18
            visibility = if (trackFilter.isEmpty()) View.INVISIBLE else View.VISIBLE
        }
        field.doAfterTextChanged {
            if (route !== page || filterField !== field) return@doAfterTextChanged
            trackFilter = it?.toString().orEmpty()
            clear.visibility = if (trackFilter.isEmpty()) View.INVISIBLE else View.VISIBLE
            restorePosition = null
            genreSearch?.let { index -> rows(stationRows(index)) }
        }
        return ui.row().apply {
            background = ui.shape(ui.palette.lifted, 14)
            addView(IconView(this@MainActivity, Symbol.SEARCH, ui.palette.muted).apply { iconSize = 20 },
                LinearLayout.LayoutParams(ui.dp(46), ui.dp(48)))
            addView(field, LinearLayout.LayoutParams(0, -1, 1f))
            addView(clear)
        }
    }

    private fun waveGridRows(cards: List<Card>) = cards.chunked(2).map { pair ->
        Row.Layout {
            ui.row().apply {
                setPadding(ui.dp(16), ui.dp(5), ui.dp(16), ui.dp(5))
                pair.forEachIndexed { index, card ->
                    val bars = PlayingBars(this@MainActivity, Color.BLACK)
                    val dot = if (card.cover != null || card.color != null) waveDot(card, 26) else null
                    val label = ui.text(card.title, if (card.kind == Kind.ALBUM) 17 else 15, ui.palette.text, bold = true).apply {
                        maxLines = 2
                        gravity = Gravity.CENTER_VERTICAL
                        setAutoSizeTextTypeUniformWithConfiguration(10, 15, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
                    }
                    val lead = FrameLayout(this@MainActivity).apply {
                        dot?.let { addView(it, FrameLayout.LayoutParams(ui.dp(26), ui.dp(26), Gravity.CENTER)) }
                        addView(bars, FrameLayout.LayoutParams(ui.dp(14), ui.dp(14), Gravity.CENTER))
                    }
                    val tile = ui.row().apply {
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(ui.dp(14), 0, ui.dp(14), 0)
                        pressFeedback(.95f)
                        isFocusable = true
                        addView(lead, LinearLayout.LayoutParams(ui.dp(if (dot != null) 26 else 18), ui.dp(26)).apply {
                            marginEnd = ui.dp(8)
                        })
                        addView(label, LinearLayout.LayoutParams(0, ui.dp(40), 1f))
                        setOnClickListener {
                            val now = QueueItems.context(controller?.currentMediaItem)
                            if (route.screen == Screen.STATIONS) hideKeyboard()
                            if (!controlsPc && card.matchesStation(now)) { cancelWaveRequest(); toggle() } else openCard(card)
                        }
                    }
                    var lastActive: Boolean? = null
                    tile.observePlayback {
                        val now = QueueItems.context(controller?.currentMediaItem)
                        val active = currentTrack() != null && card.matchesStation(now)
                        if (lastActive != active) {
                            lastActive = active
                            tile.background = ui.touch(if (active) ui.palette.accent else ui.palette.panel, 14)
                            label.setTextColor(if (active) Color.BLACK else ui.palette.text)
                            dot?.visibility = if (active) View.INVISIBLE else View.VISIBLE
                            bars.visibility = if (active) View.VISIBLE else View.INVISIBLE
                            lead.visibility = if (active || dot != null) View.VISIBLE else View.GONE
                        }
                        bars.running = active && controller?.isPlaying == true
                    }
                    addView(tile, LinearLayout.LayoutParams(0, ui.dp(48), 1f).apply { if (index > 0) marginStart = ui.dp(10) })
                }
                if (pair.size == 1) addView(View(this@MainActivity), LinearLayout.LayoutParams(0, ui.dp(48), 1f).apply { marginStart = ui.dp(10) })
            }
        }
    }

    private fun shelfRow(cards: List<Card>) = Row.Layout(cache = true) {
        val shelf = cards.take(20)
        val covers = shelf.map { card -> ui.art(null, 300, card.kind == Kind.ARTIST, corner = 14) }
        val tiles = shelf.mapIndexed { index, card ->
            val title = ui.line(card.title, if (card.kind == Kind.ALBUM) 17 else 15, bold = true).apply {
                if (card.kind == Kind.ALBUM) maxLines = 2
            }
            val bars = PlayingBars(this@MainActivity, Color.BLACK)
            val badge = FrameLayout(this@MainActivity).apply {
                background = ui.shape(ui.palette.accent, 17)
                elevation = ui.dp(4).toFloat()
                visibility = View.GONE
                addView(bars, FrameLayout.LayoutParams(ui.dp(16), ui.dp(16), Gravity.CENTER))
            }
            val tile = ui.column().apply {
                background = ui.touch()
                if (card.kind == Kind.ARTIST) gravity = Gravity.CENTER_HORIZONTAL
                addView(FrameLayout(this@MainActivity).apply {
                    addView(covers[index], FrameLayout.LayoutParams(-1, -1))
                    addView(badge, FrameLayout.LayoutParams(ui.dp(34), ui.dp(34),
                        if (card.kind == Kind.ARTIST) Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                        else Gravity.BOTTOM or Gravity.END).apply {
                        val margin = ui.dp(8)
                        setMargins(margin, margin, margin, margin)
                    })
                }, LinearLayout.LayoutParams(ui.dp(148), ui.dp(148)))
                addView(ui.space(8))
                addView(title.apply {
                    if (card.kind == Kind.ARTIST) gravity = Gravity.CENTER_HORIZONTAL
                }, ui.full())
                if (card.subtitle.isNotBlank() && (card.kind != Kind.ARTIST || card.subtitle != "Исполнитель")) {
                    addView(ui.space(4))
                    addView(ui.line(card.subtitle, 13, ui.palette.muted).apply {
                        if (card.kind == Kind.ARTIST) gravity = Gravity.CENTER_HORIZONTAL
                    }, ui.full())
                }
                layoutParams = LinearLayout.LayoutParams(ui.dp(148), -2)
                setOnClickListener { openCard(card) }
                setOnLongClickListener { cardMenu(card, it); true }
                isFocusable = true
            }
            tile.observePlayback {
                val now = QueueItems.context(controller?.currentMediaItem)
                val itemKind = if (card.kind == Kind.WAVE) "radio" else card.kind.name.lowercase(Locale.ROOT)
                val itemId = if (card.kind == Kind.PLAYLIST && !card.owner.isNullOrBlank()) "${card.owner}:${card.id}" else card.id
                val active = currentTrack() != null && now.kind == itemKind &&
                    (now.item == itemId || (card.kind == Kind.PLAYLIST && now.item == card.id))
                badge.visibility = if (active) View.VISIBLE else View.GONE
                bars.running = active && controller?.isPlaying == true
                title.setTextColor(if (active) ui.palette.accentText else ui.palette.text)
            }
            tile
        }
        horizontal(tiles).also { scroll ->
            lazyHorizontalCovers(scroll, tiles, covers, shelf.map { it.cover }, 300)
        }
    }

    private fun lazyHorizontalCovers(
        scroll: HorizontalScrollView,
        tiles: List<View>,
        covers: List<CoverView?>,
        uris: List<String?>,
        size: Int,
        prefetch: Int = 4,
        onScrollExtra: (() -> Unit)? = null,
    ) {
        val requested = BooleanArray(tiles.size)
        fun update() {
            if (scroll.width == 0 || !scroll.isAttachedToWindow) return
            val start = scroll.scrollX
            val end = start + scroll.width
            val reversed = tiles.size > 1 && tiles.first().left > tiles.last().left
            val firstVisible = firstVisibleIndex(tiles.size, if (reversed) -end else start) {
                if (reversed) -tiles[it].left else tiles[it].right
            }
            var stop = firstVisible
            while (stop < tiles.size && tiles[stop].left < end && tiles[stop].right > start) stop++
            if (stop > firstVisible) {
                val lastPrefetched = minOf(stop - 1 + prefetch, tiles.lastIndex)
                for (index in firstVisible..lastPrefetched) {
                    if (requested[index]) continue
                    requested[index] = true
                    covers[index]?.bind(uris[index], size)
                }
            }
            onScrollExtra?.invoke()
        }
        scroll.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> update() }
        scroll.setOnScrollChangeListener { _, _, _, _, _ -> update() }
        scroll.post { update() }
    }

    private val albumColumns get() = (resources.configuration.screenWidthDp / 174).coerceIn(2, 6)
    private fun gridRows(cards: List<Card>) = cards.chunked(albumColumns).map { pair ->
        Row.Layout {
            ui.row().apply {
                gravity = Gravity.TOP
                setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(10))
                val width = ((resources.configuration.screenWidthDp - 32 - 12 * (albumColumns - 1)) / albumColumns).coerceIn(88, 320)
                pair.forEachIndexed { index, card ->
                    val artist = card.kind == Kind.ARTIST
                    addView(ui.column().apply {
                        background = ui.touch()
                        if (artist) gravity = Gravity.CENTER_HORIZONTAL
                        addView(ui.art(card.cover, 500, artist, 14), LinearLayout.LayoutParams(ui.dp(width), ui.dp(width)))
                        addView(ui.space(8))
                        addView(ui.line(card.title, if (card.kind == Kind.ALBUM) 17 else 15, bold = true).apply {
                            if (artist) gravity = Gravity.CENTER_HORIZONTAL
                        }, ui.full())
                        if (card.subtitle.isNotBlank() && (!artist || card.subtitle != "Исполнитель")) {
                            addView(ui.space(4))
                            addView(ui.line(card.subtitle, 12, ui.palette.muted).apply {
                                if (artist) gravity = Gravity.CENTER_HORIZONTAL
                            }, ui.full())
                        }
                        setOnClickListener { openCard(card) }
                        setOnLongClickListener { cardMenu(card, it); true }
                        isFocusable = true
                    }, LinearLayout.LayoutParams(ui.dp(width), -2).apply { if (index > 0) marginStart = ui.dp(12) })
                }
            }
        }
    }

    private fun horizontal(items: List<View>) = HorizontalScrollView(this).apply {
        isHorizontalScrollBarEnabled = false
        overScrollMode = View.OVER_SCROLL_NEVER
        clipToPadding = false
        addView(ui.row().apply {
            gravity = Gravity.TOP
            setPadding(ui.dp(16), ui.dp(4), ui.dp(16), ui.dp(8))
            items.forEachIndexed { index, child ->
                if (index > 0) addView(View(this@MainActivity), LinearLayout.LayoutParams(ui.dp(10), 1))
                addView(child)
            }
        }, ViewGroup.LayoutParams(-2, -2))
    }

    private fun listPosition(): TrackListPosition? {
        settingsScroll?.let { return TrackListPosition(0, it.scrollY, null) }
        val list = list ?: return null
        val child = list.getChildAt(0) ?: return null
        val position = list.firstVisiblePosition
        val currentAdapter = adapter ?: return null
        val adapterIndex = position - list.headerViewsCount
        val id = if (adapterIndex in 0 until currentAdapter.count) (currentAdapter.getItem(adapterIndex) as? Row.Music)?.track?.id else null
        return TrackListPosition(position, child.top - list.paddingTop, id)
    }

    private fun saveTrackPage() {
        val displayed = displayedRoute ?: return
        if (displayed.screen == Screen.SEARCH) return
        displayed.filter = trackFilter
        displayed.order = trackOrder
        displayed.downloadedOnly = onlyDownloaded
        displayed.filterVisible = filterBar != null
        displayed.chipId = selectedTrackChip
        if (pageHasRows) displayed.position = listPosition()
    }

    private fun rows(newRows: List<Row>, keepScroll: Boolean = false, transient: Boolean = false) {
        val list = list ?: return
        val currentAdapter = adapter ?: return
        val position = if (transient) null else restorePosition ?: if (keepScroll) listPosition() else null
        currentAdapter.replace(newRows)
        if (!transient && newRows.isNotEmpty()) {
            restorePosition = null
            pageHasRows = true
        }
        val headers = list.headerViewsCount
        val link = route.linkedTrack?.takeUnless { transient }
        // A cached page can be replaced again before the ListView has laid out its first child.
        if (link != null && keepScroll && position == null) link.pending = true
        val linkedIndex = link?.locate(newRows) { (it as? Row.Music)?.track?.id }
        if (linkedIndex != null) {
            list.setSelectionFromTop(linkedIndex + headers, list.height / 3)
        } else if (position != null && newRows.isNotEmpty()) {
            if (position.index < headers) {
                list.setSelectionFromTop(position.index, position.offset)
            } else {
                val anchor = (position.index - headers).coerceIn(newRows.indices)
                val id = position.trackId
                val target = if (id == null || (newRows[anchor] as? Row.Music)?.track?.id == id) anchor
                else newRows.indices.asSequence().filter { (newRows[it] as? Row.Music)?.track?.id == id }
                    .minByOrNull { kotlin.math.abs(it - anchor) } ?: anchor
                list.setSelectionFromTop(target + headers, position.offset)
            }
        } else list.setSelection(0)

        if (selecting) updateSelectionBar()
    }

    private fun loadRows(
        loading: () -> List<Row> = { listOf(Row.Layout { ui.loadingRows() }) },
        block: suspend (showCached: ((List<Row>) -> Unit)?) -> List<Row>
    ) {
        pageJob?.cancel()
        fun display(items: List<Row>) {
            rows(items, keepScroll = listHasContent)
            listHasContent = true
        }
        val showCached: ((List<Row>) -> Unit)? = if (listHasContent) null else ::display
        pageJob = action(onError = { error ->
            refreshLayout?.setRefreshing(false)
            if (listHasContent) toast(error)
            else rows(listOf(Row.Layout {
                ui.pagePlaceholder(Symbol.WIFI_OFF, "Не удалось загрузить", error) { load() }
            }), transient = true)
        }) {
            coroutineScope {
                val skeleton = if (listHasContent) null else launch {
                    delay(200)
                    if (!listHasContent) rows(loading(), transient = true)
                }
                try {
                    display(block(showCached))
                } finally {
                    skeleton?.cancel()
                    refreshLayout?.setRefreshing(false)
                }
            }
        }
    }

    private fun refreshCurrentPage() {
        val current = route
        when {
            current.screen == Screen.HOME -> {
                if (!store.offline) lifecycleScope.launch { store.refreshVersions(forceCatalog = true) }
                homePage(force = true)
            }
            current.screen == Screen.LIBRARY -> {
                pageJob?.cancel()
                pageJob = action(onError = {
                    refreshLayout?.setRefreshing(false)
                    toast(it)
                }) {
                    try {
                        store.refreshVersions(forceCatalog = true)
                        store.refreshAccount()
                        library()
                    } finally {
                        refreshLayout?.setRefreshing(false)
                    }
                }
            }
            current.screen in REFRESHABLE_SCREENS -> {
                if (!store.offline) lifecycleScope.launch { store.refreshVersions(forceCatalog = true) }
                load(current)
            }
            else -> refreshLayout?.setRefreshing(false)
        }
    }

    private fun refreshRows() {
        adapter?.notifyDataSetChanged()
    }

    private fun refreshCollection() {
        if (userId == null) return
        if (route.screen == Screen.HOME) return
        if (route.screen == Screen.LIBRARY) library() else refreshRows()
    }

    internal fun action(onError: (String) -> Unit = ::toast, block: suspend () -> Unit): Job = lifecycleScope.launch {
        val original = store.profile.value?.uid
        try { block() } catch (error: Exception) {
            if (error is CancellationException) throw error
            if (error is MusicError && error.status == 401 && original != null && original == store.profile.value?.uid) store.logout()
            val message = if (error is java.io.IOException) error.message else null
            if (errorLog.size >= 50) errorLog.removeLast()
            errorLog.addFirst("${java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date())} · ${message ?: "Не удалось выполнить действие"}")
            onError(message ?: "Не удалось выполнить действие")
        }
    }

    private fun toastLayoutParams(inPlayer: Boolean) = FrameLayout.LayoutParams(
        -2, -2, (if (inPlayer) Gravity.TOP else Gravity.BOTTOM) or Gravity.CENTER_HORIZONTAL
    ).apply {
        leftMargin = ui.dp(24)
        rightMargin = ui.dp(24)
        if (inPlayer) topMargin = systemInsets.top + ui.dp(58)
        else {
            val miniVisible = ::mini.isInitialized && mini.visibility == View.VISIBLE
            val barOffset = if (miniVisible) 144 else 78
            bottomMargin = maxOf(systemInsets.bottom, imeBottom) + ui.dp(barOffset)
        }
    }

    private fun reattachToast() {
        val pill = toastPill ?: return
        if (toastHide == null) return
        (pill.parent as? ViewGroup)?.removeView(pill)
        val inPlayer = playerPanel != null
        val darkPill = inPlayer || !ui.palette.light
        pill.setTextColor(if (darkPill) Color.WHITE else ui.palette.text)
        pill.background = TuneUi(this, TuneColors(!darkPill)).glassSurface(24, panel = true)
        root.addView(pill, toastLayoutParams(inPlayer))
    }

    internal fun toast(text: String) {
        if (isFinishing || !::root.isInitialized) return
        toastHide?.let { root.removeCallbacks(it) }
        val old = toastHost
        old?.animate()?.cancel()
        val inPlayer = playerPanel != null
        val darkPill = inPlayer || !ui.palette.light
        val pill = TextView(this).apply {
            this.text = publicPlaybackNotice(text)
            textSize = 15f
            setTextColor(if (darkPill) Color.WHITE else ui.palette.text)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            gravity = Gravity.CENTER
            maxLines = 3
            setPadding(ui.dp(18), ui.dp(11), ui.dp(18), ui.dp(11))
            background = TuneUi(this@MainActivity, TuneColors(!darkPill)).glassSurface(24, panel = true)
            elevation = ui.dp(10).toFloat()
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        old?.let { (it.parent as? ViewGroup)?.removeView(it) }
        toastHost = pill
        toastPill = pill
        root.addView(pill, toastLayoutParams(inPlayer))
        if (ValueAnimator.areAnimatorsEnabled()) {
            pill.alpha = 0f
            pill.translationY = ui.dp(if (inPlayer) -14 else 14).toFloat()
            pill.animate().alpha(1f).translationY(0f).setDuration(220)
                .setInterpolator(DecelerateInterpolator(1.6f)).start()
        }
        val hide = Runnable {
            if (toastHost !== pill) return@Runnable
            if (ValueAnimator.areAnimatorsEnabled() && pill.isAttachedToWindow) {
                pill.animate().alpha(0f).translationY(ui.dp(if (playerPanel != null) -10 else 10).toFloat())
                    .setDuration(200).withEndAction {
                        (pill.parent as? ViewGroup)?.removeView(pill)
                        if (toastHost === pill) {
                            toastHost = null
                            toastPill = null
                        }
                    }.start()
            } else {
                (pill.parent as? ViewGroup)?.removeView(pill)
                toastHost = null
                toastPill = null
            }
        }
        toastHide = hide
        root.postDelayed(hide, 2200)
    }

    private fun hideKeyboard() {
        val needHide = imeBottom > systemInsets.bottom ||
            currentFocus is EditText ||
            searchField?.hasFocus() == true ||
            filterField?.hasFocus() == true ||
            lyricsMirrorField?.hasFocus() == true
        if (needHide) {
            getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(root.windowToken, 0)
        }
        searchField?.clearFocus()
        filterField?.clearFocus()
        lyricsMirrorField?.clearFocus()
    }

    private fun openCard(card: Card) {
        when (card.kind) {
            Kind.WAVE -> if (isHomeReturn(card.title)) returnToWave()
                else startWave(card.stationSeeds(), card.title, card.color, card.lookupArtist)
            Kind.CLIP -> card.link?.let(::browser) ?: showVideo(card)
            Kind.CONCERT -> card.url?.let(::browser)
            else -> if (card.id.isNotBlank()) push(Screen.DETAILS, card)
        }
    }

    internal fun openTrackAlbum(track: Track) { track.album?.let(::openCard) }
    internal fun openTrackArtist(track: Track) {
        val artists = PlayerCredits.from(track.artists).destinations
        if (artists.size == 1) openCard(artists.single())
        else if (artists.size > 1) artistPicker(artists, playerPanel != null, ::openCard)
    }

    internal fun input(title: String, value: String, hint: String, confirm: (String) -> Unit) {
        tuneInput(title, value, hint, dark = playerPanel != null, confirm = confirm)
    }

    internal fun choose(title: String, labels: List<String>, selected: Int = -1, action: (Int) -> Unit) =
        tuneChoices(title, labels, selected, dark = playerPanel != null, action = action)

    private fun confirm(title: String, label: String, message: String = "", action: () -> Unit) {
        tuneConfirm(title, label, message, destructive = label in setOf("Удалить", "Очистить", "Выйти", "Сбросить"), action = action)
    }

    private fun createPlaylist() = input("Новый плейлист", "", "Название") { title ->
        action {
            val uid = store.requireUser().uid
            val card = store.online { createPlaylist(uid, title) }
            store.changeLocalPlaylist(card)
            openCard(card)
        }
    }

    private fun playlistActions() {
        choose("Плейлисты", listOf("Создать плейлист", "Импортировать ссылки", "Импортировать TXT или M3U")) {
            when (it) {
                0 -> createPlaylist()
                1 -> tuneInput("Импорт плейлиста", "", "Вставьте ссылки на треки Яндекс Музыки",
                    multiline = true, positive = "Продолжить", confirm = ::importPlaylist)
                else -> importPlaylistDocument.launch(arrayOf("text/*", "audio/x-mpegurl", "application/vnd.apple.mpegurl", "application/octet-stream"))
            }
        }
    }

    private fun importPlaylist(text: String) {
        val ids = playlistTrackIds(text)
        if (ids.isEmpty()) {
            toast("Ссылки на треки Яндекс Музыки не найдены")
            return
        }
        input("Импорт плейлиста", "Импортированные треки", "Название") { title ->
            action {
                val user = store.requireUser()
                val tracks = store.online { tracks(ids) }.filterNot { it.unavailable }
                if (tracks.isEmpty()) throw MusicError("Треки из списка недоступны")
                val playlist = store.online { createPlaylist(user.uid, title) }
                store.changeLocalPlaylist(playlist)
                var inserted = 0
                try {
                    for (portion in tracks.chunked(100).asReversed()) {
                        store.editPlaylistTracks(playlist, portion)
                        inserted += portion.size
                    }
                } catch (error: java.io.IOException) {
                    toast("Добавлено $inserted из ${tracks.size}. ${error.message.orEmpty()}")
                    openCard(playlist)
                    return@action
                }
                toast("Импортировано: ${trackCount(inserted)}")
                openCard(playlist)
            }
        }
    }

    private fun loadKids() = loadRows(loading = { listOf(Row.Layout { ui.loadingGrid(circle = false) }) }) { showCached ->
        fun kidsRows(shelves: List<Shelf>) = shelfRows(shelves).ifEmpty {
            listOf(Row.Layout { ui.pagePlaceholder(Symbol.NOTE, "Подборок пока нет") })
        }
        kidsRows(store.kids(showCached?.let { display -> { shelves -> display(kidsRows(shelves)) } }))
    }

    private fun loadConcerts() = loadRows { showCached ->
        val requestedCity = city
        fun concertRows(cards: List<Card>) = cards.map(::concertRow).ifEmpty {
            listOf(Row.Layout { ui.pagePlaceholder(Symbol.CONCERT, "Нет предстоящих концертов") })
        }
        concertRows(store.concerts(requestedCity, showCached?.let { display -> { cards -> display(concertRows(cards)) } }))
    }

    private fun concertRow(card: Card) = Row.Layout {
        ui.row().apply {
            setPadding(ui.dp(16), ui.dp(7), ui.dp(16), ui.dp(7))
            addView(ui.art(card.cover, 200, corner = 8), LinearLayout.LayoutParams(ui.dp(56), ui.dp(56)))
            addView(ui.column().apply {
                setPaddingRelative(ui.dp(12), 0, ui.dp(8), 0)
                addView(ui.text(card.title, 16, bold = true))
                listOfNotNull(card.subtitle.takeIf(String::isNotBlank), card.eventDate?.let(::formatConcertDate)).forEach { detail ->
                    addView(ui.space(4))
                    addView(ui.text(detail, 14, ui.palette.muted))
                }
            }, ui.weight())
            card.link?.let { link ->
                addView(ui.button("Билеты") { browser(link) }.apply { setTextColor(ui.palette.accentText) })
            }
        }
    }

    private fun concertCityLabel() = cityName.ifBlank { "Рядом" }

    private fun chooseCity() {
        val page = route
        action {
            val cities = store.concertCities()
            if (route !== page) return@action
            choose("Город", listOf("Рядом") + cities.map { it.second }, cities.indexOfFirst { it.first == city } + 1) { index ->
                val chosen = cities.getOrNull(index - 1)
                if (city == chosen?.first) return@choose
                city = chosen?.first
                cityName = chosen?.second.orEmpty()
                store.preferences.edit().putString("city", city).putString("cityName", cityName).apply()
                if (route === page) {
                    findViewById<TextView>(CONCERT_CITY_BUTTON)?.text = concertCityLabel()
                    restorePosition = null
                    listHasContent = false
                    pageHasRows = false
                    rows(emptyList(), transient = true)
                    loadConcerts()
                }
            }
        }
    }

    private fun loadRooms(): Unit = loadRows {
        val rooms = store.online { waveRooms() }
        buildList {
            add(shortcut(Symbol.ADD, "Создать приглашение") {
                action {
                    val room = store.online { createWaveRoom() }
                    if (route.screen == Screen.WAVE_ROOMS) loadRooms()
                    showRoom(room)
                }
            })
            if (rooms.isEmpty()) add(note("Пригласите друга, чтобы слушать волну по вашим общим вкусам."))
            else rooms.forEach { room ->
                val detail = when {
                    room.canListen -> room.people.joinToString(" · ")
                    room.status == "DRAFT" -> "Ожидает участника"
                    else -> "Волна недоступна"
                }
                add(shortcut(Symbol.WAVE, room.name, detail) { showRoom(room) })
            }
        }
    }

    private fun showRoom(room: WaveRoom, invite: Boolean = false) {
        val actions = buildList<Pair<String, () -> Unit>> {
            if (room.canListen) add("Слушать" to { startWave(room.seeds, room.name) })
            if (invite && room.status != "DISABLED") add("Принять приглашение" to {
                action {
                    val joined = store.online { enterWaveRoom(room.id) }
                    if (route.screen == Screen.WAVE_ROOMS) loadRooms()
                    showRoom(joined)
                }
            })
            if (room.status != "DISABLED") add("Поделиться ссылкой" to { share(room.link) })
            if (!invite) add("Покинуть волну" to {
                confirm("Покинуть общую волну?", "Покинуть") {
                    action {
                        store.online { exitWaveRoom(room.id) }
                        if (route.screen == Screen.WAVE_ROOMS) loadRooms()
                    }
                }
            })
        }
        if (actions.isEmpty()) toast("Приглашение больше не действует")
        else choose(room.name, actions.map { it.first }) { actions[it].second() }
    }

    private fun pageMenu(page: MusicPage, anchor: View) {
        val card = page.card
        val options = mutableListOf<MenuAction>()
        fun item(title: String, icon: Symbol, destructive: Boolean = false, run: () -> Unit) {
            options += MenuAction(title, icon, destructive, run = run)
        }
        if (card.kind == Kind.ARTIST) item("Добавить свою песню", Symbol.ADD) { openPersonalEditor(card) }
        if (card.kind != Kind.ARTIST) item("Сортировка и фильтры", Symbol.SORT) { trackListMenu(page, anchor) }
        if (card.kind == Kind.ALBUM && !card.isPodcast && ModerationAccess.enabled &&
            store.localRole()==LocalRole.ADMIN && card.id.matches(Regex("[1-9][0-9]{0,8}")))
            item("Добавить трек в библиотеку ASIS",Symbol.NOTE) { createSharedRecord(page) }
        if (card.kind == Kind.ALBUM && !card.isPodcast) item("Волна по альбому", Symbol.WAVE) {
            startWave(listOf("album:${card.id}"), "Волна по альбому «${card.title}»")
        }
        if (card.kind == Kind.PLAYLIST) item("Волна по плейлисту", Symbol.WAVE) {
            startWave(listOf("playlist:${card.owner}_${card.id}"), "Волна по плейлисту «${card.title}»")
        }
        if (card.kind in setOf(Kind.ARTIST, Kind.ALBUM)) item("Подменить ${if (card.kind == Kind.ARTIST) "исполнителя" else "альбом"}", Symbol.EDIT) {
            openReplacement(ReplacementTarget(card.kind.name.lowercase(Locale.ROOT), card.id, card.title))
        }
        if (asisLinks.shareCard(card) != null) item("Поделиться", Symbol.SHARE) { shareCard(card) }
        if (card.kind == Kind.ALBUM || card.kind == Kind.PLAYLIST && card.owner != userId) {
            val liked = card.key in store.savedCards.value
            item(if (liked) "Убрать из коллекции" else "Добавить в коллекцию", if (liked) Symbol.HEART_SLASH else Symbol.HEART) {
                action { store.save(card) }
            }
        }
        if (page.tracks.isNotEmpty()) item("Скачать треки", Symbol.DOWNLOAD) {
            action { store.files.enqueue(page.tracks); toast("Загрузки добавлены") }
        }
        if (card.kind == Kind.PLAYLIST && page.tracks.isNotEmpty()) {
            item("Экспортировать ссылки", Symbol.LINK) {
                getSystemService(android.content.ClipboardManager::class.java)
                    .setPrimaryClip(android.content.ClipData.newPlainText(card.title, page.tracks.joinToString("\n") { it.url }))
                toast("Ссылки скопированы")
            }
            item("Экспортировать плейлист M3U", Symbol.FILE) {
                exportPlaylistText = playlistM3u(page.tracks)
                exportPlaylistDocument.launch(card.title.replace(Regex("""[\\/:*?"<>|]"""), "_").take(140) + ".m3u8")
            }
        }
        if (card.kind == Kind.PLAYLIST && (card.owner == userId || card.key in store.savedCards.value)) {
            item(if (store.autoDownload(card)) "Выключить автоскачивание" else "Скачивать новые треки", Symbol.REPEAT) {
                store.setAutoDownload(card, enabled = !store.autoDownload(card))
            }
        }
        if (card.kind == Kind.PLAYLIST && card.owner == userId) {
            item("Изменить порядок", Symbol.REORDER) { setReordering(true) }
            item("Отправить аудио в Яндекс", Symbol.ARROW_UP) { uploadTo(card) }
            item("Изменить описание", Symbol.FILE) {
                input("Описание плейлиста", page.description.orEmpty(), "Описание") { value ->
                    action {
                        store.online { editPlaylistDetails(card, value) }
                        if (route.card?.key == card.key) loadDetails(card)
                    }
                }
            }
            item("Сменить обложку", Symbol.PHOTO) {
                mediaPickerPlaylist = card
                playlistCoverDocument.launch("image/*")
            }
            item(if (page.publicPlaylist == true) "Сделать приватным" else "Открыть доступ по ссылке", Symbol.LINK) {
                action {
                    store.online { setPlaylistPublic(card, page.publicPlaylist != true) }
                    if (route.card?.key == card.key) loadDetails(card)
                }
            }
            item("Переименовать", Symbol.EDIT) {
                input("Название плейлиста", card.title, "Название") { name ->
                    action {
                        store.online { renamePlaylist(card, name) }
                        val changed = card.copy(title = name)
                        store.changeLocalPlaylist(changed)
                        if (route.card?.key == card.key) {
                            route.card = changed
                            loadDetails(changed)
                        }
                    }
                }
            }
            item("Удалить плейлист", Symbol.TRASH, destructive = true) {
                confirm("Удалить «${card.title}»?", "Удалить") {
                    action {
                        store.deleteOwnedPlaylist(card)
                        if (route.card?.key == card.key) {
                            stack.removeLast()
                            render()
                        }
                    }
                }
            }
        }
        actionMenu(anchor, options)
    }

    private fun uploadTo(card: Card?) {
        confirm("Загрузить на сервер Яндекса?", "Выбрать файлы", "Выбранные файлы получит Яндекс Музыка. Чтобы сохранить их только в этом приложении, откройте «Настройки» и нажмите «Добавить песню».") {
            mediaPickerPlaylist = card
            uploadTrackDocuments.launch(arrayOf("audio/*"))
        }
    }

    private fun cardMenu(card: Card, anchor: View) {
        val items = buildList {
            add(MenuAction("Открыть", Symbol.LIBRARY) { openCard(card) })
            if (card.kind == Kind.ARTIST) add(MenuAction("Добавить свою песню", Symbol.ADD) { openPersonalEditor(card) })
            if (card.kind == Kind.ALBUM && !card.isPodcast) {
                add(MenuAction("Волна по альбому", Symbol.WAVE) {
                    startWave(listOf("album:${card.id}"), "Волна по альбому «${card.title}»")
                })
            } else if (card.kind == Kind.ARTIST) {
                add(MenuAction("Волна по исполнителю", Symbol.WAVE) {
                    startWave(listOf("artist:${card.id}"), card.title)
                })
            } else if (card.kind == Kind.PLAYLIST) {
                add(MenuAction("Волна по плейлисту", Symbol.WAVE) {
                    startWave(listOf("playlist:${card.owner}_${card.id}"), "Волна по плейлисту «${card.title}»")
                })
            }
            if (asisLinks.shareCard(card) != null) add(MenuAction("Поделиться", Symbol.SHARE) { shareCard(card) })
            if (card.kind in setOf(Kind.ALBUM, Kind.ARTIST, Kind.PLAYLIST) && card.owner != userId) {
                val saved = card.key in store.savedCards.value
                add(MenuAction(if (saved) "Убрать из коллекции" else "В коллекцию", if (saved) Symbol.HEART_SLASH else Symbol.HEART) {
                    action { store.save(card) }
                })
            }
        }
        actionMenu(anchor, items)
    }

    internal fun trackMenu(track: Track, playlist: Card? = null, anchor: View? = null, onScene: (() -> Unit)? = null) {
        val options = mutableListOf<MenuAction>()
        fun item(title: String, icon: Symbol, destructive: Boolean = false, usage: TrackAction = when (icon) {
            Symbol.WAVE -> TrackAction.RADIO
            Symbol.LIBRARY -> TrackAction.ALBUM
            Symbol.DOWNLOAD -> TrackAction.DOWNLOAD
            Symbol.DOWNLOAD_CIRCLE -> TrackAction.LOSSLESS
            Symbol.QUEUE_NEXT -> TrackAction.NEXT
            Symbol.QUEUE_LAST -> TrackAction.LAST
            Symbol.BALLOON -> TrackAction.REPORT
            Symbol.FILE -> TrackAction.FILE
            Symbol.PLAYLIST_ADD -> TrackAction.PLAYLIST
            Symbol.SHARE -> TrackAction.SHARE
            Symbol.SPEAKER -> TrackAction.DEVICES
            Symbol.HEART_SLASH, Symbol.HEART -> TrackAction.LIKE
            Symbol.THUMB_DOWN -> TrackAction.DISLIKE
            Symbol.SEARCH -> TrackAction.RECORDING
            Symbol.NOTE -> TrackAction.LOCAL
            Symbol.LYRICS -> TrackAction.LYRICS
            else -> TrackAction.OTHER
        }, run: () -> Unit) {
            options += MenuAction(title, icon, destructive, usage = usage, run = run)
        }
        val liked = track.id in store.likes.value
        val disliked = track.id in store.dislikes.value
        userId?.takeIf { PersonalSongs.imported(track.id) && store.files.hasReplacement(track) }?.let { uid ->
            item("Загрузить MP3 в Яндекс", Symbol.ARROW_UP, usage = TrackAction.CLOUD) { confirmPersonalUpload(track, uid) }
        }
        fun otherEditions() {
            item("Найти другую запись", Symbol.SEARCH) {
                findRecording(track, { attachRecording(track) }) { replacement ->
                    playTracks(listOf(replacement), 0, PlayContext("search", name = "Другие записи"))
                }
            }
        }
        val unavailable = !store.canPlay(track) || track.originalAvailable == false
        if (!track.isPodcastEpisode && unavailable) otherEditions()
        if (QueueItems.context(controller?.currentMediaItem)?.kind == "radio" && currentTrack()?.id == track.id &&
            store.wavePrefs().smart && store.wavePrefs().enabled) {
            store.tasteRoute(userId.orEmpty())?.let { routeKey ->
                val prefs = store.preferences
                val name = prefs.getString("$routeKey:name",null) ?: store.tasteRouteName(routeKey)
                val skipKey = "$routeKey:skip"
                val ids = prefs.getStringSet(skipKey,emptySet()).orEmpty()
                val reason = when {
                    track.id in ids -> "Вернуть в подбор · $name"
                    store.wavePrefs().learn && store.routeHistory(routeKey).score(track) > 0 -> "Похожее слушали здесь · Реже"
                    else -> "Реже на этом выходе · $name"
                }
                item(reason, Symbol.SPEAKER) {
                    if (store.tasteRoute(userId.orEmpty()) != routeKey) {
                        toast("Аудиовыход изменился. Откройте меню заново.")
                        return@item
                    }
                    prefs.edit().putStringSet(skipKey, if (track.id in ids) ids - track.id else ids + track.id).apply()
                    toast("Предпочтения обновлены")
                }
            }
        }
        item(if (liked) "Убрать из «Мне нравится»" else "Нравится", if (liked) Symbol.HEART_SLASH else Symbol.HEART) { rate(track) }
        item(if (disliked) "Снять дизлайк" else "Не нравится", Symbol.THUMB_DOWN) { rate(track, true) }
        if (currentTrack()?.id == track.id && (userId?.let { store.allowsPluginAudio(it, track.id) && store.versions.hasAudio(track.id) } == true ||
                store.files.hasReplacement(track) || store.personal.hasBundled(track.id))) {
            item("Версия трека", Symbol.WAVE, usage = TrackAction.VERSION) { chooseVersion(track) }
        }
        if (!track.isPodcastEpisode) item("Сообщить об ошибке", Symbol.BALLOON) {
            reportTrack(track, playerPanel != null)
        }
        item("Добавить в плейлист", Symbol.PLAYLIST_ADD) { pickPlaylist(listOf(track)) }
        if (track.uploaded) item("Изменить данные в Яндексе", Symbol.EDIT) { editUploadedTrack(track) }
        val publicTrack = track.publicEdition()
        val adminUid = userId
        if (adminUid != null && ModerationAccess.enabled && RecordingFinder.sharedTarget(publicTrack, store.localRole()))
            item("Заменить трек",Symbol.EDIT, usage = TrackAction.ADMIN) {
                if (adminUid == store.profile.value?.uid && RecordingFinder.sharedTarget(publicTrack, store.localRole()))
                    showLibraryEditor(publicTrack)
                else toast("Нет доступа к изменению этой записи")
            }
        item("Изменить данные и аудио у себя", Symbol.EDIT, usage = TrackAction.LOCAL) {
            openReplacement(ReplacementTarget("track", track.id, track.title, track))
        }
        val migrated = store.personal.hasBundled(track.id)
        if (migrated || PersonalSongs.imported(track.id)) userId?.let { owner ->
            item("Удалить из моих треков", Symbol.TRASH, true) {
                val note = if (migrated)
                    "ASIS удалит перенесённую из старой версии копию с этого устройства для всех аккаунтов. Запись в общей библиотеке, загрузки и ваши файлы останутся."
                else "Исходный файл останется на телефоне."
                confirm("Удалить «${track.title}» из моих треков?", "Удалить", note) {
                    action {
                        store.personal.remove(track,owner)
                        searchPages.clear()
                        if (route.screen == Screen.SETTINGS) settings(loadAi=false,force=true)
                        toast("Удалено из моих треков")
                    }
                }
            }
        }
        val downloadStatus = store.files.status.value[track.id]
        if (store.files.has(track)) item("Удалить офлайн-копию", Symbol.TRASH, true) { action { store.files.remove(track) } }
        else if (!track.unavailable && (downloadStatus == null || downloadStatus.error != null)) {
            item(if (downloadStatus == null) "Скачать для офлайн" else "Повторить загрузку", Symbol.DOWNLOAD) {
                action { store.files.enqueue(listOf(track)); toast("Трек добавлен в загрузки") }
            }
        }
        val ext = store.files.extension(track)?.lowercase(Locale.ROOT)?.takeIf { it in setOf("mp3","flac","m4a","aac","wav","ogg","opus") }
        if (!track.unavailable || ext != null || store.files.has(track)) {
            val label = if (ext == null) "Сохранить в файл" else "Сохранить в файл .$ext"
            item(label, Symbol.FILE) { downloadFile(track) }
            if (!track.isPodcastEpisode) item("Проверить и сохранить FLAC", Symbol.DOWNLOAD_CIRCLE) { downloadFile(track, true) }
        }
        if (store.canPlay(track) && (controller?.mediaItemCount ?: 0) > 0) {
            item("Играть следующим", Symbol.QUEUE_NEXT) { enqueue(track, next = true) }
        }
        if (track.album != null) item("Перейти к альбому", Symbol.LIBRARY) { openTrackAlbum(track) }
        PlayerCredits.from(track.artists).destinations.forEach { artist ->
            options += MenuAction(artist.title, Symbol.MIC_MUSIC, artist = artist, usage = TrackAction.ARTIST) { openCard(artist) }
        }
        if (QueueItems.context(controller?.currentMediaItem)?.kind == "radio") track.artists.firstOrNull { it.id.isNotBlank() }?.let { artist ->
            item("Не рекомендовать исполнителя", Symbol.PERSON_MINUS) {
                action {
                    store.hideArtist(artist.id, true)
                    toast("Исполнитель скрыт из рекомендаций")
                    if (currentTrack()?.id == track.id) next()
                }
            }
        }
        if (!track.isPodcastEpisode) {
            val selected = store.wavePrefs().examples.any { it.id == track.id }
            item(if (selected) "Убрать из калибровки" else "В калибровку волны", Symbol.SETTINGS) {
                val prefs = store.wavePrefs()
                val next = if (selected) prefs.examples.filterNot { it.id == track.id } else listOf(track) + prefs.examples
                if (next.size > WAVE_HINTS) toast("Уже выбрано $WAVE_HINTS треков. Измените их в настройках волны")
                else {
                    store.saveWavePrefs(prefs.withExamples(next))
                    toast(when {
                        selected -> "Трек убран из калибровки"
                        prefs.enabled -> "Волна учтёт этот трек при следующем подборе"
                        else -> "Трек сохранён. Включите «Подбор на телефоне» в настройках волны"
                    })
                }
            }
        }
        if (PersonalSongs.personalId(track.id)) {
            track.artists.firstOrNull { it.id.isNotBlank() }?.let { artist ->
                item("Волна по исполнителю", Symbol.WAVE) {
                    closePlayer()
                    startWave(listOf("artist:" + artist.id), "Волна по исполнителю " + artist.title)
                }
            }
        } else {
            item("Волна по треку", Symbol.WAVE) {
                val player = controller
                if (!controlsPc && player != null && player.currentMediaItem?.mediaId == track.id &&
                    player.playbackState != Player.STATE_ENDED) {
                    cancelWaveRequest()
                    player.sendCustomCommand(androidx.media3.session.SessionCommand(QueueItems.AFTER_TRACK, Bundle.EMPTY),
                        Bundle().apply { putString("track", track.id) })
                } else {
                    closePlayer()
                    startWave(listOf("track:" + track.id), "Волна по треку «" + track.title + "»")
                }
            }
        }
        item("Поделиться", Symbol.SHARE) { shareTrack(track) }
        item("Текст песни и синхронизация", Symbol.LYRICS) {
            val lyrics = mutableListOf<MenuAction>()
            lyrics += MenuAction(if (store.hasOwnLyrics(track)) "Изменить свой текст" else if (canPublishLyrics(track))
                "Открыть редактор" else "Вставить текст", Symbol.LYRICS) {
                editLyrics(track, fromPlayer = currentTrack()?.id == track.id)
            }
            if (playerPanel?.hasSyncControls(track) == true)
                lyrics += MenuAction("Настроить синхронизацию", Symbol.LYRICS) { playerPanel?.showSyncControls(track) }
            lyrics += MenuAction("Добавить из LRC или TXT", Symbol.FILE) { chooseLyrics(track) }
            geniusSearchUrl(track)?.takeUnless { store.offline }?.let { url ->
                lyrics += MenuAction("Найти текст на Genius", Symbol.SEARCH) { browser(url) }
            }
            if (store.hasOwnLyrics(track)) lyrics += MenuAction("Убрать свой текст", Symbol.TRASH, true) {
                confirm("Убрать свой текст?", "Убрать", "Оригинальный файл останется на телефоне.") {
                    store.removeOwnLyrics(track)
                    playerPanel?.refreshLyrics(track)
                }
            }
            trackActionsSheet(track, lyrics)
        }
        if (!track.isPodcastEpisode && !unavailable) otherEditions()
        if (store.files.hasReplacement(track) && (!PersonalSongs.personalId(track.id) || track.id == PersonalSongs.NOW)) item("Убрать свой аудиофайл", Symbol.TRASH, true) {
            action { store.files.removeReplacement(track); toast("Подмена удалена") }
        }
        if (playlist != null) item("Убрать из плейлиста", Symbol.MINUS_CIRCLE, true) {
            action { store.editPlaylistTracks(playlist, listOf(track), remove = true); loadDetails(playlist) }
        }
        val ranked = rankTrackActions(store.preferences, userId, options).toMutableList()
        if (onScene != null && store.localRole() != null && currentTrack()?.id == track.id) {
            ranked.add(0, MenuAction("Настроить автозвук", Symbol.SPEAKER, run = onScene))
        }
        if (anchor == null) trackActionsSheet(track, ranked) else actionMenu(anchor, ranked)
    }

    private fun editUploadedTrack(track: Track) {
        val uid = userId ?: return
        tuneTrackEditor(track) { title, artist ->
            action {
                if (store.requireUser().uid != uid) return@action
                store.online { changeUploadedTrack(track.id, title, artist) }
                if (userId != uid) return@action
                fun update(item: Track) = if (item.id == track.id) item.withUploadedMetadata(title, artist) else item
                store.files.updateUploadedMetadata(uid, track.id, title, artist)
                controller?.let { player ->
                    for (index in 0 until player.mediaItemCount) {
                        val item = player.getMediaItemAt(index)
                        val queued = QueueItems.track(item) ?: continue
                        if (queued.id == track.id) player.replaceMediaItem(index,
                            QueueItems.make(update(queued), QueueItems.context(item), nextToken = QueueItems.nextToken(item)))
                    }
                }
                home = home?.let { it.copy(recent = it.recent.map(::update)) }
                trackList = trackList?.let { it.copy(tracks = it.tracks.map(::update)) }
                details = details?.let { it.copy(tracks = it.tracks.map(::update)) }
                searchPages.replaceAll { _, page ->
                    val result = page.results
                    page.copy(results = result.copy(tracks = result.tracks.map(::update),
                        best = (result.best as? SearchBest.Song)?.let { SearchBest.Song(update(it.track)) } ?: result.best))
                }
                when (route.screen) {
                    Screen.SEARCH -> searchRows(keepScroll = true)
                    Screen.DOWNLOADS -> downloads()
                    Screen.DETAILS -> details?.let { rows(detailRows(it), keepScroll = true) }
                    Screen.HOME -> showHome(keepScroll = true)
                    else -> trackList?.let { rows(listRows(it), keepScroll = true) }
                }
                toast("Трек обновлён в Яндекс Музыке")
            }
        }
    }

    internal fun chooseVersion(track: Track) {
        val uid = store.requireUser().uid
        val current = store.files.selectedVersion(uid, track.id)
        val options = buildList {
            add("Авто" to "auto")
            if (track.originalAvailable != false && !track.unavailable) add("Яндекс Музыка" to "original")
            if (store.allowsPluginAudio(uid, track.id) && store.versions.hasAudio(track.id)) {
                add((if (store.versions.isCatalogTrack(track.id)) "Каталог Tune" else "Без цензуры") to "alternate")
            }
            if (store.files.hasReplacement(track) || store.personal.hasBundled(track.id)) add("Моя подмена" to "local")
        }
        val selected = options.indexOfFirst { it.second == current }.takeIf { it >= 0 } ?: 0
        choose("Версия трека", options.map { it.first }, selected) { index ->
            store.files.selectVersion(track, options[index].second)
            reloadVersion(track.id)
        }
    }

    internal fun reloadVersion(trackId: String) {
        val args = Bundle().apply { putString("track", trackId) }
        controller?.sendCustomCommand(androidx.media3.session.SessionCommand(QueueItems.RELOAD_VERSION, Bundle.EMPTY), args)
    }

    private fun setAlternateEnabled(enabled: Boolean) {
        store.alternateEnabled = enabled
        home = null
        homeLoaded = false
        searchPages.clear()
        action {
            val ready = !enabled || store.refreshVersions()
            if (store.alternateEnabled != enabled) return@action
            if (!ready) {
                if (!store.offline) toast("Не удалось загрузить список треков без цензуры")
                return@action
            }
        }
    }

    private fun setCatalogEnabled(enabled: Boolean) {
        store.catalogEnabled = enabled
        home = null
        homeLoaded = false
        searchPages.clear()
        action {
            val ready = !enabled || store.refreshVersions(forceCatalog = true)
            if (store.catalogEnabled != enabled) return@action
            if (!ready) {
                if (!store.offline) toast("Не удалось загрузить каталог Tune")
                return@action
            }
        }
    }

    private fun pickPlaylist(tracks: List<Track>, done: () -> Unit = {}) {
        action {
            val uid = store.requireUser().uid
            val cards = store.online { playlists(uid) }
            val dark = playerPanel != null
            val style = if (dark) TuneUi(this) else ui
            val body = style.column()
            val sheet = bottomSheet(body, dark = dark, scrollContent = false)
            body.addView(FrameLayout(this).apply {
                val heading = if (tracks.size == 1) "Добавить в плейлист" else "Добавить в плейлист: ${tracks.size}"
                addView(style.line(heading, 17, bold = true).apply { gravity = Gravity.CENTER },
                    FrameLayout.LayoutParams(-1, -1).apply { marginStart = style.dp(80); marginEnd = style.dp(80) })
                addView(style.line("Отмена", 16, style.palette.accentText, bold = true).apply {
                    gravity = Gravity.CENTER
                    setPadding(style.dp(14), 0, style.dp(14), 0)
                    background = style.touch()
                    isFocusable = true
                    pressFeedback(.94f)
                    setOnClickListener { sheet.dismiss() }
                }, FrameLayout.LayoutParams(-2, -1, Gravity.END).apply { marginEnd = style.dp(4) })
            }, style.full(52))
            val rows = style.column().apply { setPadding(0, style.dp(4), 0, style.dp(12)) }
            rows.addView(style.row().apply {
                setPadding(style.dp(16), style.dp(8), style.dp(16), style.dp(8))
                background = style.touch()
                isFocusable = true
                pressFeedback(.96f)
                addView(IconView(this@MainActivity, Symbol.ADD, Color.BLACK).apply {
                    iconSize = 20
                    background = style.shape(style.palette.accent, 10)
                }, LinearLayout.LayoutParams(style.dp(50), style.dp(50)))
                addView(style.line("Новый плейлист", 16, bold = true).apply {
                    setPadding(style.dp(12), 0, 0, 0)
                }, style.weight())
                setOnClickListener {
                    sheet.dismiss()
                    input("Новый плейлист", "", "Название") { title ->
                        action {
                            val card = store.online { createPlaylist(uid, title) }
                            store.changeLocalPlaylist(card)
                            store.editPlaylistTracks(card, tracks)
                            toast("Добавлено в «${card.title}»")
                            done()
                        }
                    }
                }
            }, style.full())
            cards.forEach { card ->
                val sub = if (card.trackCount > 0) trackCount(card.trackCount) else card.subtitle.ifBlank { "Плейлист" }
                rows.addView(style.row().apply {
                    setPadding(style.dp(16), style.dp(8), style.dp(16), style.dp(8))
                    background = style.touch()
                    isFocusable = true
                    pressFeedback(.96f)
                    addView(style.art(card.cover, 120, corner = 10), LinearLayout.LayoutParams(style.dp(50), style.dp(50)))
                    addView(style.column().apply {
                        setPadding(style.dp(12), 0, 0, 0)
                        addView(style.line(card.title, 16, bold = true))
                        addView(style.space(3))
                        addView(style.line(sub, 14, style.palette.muted))
                    }, style.weight())
                    setOnClickListener {
                        sheet.dismiss()
                        action {
                            store.editPlaylistTracks(card, tracks)
                            toast("Добавлено в «${card.title}»")
                            done()
                        }
                    }
                }, style.full())
            }
            val scroller = ScrollView(this).apply {
                isVerticalScrollBarEnabled = false
                overScrollMode = View.OVER_SCROLL_NEVER
                addView(rows, FrameLayout.LayoutParams(-1, -2))
            }
            body.addView(scroller, LinearLayout.LayoutParams(-1, 0, 1f))
            val usable = android.graphics.Rect().also(window.decorView::getWindowVisibleDisplayFrame)
            rows.measure(
                View.MeasureSpec.makeMeasureSpec(usable.width().coerceAtLeast(style.dp(320)), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            val sheetHeight = minOf(style.dp(52) + rows.measuredHeight, (usable.height() * .74f).toInt()).coerceAtLeast(style.dp(160))
            sheet.window?.setWindowAnimations(R.style.TuneSheetAnimation)
            sheet.show()
            sheet.window?.setLayout(-1, sheetHeight)
        }
    }

    private fun downloadFile(track: Track, flacOnly: Boolean = false) {
        if (fileExportJob?.isActive == true || documentTrack != null) {
            toast("Дождитесь сохранения предыдущего файла")
            return
        }
        val uid = userId ?: return
        fileExportJob = action {
            val files = store.files
            if (flacOnly) {
                toast("Проверяю запись FLAC…")
                files.prepareFlacExport(track)
                lifecycle.withResumed {
                    if (userId == uid && documentTrack == null) export(track, "flac", true)
                    else store.files.cancelFlacExport()
                }
                return@action
            }
            suspend fun format() = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { files.extension(track) }
            if (format() == null) {
                if (userId != uid) return@action
                files.enqueue(listOf(track), forExport = true)
                toast(if (files.paused.value) "Возобновите загрузки в коллекции" else "После загрузки выберите папку")
                val entry = files.status.first { state ->
                    state[track.id]?.error != null || track.id !in state
                }[track.id]
                entry?.error?.let { throw MusicError(it) }
            }
            if (userId != uid) return@action
            val ext = format() ?: throw MusicError("Загрузка отменена или запись недоступна")
            lifecycle.withResumed {
                if (userId == uid && documentTrack == null) export(track, ext)
            }
        }
    }

    private fun export(track: Track, ext: String, prepared: Boolean = false) {
        explicitFlac = prepared
        exportOwner = userId
        exportExtension = ext
        documentTrack = track
        val title = listOf(track.artistText, track.title).filter(String::isNotBlank).joinToString(" - ")
            .replace(Regex("""[\\/:*?"<>|]"""), "_").take(150)
        exportAudio.launch(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType(when (ext) { "mp3" -> "audio/mpeg"; "m4a" -> "audio/mp4"; else -> "audio/$ext" })
            .putExtra(Intent.EXTRA_TITLE, "$title.$ext"))
    }

    private fun shareCard(card: Card) {
        action { asisLinks.verifiedShare(card, store)?.let(::share) }
    }

    internal fun shareTrack(track: Track) {
        if (track.publicLink() != null) {
            action { asisLinks.verifiedShare(track, store)?.let(::share) }
            return
        }
        val caption = track.shareCaption()
        if (caption.isBlank()) return toast("У трека нет публичной ссылки или названия")
        tuneConfirm("Отправить название?", "Отправить",
            "У записи нет публичной ссылки. Получатель увидит только этот текст.\n\n$caption") { share(caption) }
    }

    internal fun share(url: String) {
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, url), null))
    }

    internal fun browser(url: String) {
        if (Uri.parse(url).scheme != "https") return
        try {
            startActivity(Intent.createChooser(Intent(Intent.ACTION_VIEW, Uri.parse(url)), null)
                .putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(ComponentName(this, MainActivity::class.java))))
            if (playerPanel?.lyricsVisible == true && url.startsWith("https://genius.com/search?")) {
                val track = currentTrack()
                val uid = store.profile.value?.uid
                if (track != null && uid != null && url == geniusSearchUrl(track)) geniusReturn = uid to track.id
            }
        } catch (_: android.content.ActivityNotFoundException) { toast("Браузер не найден") }
    }

    internal fun rate(track: Track, dislike: Boolean = false) {
        root.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
        action {
            val add = store.rate(track, dislike)
            if (dislike && add && currentTrack()?.id == track.id && QueueItems.context(controller?.currentMediaItem).wave != null) next()
            if (route.screen == if (dislike) Screen.DISLIKES else Screen.LIKES) load()
            if (route.screen == Screen.LIBRARY) library()
        }
    }

    internal fun openWavePreferences() {
        openSettingsGroups.add("Моя волна")
        push(Screen.SETTINGS)
        root.post { if (route.screen == Screen.SETTINGS) settingsDirectory?.showSection("Моя волна") }
    }

    private fun settings(loadAi: Boolean = true, force: Boolean = false) {
        if (coverMotion?.isRunning == true) coverMotion?.end()
        val account = store.profile.value ?: return
        if (!force && lyricsMirrorField?.hasFocus() == true) {
            pendingSettingsRefresh = true
            return
        }
        if (force) lyricsMirrorField?.clearFocus()
        pendingSettingsRefresh = false
        val scroll = settingsScroll ?: return
        val body = settingsBody ?: return
        val directory = settingsDirectory ?: return
        settingsOutput = store.bluetoothOutput()
        settingsProfile = store.tasteRoute(userId.orEmpty())
        directory.begin()
        val prefs = store.preferences
        val qualities = soundQualityOptions
        val appearanceOptions = listOf("system" to "Как в системе", "dark" to "Тёмная", "light" to "Светлая")
        val destructive = if (ui.palette.light) 0xffba2828.toInt() else 0xffff6861.toInt()
        val downloaded = store.files.downloaded()
        val savedScrollY = restorePosition?.offset ?: scroll.scrollY
        restorePosition = null
        lyricsMirrorField = null
        body.removeAllViews()
        buildList {
            availableUpdate?.let { update ->
                add(settingsGroupView("Доступна версия ${update.version}") {
                    line("Обновить приложение", color = ui.palette.accentText) { showUpdate(update) }
                })
            }
            add(directory.section("Аккаунт", Symbol.ACCOUNT, account.name.ifBlank { "Профиль Яндекса" },
                "Без Плюса Яндекс отдаёт только отрывки треков.", keywords = "профиль вход подписка плюс") {
                add(lineView().apply {
                    addView(ui.text(account.name.take(1).uppercase(), 20, Color.BLACK, bold = true).apply {
                        gravity = Gravity.CENTER
                        background = ui.shape(ui.palette.accent, 24)
                    }, LinearLayout.LayoutParams(ui.dp(46), ui.dp(46)))
                    addView(ui.column().apply {
                        setPadding(ui.dp(14), 0, ui.dp(8), 0)
                        addView(ui.text(account.name, 17, bold = true))
                        if (account.login.isNotBlank()) {
                            addView(ui.space(3))
                            addView(ui.text(account.login, 14, ui.palette.muted))
                        }
                    }, ui.weight())
                    addView(ui.text(if (account.plus) "Плюс активен" else "Без Плюса", 13,
                        if (account.plus) Color.BLACK else ui.palette.text, bold = true).apply {
                        background = ui.shape(if (account.plus) ui.palette.accent else ui.palette.lifted, 16)
                        setPadding(ui.dp(10), ui.dp(5), ui.dp(10), ui.dp(5))
                    })
                })
                store.accounts().filterNot { it.uid == account.uid }.forEach { saved ->
                    line(saved.name.ifBlank { saved.login }, "Переключиться", Symbol.ACCOUNT,
                        keywords = "сменить аккаунт") { action { store.switchAccount(saved) } }
                }
                line("Добавить аккаунт", color = ui.palette.accentText) {
                    login.launch(Intent(this@MainActivity, LoginActivity::class.java).putExtra(LoginActivity.ADD_ACCOUNT, true))
                }
                line("Выйти из аккаунта", color = destructive) {
                    confirm("Выйти из аккаунта?", "Выйти") {
                        store.logout()
                        CookieManager.getInstance().removeAllCookies(null)
                    }
                }
            })
            add(directory.section("Медиатека", Symbol.LIBRARY, "Мои файлы и каталоги",
                "За раз можно добавить до 300 файлов. Для замены звука выберите «Подменить аудиофайл» в меню песни. Записи из дополнительных каталогов загружаются с GitHub, обложки могут приходить с Яндекса, GitHub, Genius и jsDelivr.",
                notice = "При загрузке из каталогов GitHub видит IP и путь к треку.") {
                line("Добавить песню",icon = Symbol.ADD,chevron = true) { openPersonalEditor() }
                line("Добавить из папки",icon = Symbol.FILE,chevron = true) {
                    val owner = userId ?: return@line
                    if (batch.pickerOwner != null) return@line
                    batch.pickerOwner=owner
                    try {
                        personalFolder.launch(null)
                    } catch (e: RuntimeException) {
                        batch.pickerOwner=null
                        recordPickerFailure("folder",e)
                        chooseFolderFallback(owner)
                    }
                }
                line("Дубли песен",icon = Symbol.NOTE,chevron = true) { manageCopies() }
                line("Добавить несколько файлов",icon = Symbol.FILE,chevron = true) {
                    if (batch.pickerOwner != null) return@line
                    batch.pickerOwner = userId
                    importPersonal.launch(arrayOf("audio/*"))
                }
                line("Из медиатеки Android",icon = Symbol.NOTE,chevron = true,keywords = "файлы USB магнитола") {
                    if (batch.pickerOwner != null) return@line
                    batch.pickerOwner = userId
                    importPersonal.localAudio()
                }
                toggle("Без цензуры", store.alternateEnabled, keywords = "замена оригинал github", change = ::setAlternateEnabled)
                toggle("Каталог Tune", store.catalogEnabled, keywords = "дополнительный каталог github", change = ::setCatalogEnabled)
                line("Статистика", icon = Symbol.STATS, chevron = true, keywords = "сколько минут слушал") { push(Screen.STATS) }
            })
            add(directory.section("Оформление", Symbol.PHOTO, "Темы, цвет и шкала трека",
                "В окнах выбора цвета и шкалы сравните варианты. Для сохранения нажмите «Применить». Фоновая тема меняется сразу при выборе.") {
                add(AsisThemes.gallery(ui, prefs) {
                    if (ui.palette.light != lightMode) {
                        reopenSettings = true
                        recreate()
                    }
                }.also { themeDimSlider = it.dim }, "Темы", "фон анимация затемнение " + AsisThemes.all.joinToString(" ") { it.name })
                if (!BuildConfig.IS_WATCH) toggle("Подстраивать цвета под обложку",
                    prefs.getBoolean(CoverSwatch.PREFERENCE, false),
                    "Цвета приложения будут плавно меняться вместе с музыкой",
                    keywords = "динамическая тема палитра цвет обложки") { enabled ->
                    prefs.edit().putBoolean(CoverSwatch.PREFERENCE, enabled).apply()
                    if (enabled && ::miniPager.isInitialized) miniPager.refreshAccent()
                    else applyCoverColor(null)
                    settings(loadAi = false, force = true)
                }
                line("Цвет приложения", AppAccents.base.name, icon = Symbol.CIRCLE,
                    color = ui.palette.accentText, chevron = true, keywords = "акцент неон розовый жёлтый") {
                    chooseAccent { color ->
                        prefs.edit().putInt("appAccent", color).apply()
                        AppAccents.select(color)
                        reopenSettings = true
                        recreate()
                    }
                }
                toggle("Окантовка «Моей волны»", store.waveTitleOutline,
                    "Рамка и лёгкая заливка на главной и в плеере") {
                    store.waveTitleOutline = it
                    syncHomeTitle()
                    playerPanel?.update()
                }
                trackScalePicker(this@MainActivity, prefs) { settings(loadAi = false, force = true) }
                settingsPicker("Стандартная тема", appearance, appearanceOptions) {
                    prefs.edit().putString("appearance", it).apply()
                    AsisThemes.select(prefs, AsisThemes.STANDARD)
                    reopenSettings = true
                    recreate()
                }
            })
            add(directory.section("Звук", Symbol.SPEAKER, "Эквалайзер, DJ и качество",
                "DJ подбирает переход по ритму и вокалу. Отключите DJ, чтобы настроить обычное автосведение. В Pure Audio эффекты отключены. Максимальное качество зависит от записи. Lossless увеличивает расход трафика.") {
                line("Эквалайзер и эффекты", icon = Symbol.SETTINGS, chevron = true,
                    keywords = "бас частоты эквалайзер реверб 8d скорость темп вибрация тон") {
                    SoundSheet(this@MainActivity, quickControls = false).show {
                        if (route.screen == Screen.SETTINGS) settings(loadAi = false, force = true)
                    }
                }
                mixOptions(prefs, this@MainActivity) { settings(loadAi = false, force = true) }
                normalization(prefs)
                boost(prefs)
                settingsPicker("При прослушивании", store.streamQuality, qualities) { store.streamQuality = it; settings(loadAi = false, force = true) }
                settingsPicker("При скачивании", store.downloadQuality, qualities) { store.downloadQuality = it; settings(loadAi = false, force = true) }
                line("Мои FLAC", icon = Symbol.NOTE, chevron = true) { showDownloadAudit() }
            })
            add(directory.section("Устройства", Symbol.OUTPUT, "Часы, ПК и синхронизация",
                "Для обмена с ПК подключите устройства к одной сети Wi-Fi.") {
                toggle("Синхронизация очереди", store.ynison.enabled,
                    "Текущий трек и позиция в вашем аккаунте Яндекс Музыки", keywords = "яндекс позиция трек") { enabled ->
                    if (enabled && controller == null && controllerFuture == null) connectPlayer()
                    store.ynison.enable(enabled)
                }
                line("Часы Galaxy Watch", icon = Symbol.CLOCK, chevron = true, keywords = "wearplay wear os самсунг установка") { showWatchLink() }
                line("Обмен с ПК", icon = Symbol.OUTPUT, chevron = true, keywords = "windows синхронизация компьютер wifi") { libraryExchange() }
                line("Пульт компьютера", icon = Symbol.LINK, chevron = true, keywords = "управление с телефона windows linux ПК wifi wi-fi qr") { pcRemotePanel() }
            })
            val tuning = store.wavePrefs()
            add(directory.section("Моя волна", Symbol.WAVE, "Подбор, формат и калибровка",
                "Настройки применяются к следующим подборкам на этом устройстве. В режиме пульта музыку подбирает компьютер по своим настройкам.",
                keywords = "жанры артисты рекомендации") {
                fun heading(label: String) {
                    add(ui.text(label, 15, ui.palette.accentText, bold = true).apply {
                        setPadding(ui.dp(16), ui.dp(18), ui.dp(16), ui.dp(4))
                    })
                }
                fun updateTuning(change: (WavePreferences) -> WavePreferences) {
                    if (store.profile.value?.uid != account.uid) return
                    waveReturn.clear()
                    store.saveWavePrefs(change(store.wavePrefs()))
                    if (route.screen == Screen.SETTINGS) settings(loadAi = false, force = true)
                }
                line(Screen.WAVE_ROOMS.label, "Пригласить друга", icon = Symbol.WAVE,
                    chevron = true, keywords = "друзья участники приглашение ссылка вместе общая волна") {
                    push(Screen.WAVE_ROOMS)
                }
                toggle("Подбор ASIS", tuning.enabled,
                    if (tuning.enabled) "На этом устройстве ASIS меняет порядок рекомендаций со следующей подборки."
                    else "Включите, чтобы настроить новинки, повторы и учёт вкуса на этом устройстве.",
                    keywords = "Подбор на телефоне локальная настройка рекомендаций умная волна обучение свежие релизы повторы калибровка Bluetooth") { value ->
                    updateTuning { it.copy(enabled = value) }
                }
                heading("Что включать чаще")
                if (tuning.enabled) {
                    toggle("Больше свежих релизов", tuning.freshReleases, "Выше в очереди будут новые песни.", keywords = "новинки") { value ->
                        updateTuning { it.copy(freshReleases = value) }
                    }
                    toggle("Меньше повторов", tuning.spacing, "Недавние треки будут звучать реже.", keywords = "реже повторять") { value ->
                        updateTuning { it.copy(spacing = value) }
                    }
                }
                toggle("Личные записи", prefs.getBoolean("personalWave",true), "Добавлять песни с этого устройства.", keywords = "файлы с телефона личные локальные добавленные песни") {
                    prefs.edit().putBoolean("personalWave",it).apply()
                }
                toggle("Мои загрузки в Яндексе", prefs.getBoolean("uploadsInWave", false),
                    "Из плейлиста «Мне нравится»", keywords = "загруженные свои песни") {
                    prefs.edit().putBoolean("uploadsInWave", it).apply()
                }
                toggle("Восстановленные треки", prefs.getBoolean("restoredInWave", true),
                    "Из каталога «Без цензуры»", keywords = "удаленные песни") {
                    prefs.edit().putBoolean("restoredInWave", it).apply()
                }
                toggle("Пропускать ИИ-треки", tuning.skipAi, "На этом устройстве исключать песни с известной меткой ИИ.", keywords = "фильтр нейросети ai") { value ->
                    updateTuning { it.copy(skipAi = value) }
                }
                settingsPicker("Формат волны", store.waveFormatMode, waveFormatModes) {
                    store.waveFormatMode = it
                    settings(loadAi = false, force = true)
                }
                toggle("Меньше ИИ в аккаунте Яндекса", reduceAi == true,
                    if (store.offline) "Для изменения нужен интернет." else "Яндекс будет рекомендовать меньше таких песен на всех устройствах аккаунта.", enabled = reduceAi != null && !store.offline) { enabled ->
                    action(onError = { toast(it); settings(loadAi = false, force = true) }) {
                        store.online { setReduceAi(enabled) }
                        waveReturn.clear()
                        reduceAi = enabled
                        if (route.screen == Screen.SETTINGS) settings(loadAi = false, force = true)
                    }
                }
                heading("Как учитывать мой вкус")
                if (tuning.enabled) {
                    line("Выбрать любимые песни", "${tuning.examples.size} / $WAVE_HINTS", icon = Symbol.NOTE,
                        chevron = true, keywords = "калибровка выбрать песни треки ориентиры отрывки") { waveCalibration() }
                    toggle("Учитывать, как я слушаю", tuning.learn, "Дослушивания повышают шанс похожих песен. Ранний пропуск скрывает песню на 48 часов.", keywords = "обучение пропуски дослушивания") { value ->
                        updateTuning { it.copy(learn = value) }
                    }
                    toggle("Учитывать время и звучание", tuning.smart, "Учитывать время суток, темп и энергию песен. Для учёта истории включите «Учитывать, как я слушаю».", keywords = "умная волна эксперимент подбор по звучанию темп жанры") { value ->
                        updateTuning { it.withSmart(value) }
                    }
                } else {
                    add(ui.text("Для выбора песен и обучения включите «Подбор ASIS».", 14, ui.palette.muted).apply { setPadding(ui.dp(16),0,ui.dp(16),ui.dp(8)) })
                }
                if (!BuildConfig.IS_WATCH) {
                    heading("В машине и наушниках")
                    if (!tuning.enabled || !tuning.smart) {
                        add(ui.text("Для профилей выходов включите «Подбор ASIS» и «Учитывать время и звучание».", 14, ui.palette.muted).apply { setPadding(ui.dp(16),0,ui.dp(16),ui.dp(8)) })
                    } else {
                        val accountId = userId.orEmpty()
                        val localKey = "fixedTaste:" + digest(accountId)
                        toggle(BUILTIN_PROFILE, prefs.getBoolean(localKey, carMode),
                            "Отдельный профиль волны для встроенного звука телефона или магнитолы.") {
                            prefs.edit().putBoolean(localKey, it).apply()
                            waveReturn.clear()
                            settings(loadAi = false, force = true)
                        }
                        val prefKey = "deviceTaste:"+digest(accountId)
                        if (android.os.Build.VERSION.SDK_INT >= 30) toggle("Учитывать Bluetooth-устройство",prefs.getBoolean(prefKey,false),
                            "В машине и наушниках будут разные предпочтения. Подключите устройство, чтобы настроить его профиль.") {
                            prefs.edit().putBoolean(prefKey,it).apply()
                            settings(loadAi = false, force = true)
                        }
                        store.tasteRoute(accountId)?.let { routeKey ->
                            val routeTitle = store.tasteRouteName(routeKey)
                            val name = prefs.getString("$routeKey:name",null) ?: routeTitle
                            toggle("Для компании",prefs.getBoolean("$routeKey:company",false),
                                "В следующей подборке будет больше спокойных песен. Громкость не изменится.") {
                                if (store.tasteRoute(accountId) == routeKey)
                                    prefs.edit().putBoolean("$routeKey:company",it).apply()
                            }
                            val fixed = prefs.getInt("$routeKey:color", 0)
                            if (routeKey != localTasteKey(accountId)) line("Цвет устройства", AppAccents.choices.firstOrNull { it.color == fixed }?.name ?: "Как в приложении") {
                                chooseAccent(routeKey) { color ->
                                    if (store.tasteRoute(accountId) == routeKey) {
                                        prefs.edit().putInt("$routeKey:color",color).apply()
                                        settings(loadAi = false)
                                    }
                                }
                            }
                            line("Активный профиль",name, keywords = "Название профиля") {
                                val input = EditText(this@MainActivity).apply { setText(name) }
                                android.app.AlertDialog.Builder(this@MainActivity).setTitle("Профиль звука").setView(input)
                                    .setPositiveButton("Сохранить") { _,_ ->
                                        if (store.tasteRoute(accountId) == routeKey)
                                            prefs.edit().putString("$routeKey:name",input.text.toString().trim().take(32).ifBlank { routeTitle }).apply()
                                        settings(loadAi=false,force=true)
                                    }.setNegativeButton("Отмена",null).show()
                            }
                            line("Сбросить профиль выхода", name, color = destructive) {
                                tuneConfirm("Сбросить профиль «$name»?", "Сбросить профиль",
                                    "Удалятся история и пропуски этого выхода, выключится режим «Для компании». Название, лайки и другие профили сохранятся.", destructive = true) {
                                    if (store.profile.value?.uid == account.uid && store.tasteRoute(accountId) == routeKey) {
                                        prefs.edit().remove(routeKey).remove("$routeKey:skip").remove("$routeKey:company").apply()
                                        waveReturn.clear()
                                        settings(loadAi=false,force=true)
                                    }
                                }
                            }
                        }
                    }
                }
                heading("Главная")
                toggle("Подборки на главной", prefs.getBoolean("waveWheel", true), "По настроению, жанрам и артистам") {
                    prefs.edit().putBoolean("waveWheel", it).apply()
                    cachedHomeWaveHead = null
                    cachedHomeRows = null
                }
                toggle("ИИ-подсказки о треках", prefs.getBoolean("waveWords", false), "Показывать факты о треках под Моей волной") {
                    prefs.edit().putBoolean("waveWords", it).apply()
                    if (!it) store.waveExtras.stopWords()
                    updateWordCard()
                }
                heading("История и сброс")
                line("Очистить историю подбора", color = destructive, keywords = "сбросить обучение") {
                    tuneConfirm("Очистить историю подбора?", "Сбросить",
                        "Удалятся сигналы за последние 14 дней на этом устройстве. Лайки, выбранные песни и профили Bluetooth сохранятся.", destructive = true) {
                        if (store.profile.value?.uid == account.uid) {
                            waveReturn.clear()
                            store.clearWaveLearning(onlyRecommendations = true)
                            toast("История обучения очищена")
                        }
                    }
                }
            })
            val lyricsActive = store.externalLyrics.enabled
            val lrclibActive = prefs.getBoolean("lyricsLRCLIB",true)
            val neteaseActive = prefs.getBoolean("lyricsNetEase",false)
            val providers = listOfNotNull("LRCLIB".takeIf { lrclibActive }, "NetEase".takeIf { neteaseActive },
                "MogText".takeIf { prefs.getBoolean("lyricsMogText",false) })
            val lyricSummary = when {
                !lyricsActive -> "Автопоиск выключен"
                providers.isEmpty() -> "Выберите источник"
                else -> providers.joinToString(" · ")
            }
            add(directory.section("Тексты песен", Symbol.LYRICS, lyricSummary,
                "Если у Яндекса нет синхронного текста, поиск по умолчанию обращается к LRCLIB. Личные файлы не отправляются. Для фоновой синхронизации сначала нажмите «Распознавать слова» на треке без разметки. Обработка идёт на устройстве и расходует заряд.",
                notice = "При автопоиске внешние сервисы получают название трека и исполнителей.",
                keywords = "слова lyrics синхронизация текст песни источники приоритет") {
                lyricsPreferences()
            })
            add(directory.section("Загрузки", Symbol.DOWNLOAD, "Офлайн и память",
                "В режиме «Только по Wi-Fi» загрузки ждут подключения к Wi-Fi. Автозагрузку отдельного плейлиста можно включить в его меню. Кэш хранится отдельно от скачанных треков.",
                keywords = "память хранилище") {
                toggle("Только по Wi-Fi", store.wifiOnly, keywords = "wifi вайфай сеть трафик") { store.wifiOnly = it }
                toggle("Скачивать «Мне нравится»", store.autoDownload()) { store.setAutoDownload(enabled = it) }
                toggle("Офлайн-режим", store.offline) {
                    waveReturn.clear()
                    store.offline = it
                    homeLoaded = false
                    settings(loadAi = !it, force = true)
                    if (!it) action { store.refreshAccount(); store.refreshVersions() }
                }
                line("Скачанная музыка", settingsStorage?.first?.let(::fileSize).orEmpty(), chevron = true) { push(Screen.STORAGE) }
                line("Кэш", settingsStorage?.second?.let(::fileSize).orEmpty())
                line("Очистить кэш", color = ui.palette.accentText) {
                    action {
                        store.files.clearStreamCache()
                        clearImageCache()
                        refreshSettingsStorage()
                    }
                }
                line("Удалить всю скачанную музыку", color = destructive, enabled = downloaded.isNotEmpty()) {
                    confirm("Удалить всю скачанную музыку?", "Удалить") {
                        action { downloaded.forEach { store.files.remove(it) }; refreshSettingsStorage() }
                    }
                }
            })
            add(directory.section("Приложение", Symbol.GEAR, "ASIS ${BuildConfig.VERSION_NAME} · Обновления",
                "Проверка версии не передаёт аккаунт Яндекса и историю прослушивания. Установку подтверждаете вы.",
                notice = "Обновления проверяются через GitHub.", keywords = "обновления версия правовая информация лицензии") {
                toggle("Проверять при запуске", prefs.getBoolean("updatesAtStart", true)) { enabled ->
                    prefs.edit().putBoolean("updatesAtStart", enabled).apply()
                    if (enabled) checkForUpdates() else if (!manualUpdatePending) updateCheck?.cancel()
                }
                if (carMode && store.localRole() == null) {
                    line("Выключить режим автомагнитолы", icon = Symbol.CLOSE) {
                        prefs.edit().putBoolean(CarDisplay.ENABLED, false).apply()
                        applyCarLayout()
                    }
                }
                line("Правовая информация", chevron = true) { showAsisLegal() }
                line("Что нового", chevron = true) { push(Screen.CHANGES) }
                if (AppUpdates.configured) line("Проверить обновления") { checkForUpdates(manual = true) }
                line("Журнал ошибок", chevron = true) { push(Screen.ERROR_LOG) }
                line("ASIS", BuildConfig.VERSION_NAME) {
                    if (store.localRole() == null && versionTaps.hit(android.os.SystemClock.elapsedRealtime())) {
                        promptLocalAccess { settings(loadAi = false, force = true) }
                    }
                }
            })
            store.localRole()?.let { role ->
                add(directory.section("HQ Audio", Symbol.SPEAKER, "Автозвук и доступ") {
                    CarDisplay.settings(this@MainActivity, this) { settings(loadAi = false, force = true) }
                    line("Настройка сцены", icon = Symbol.SPEAKER, chevron = true) { showHqAudio() }
                    line("Эталонные записи SQ", icon = Symbol.NOTE, chevron = true) { showSqReferences() }
                    if (role == LocalRole.ADMIN) line("Администратор", icon = Symbol.GEAR, chevron = true) {
                        showAdminTools { settings(loadAi = false, force = true) }
                    }
                    if (role == LocalRole.HQ) line("Ввести другой код", icon = Symbol.UNLOCK, chevron = true) {
                        promptLocalAccess { settings(loadAi = false, force = true) }
                    }
                    line("Заблокировать раздел", icon = Symbol.LOCK) {
                        confirm("Заблокировать раздел?", "Заблокировать") {
                            store.lockLocalAccess()
                            if (carMode) applyCarLayout() else settings(loadAi = false, force = true)
                        }
                    }
                })
            }
        }.forEach { group -> body.addView(group, ui.full()) }
        directory.finish()
        pageHasRows = true
        if (returnToCarSettings) {
            returnToCarSettings = false
            scroll.post {
                val rows = arrayListOf<View>()
                body.findViewsWithText(rows, "Режим автомагнитолы", View.FIND_VIEWS_WITH_TEXT)
                rows.firstOrNull()?.let { target ->
                    val rect = android.graphics.Rect()
                    target.getDrawingRect(rect)
                    body.offsetDescendantRectToMyCoords(target, rect)
                    scroll.scrollTo(0, (rect.top - ui.dp(22)).coerceAtLeast(0))
                }
            }
        } else if (savedScrollY > 0) scroll.post { scroll.scrollTo(0, savedScrollY) }
        if (settingsStorage == null && settingsStorageJob?.isActive != true) refreshSettingsStorage()
        if (loadAi && reduceAi == null && !store.offline) {
            val uid = account.uid
            action(onError = {}) {
                val loaded = store.online { reduceAi() }
                if (userId == uid && route.screen == Screen.SETTINGS) {
                    reduceAi = loaded
                    settings(loadAi = false)
                }
            }
        }
    }

    private fun checkForUpdates(manual: Boolean = false) {
        if (!AppUpdates.configured || userId == null) return
        if (!manual && !store.preferences.getBoolean("updatesAtStart", true)) return
        if (store.offline) {
            if (manual) toast("Включён офлайн-режим")
            return
        }
        if (manual) manualUpdatePending = true
        if (updateCheck?.isActive == true) return
        val now = android.os.SystemClock.elapsedRealtime()
        // Ignore quick picker/installer returns. A manual check always goes through.
        if (!manual && lastUpdateCheck > 0 && now - lastUpdateCheck < 120_000L) return
        lastUpdateCheck = now
        val account = userId
        updateCheck = lifecycleScope.launch {
            try {
                val update = AppUpdates.check()
                if (account != userId || store.offline || isDestroyed || isFinishing) return@launch
                availableUpdate = update
                if (update != null && (manualUpdatePending || announcedUpdate != update.code)) {
                    if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) showUpdate(update)
                } else if (manualUpdatePending && update == null) {
                    toast("Установлена последняя версия ASIS")
                }
                when (route.screen) {
                    Screen.SETTINGS -> settings(loadAi = false)
                    Screen.LIBRARY -> library()
                    else -> Unit
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (manualUpdatePending) toast((e as? MusicError)?.message ?: "Не удалось связаться с GitHub")
            } finally {
                manualUpdatePending = false
            }
        }
    }

    private fun showUpdate(update: AppUpdate) {
        if (isFinishing || isDestroyed || updatePrompt?.showing == true) return
        if (store.offline) { toast("Включён офлайн-режим"); return }
        announcedUpdate = update.code
        updatePrompt = UpdatePrompt(this, update).also { it.show() }
    }

    private fun changes() {
        rows(buildList {
            releaseHistory.forEach { release ->
                add(heading("ASIS ${release.version}"))
                release.phone.forEach { add(note(it)) }
            }
        })
    }

    private fun settingsGroupView(title: String = "", footer: String = "", content: SettingsGroup.() -> Unit): View =
        SettingsGroup(ui, title, footer).apply(content).view

    private fun <T> SettingsGroup.settingsPicker(title: String, selected: T, options: List<Pair<T, String>>, onSelect: (T) -> Unit) {
        val index = options.indexOfFirst { it.first == selected }
        val aliases = when (title) {
            "Плавный переход" -> "кроссфейд crossfade длительность секунды"
            "При прослушивании", "При скачивании", "Формат волны" -> "качество музыки flac флак lossless"
            else -> ""
        }
        line(title, options.getOrNull(index)?.second.orEmpty(), chevron = true,
            keywords = aliases + " " + options.joinToString(" ") { it.second }) {
            choose(title, options.map { it.second }, index) { onSelect(options[it].first) }
        }
    }

    private fun saveLyricsMirror(field: EditText, quiet: Boolean = false) {
        val prefs = store.preferences
        val address = field.text.toString().trim()
        val normalized = if (address.isBlank()) "" else lyricsMirror(address)
        if (normalized != null) {
            if (prefs.getString("lyricsMirror", "").orEmpty() != normalized) {
                prefs.edit().putString("lyricsMirror", normalized).apply()
            }
            if (!quiet && field.text.toString() != normalized) {
                field.setText(normalized)
                field.setSelection(normalized.length)
            }
        } else if (!quiet) {
            val saved = prefs.getString("lyricsMirror", "").orEmpty()
            field.setText(saved)
            field.setSelection(saved.length)
            toast("Введите адрес HTTPS")
        }
    }

    private fun SettingsGroup.lyricsPreferences() {
        val prefs = store.preferences
        val state = LyricSettingsVisibility(store.externalLyrics.enabled,
            prefs.getBoolean("lyricsLRCLIB", true), prefs.getBoolean("lyricsNetEase", false))
        fun update(key: String, value: Boolean) {
            prefs.edit().putBoolean(key, value).apply()
            settings(loadAi = false, force = true)
        }
        toggle("Автопоиск текста", state.automatic, keywords = if (state.automatic) "автоматический" else
            "включить lrclib netease сначала зеркало поиск при скачивании") {
            update("lyricsExternal", it)
        }
        val byVoice = prefs.getBoolean("syncWords", true)
        toggle("Синхронизация по голосу", byVoice,
            "При открытии текста без меток ASIS скачает нужную модель Vosk один раз. Русская занимает 44 МБ, английская 39 МБ. Звук обрабатывается на устройстве.",
            keywords = "распознавание слов модель vosk автозагрузка") { update("syncWords", it) }
        if (byVoice) {
            toggle("Синхронизация в фоне", prefs.getBoolean("backgroundWords", false),
                "На устройстве, с дополнительным расходом заряда", keywords = "распознавание слов фоновая") {
                prefs.edit().putBoolean("backgroundWords", it).apply()
            }
        }
        if (!state.automatic) return
        toggle("LRCLIB", state.lrclib, keywords = if (!state.lrclib) "зеркало lrclib сначала netease" else "") {
            update("lyricsLRCLIB", it)
        }
        toggle("NetEase Cloud Music", state.netEase, keywords = if (!state.netEase) "сначала netease" else "") {
            update("lyricsNetEase", it)
        }
        toggle("MogText", prefs.getBoolean("lyricsMogText",false),
            "Если текста нет у других источников, сайт получит название песни и имена исполнителей. Без временных меток.") {
            update("lyricsMogText", it)
        }
        if (state.priority) toggle("Сначала NetEase", prefs.getBoolean("lyricsNetEaseFirst", false),
                keywords = "приоритет порядок источников") {
            prefs.edit().putBoolean("lyricsNetEaseFirst", it).apply()
        }
        if (state.canSearch || prefs.getBoolean("lyricsMogText",false)) {
            toggle("Искать при скачивании", prefs.getBoolean("lyricsOnDownload", false)) {
                prefs.edit().putBoolean("lyricsOnDownload", it).apply()
            }
            toggle("Искать даже при наличии текста Яндекса", prefs.getBoolean("lyricsAlways", false)) {
                prefs.edit().putBoolean("lyricsAlways", it).apply()
            }
        }
        if (state.mirror) {
            val mirror = prefs.getString("lyricsMirror", "").orEmpty()
            val field = EditText(this@MainActivity).apply {
                setSingleLine()
                textSize = 16f
                setTextColor(ui.palette.text)
                setHintTextColor(ui.palette.muted)
                highlightColor = AppAccents.tint(0x66)
                if (Build.VERSION.SDK_INT >= 29) {
                    textCursorDrawable = ui.shape(ui.palette.accentText, 1).apply { setSize(ui.dp(2), ui.dp(18)) }
                }
                hint = "Адрес зеркала LRCLIB"
                contentDescription = "Зеркало LRCLIB"
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                imeOptions = EditorInfo.IME_ACTION_DONE
                minimumHeight = ui.dp(28)
                setPadding(0, ui.dp(2), 0, ui.dp(2))
                setText(mirror)
                setSelection(mirror.length)
                background = null
                doAfterTextChanged { editable ->
                    val address = editable?.toString().orEmpty().trim()
                    val normalized = if (address.isBlank()) "" else lyricsMirror(address)
                    if (normalized != null && prefs.getString("lyricsMirror", "").orEmpty() != normalized) {
                        prefs.edit().putString("lyricsMirror", normalized).apply()
                    }
                }
                setOnEditorActionListener { _, action, event ->
                    if (action != EditorInfo.IME_ACTION_DONE && !(event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)) {
                        return@setOnEditorActionListener false
                    }
                    clearFocus()
                    hideKeyboard()
                    true
                }
                setOnFocusChangeListener { _, focused ->
                    if (!focused) {
                        saveLyricsMirror(this)
                        if (pendingSettingsRefresh && route.screen == Screen.SETTINGS) {
                            post {
                                if (route.screen == Screen.SETTINGS && lyricsMirrorField?.hasFocus() != true) {
                                    settings(loadAi = false)
                                }
                            }
                        }
                    }
                }
            }
            lyricsMirrorField = field
            add(lineView().apply {
                addView(field, ui.full())
                setOnClickListener {
                    if (field.requestFocus()) {
                        getSystemService(InputMethodManager::class.java).showSoftInput(field, InputMethodManager.SHOW_IMPLICIT)
                    }
                }
            }, "Зеркало LRCLIB", "адрес сервер")
        }
    }

    private fun fileSize(bytes: Long) = android.text.format.Formatter.formatFileSize(this, bytes)

    @OptIn(coil.annotation.ExperimentalCoilApi::class)
    private suspend fun clearImageCache() = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        imageLoader.diskCache?.clear()
        imageLoader.memoryCache?.clear()
    }

    @OptIn(coil.annotation.ExperimentalCoilApi::class)
    private fun refreshSettingsStorage() {
        settingsStorageJob?.cancel()
        val uid = userId
        settingsStorageJob = action(onError = {}) {
            val total = store.files.diskUsage().sumOf { it.second }
            val cache = store.files.streamCacheSize() + (imageLoader.diskCache?.size ?: 0L)
            if (uid == userId) {
                settingsStorage = total to cache
                if (route.screen == Screen.SETTINGS) settings(loadAi = false)
            }
        }
    }

    internal fun adminClearLog() { if (store.localRole() == LocalRole.ADMIN) errorLog.clear() }
    internal fun adminOpenLog() { if (store.localRole() == LocalRole.ADMIN) push(Screen.ERROR_LOG) }
    internal fun adminCheckUpdates() { if (store.localRole() == LocalRole.ADMIN) checkForUpdates(manual=true) }
    private fun errorLogRows() {
        rows(if (errorLog.isEmpty()) listOf(note("Ошибок пока нет")) else listOf(
            shortcut(Symbol.SHARE, "Скопировать журнал") {
                getSystemService(android.content.ClipboardManager::class.java)
                    .setPrimaryClip(android.content.ClipData.newPlainText("ASIS", errorLog.joinToString("\n")))
            },
        ) + errorLog.map(::note))
    }

    private fun openReplacement(target: ReplacementTarget) {
        hideKeyboard()
        closePlayer()
        stack.addLast(Route(Screen.REPLACEMENT, replacement = target))
        render()
    }

    private fun saveReplacement(target: ReplacementTarget, value: MetadataOverride?) {
        val uid = store.requireUser().uid
        store.overrides.write(uid, target.kind, target.id, value)
        home = null
        homeLoaded = false
        if (route.replacement == target) replacement(target)
        toast("Подмена сохранена")
    }

    private fun replacement(target: ReplacementTarget) {
        val uid = store.requireUser().uid
        val value = store.overrides.read(uid, target.kind, target.id)
        val hasAudio = target.track?.let { store.personal.hasBundled(it.id) || store.files.hasReplacement(it) } == true
        val modified = value != MetadataOverride() || hasAudio
        val destructive = if (ui.palette.light) 0xffba2828.toInt() else 0xffff6861.toInt()
        rows(buildList {
            add(Row.Layout {
                settingsGroupView(
                    "Название и исполнители",
                    "Пустые поля сохраняют данные каталога. Подмены действуют в ASIS на этом устройстве."
                ) {
                    line("Название", value.title.ifBlank { target.title }, chevron = true) {
                        input("Название", value.title, target.title) { saveReplacement(target, value.copy(title = it)) }
                    }
                    if (target.kind == "track") {
                        line("Исполнитель", value.artist.ifBlank { target.track?.artistText.orEmpty() }, chevron = true) {
                            input("Исполнитель", value.artist, target.track?.artistText.orEmpty()) { saveReplacement(target, value.copy(artist = it)) }
                        }
                    }
                }
            })
            add(Row.Layout {
                settingsGroupView("Обложка") {
                    line("Ссылка на обложку", value.cover.takeIf { it.startsWith("https://") }.orEmpty(), Symbol.LINK, chevron = true) {
                        input("Ссылка на обложку", value.cover.takeIf { it.startsWith("https://") }.orEmpty(), "https://") { link ->
                            val uri = Uri.parse(link)
                            if (uri.scheme == "https" && !uri.host.isNullOrBlank()) saveReplacement(target, value.copy(cover = link))
                            else toast("Нужна ссылка HTTPS")
                        }
                    }
                    line("Выбрать изображение", icon = Symbol.PHOTO, chevron = true) {
                        coverPickerTarget = target
                        localCoverDocument.launch("image/*")
                    }
                }
            })
            target.track?.let { track ->
                add(Row.Layout {
                    settingsGroupView("Аудио") {
                        line(if (hasAudio) "Заменить аудиофайл" else "Выбрать аудиофайл", if (hasAudio) "Файл выбран" else "",
                            Symbol.WAVE, chevron = true) {
                            attachRecording(track)
                        }
                    }
                })
            }
            if (target.kind != "track") {
                add(Row.Layout {
                    settingsGroupView(
                        if (target.kind == "album") "Порядок треков" else "Добавить на страницу исполнителя",
                        if (target.kind == "album") "Ссылки или номера треков в нужном порядке."
                        else "Добавленные треки и альбомы поднимутся в начало списков."
                    ) {
                        line(if (target.kind == "album") "Порядок треков" else "Добавить треки",
                            value.tracks.size.takeIf { it > 0 }?.toString().orEmpty(), Symbol.QUEUE, chevron = true) {
                            input("Треки", value.tracks.joinToString(", "), "Ссылки или номера треков") {
                                val ids = MetadataOverrides.ids(it, "track")
                                if (ids.isEmpty()) toast("Треки не распознаны") else saveReplacement(target, value.copy(tracks = ids))
                            }
                        }
                        if (target.kind == "artist") {
                            line("Добавить альбомы", value.albums.size.takeIf { it > 0 }?.toString().orEmpty(),
                                Symbol.LIBRARY, chevron = true) {
                                input("Альбомы", value.albums.joinToString(", "), "Ссылки или номера альбомов") {
                                    val ids = MetadataOverrides.ids(it, "album")
                                    if (ids.isEmpty()) toast("Альбомы не распознаны") else saveReplacement(target, value.copy(albums = ids))
                                }
                            }
                        }
                    }
                })
            }
            if (target.kind != "artist" || modified) {
                add(Row.Layout {
                    settingsGroupView {
                        if (target.kind != "artist" && !PersonalSongs.personalId(target.id)) toggle("Применять данные FckCensor", value.usePlugin) {
                            saveReplacement(target, value.copy(usePlugin = it))
                        }
                        if (modified) line("Сбросить подмену", color = destructive) {
                            confirm("Сбросить подмену?", "Сбросить") {
                                action {
                                    target.track?.takeUnless { PersonalSongs.personalId(it.id) }?.takeIf(store.files::hasReplacement)?.let { store.files.removeReplacement(it) }
                                    saveReplacement(target, null)
                                }
                            }
                        }
                    }
                })
            }
            add(Row.Layout { ui.space(20) })
        }, keepScroll = true)
    }

    internal suspend fun imageJpeg(uri: Uri): ByteArray = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val options = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it, null, options) }
        if (options.outWidth <= 0 || options.outHeight <= 0) throw MusicError("Не удалось прочитать изображение")
        var sample = 1
        while (maxOf(options.outWidth, options.outHeight) / sample > 1440) sample *= 2
        val decoded = contentResolver.openInputStream(uri)?.use {
            android.graphics.BitmapFactory.decodeStream(it, null, android.graphics.BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: throw MusicError("Не удалось прочитать изображение")
        try {
            java.io.ByteArrayOutputStream().use { output ->
                if (!decoded.compress(android.graphics.Bitmap.CompressFormat.JPEG, 88, output)) throw MusicError("Не удалось подготовить обложку")
                output.toByteArray()
            }
        } finally {
            decoded.recycle()
        }
    }

    private fun storage(): Unit = loadRows {
        val usage = store.files.diskUsage()
        if (usage.isEmpty()) {
            return@loadRows listOf(Row.Layout {
                ui.pagePlaceholder(Symbol.DOWNLOAD_CIRCLE, "Пока ничего не скачано",
                    "Здесь будет видно, чья музыка занимает больше всего места.")
            })
        }
        val totals = usage.groupBy { (track, _) ->
            track.artists.firstOrNull()?.title?.takeIf(String::isNotBlank) ?: track.artistText.ifBlank { "Без исполнителя" }
        }.entries.map { (artist, entries) ->
            Triple(artist, entries, entries.sumOf { it.second })
        }.sortedWith(compareByDescending<Triple<String, List<Pair<Track, Long>>, Long>> { it.third }.thenBy { it.first })
        val totalBytes = usage.sumOf { it.second }
        buildList {
            add(Row.Layout {
                ui.column().apply {
                    setPadding(ui.dp(16), ui.dp(10), ui.dp(16), ui.dp(14))
                    addView(ui.text(fileSize(totalBytes), 30, bold = true).apply { fontFeatureSettings = "tnum" })
                    addView(ui.space(4))
                    addView(ui.line("${trackCount(usage.size)} · ${plural(totals.size, "исполнитель", "исполнителя", "исполнителей")}",
                        14, ui.palette.muted))
                }
            })
            totals.forEach { (artist, entries, bytes) ->
                val sizeLabel = fileSize(bytes)
                val removeArtist = {
                    confirm("Удалить скачанное?", "Удалить", "$artist: ${trackCount(entries.size)}, $sizeLabel") {
                        action { entries.forEach { store.files.remove(it.first) }; storage() }
                    }
                }
                add(Row.Layout {
                    ui.row().apply {
                        minimumHeight = ui.dp(60)
                        setPadding(ui.dp(16), ui.dp(6), ui.dp(10), ui.dp(6))
                        background = ui.touch()
                        isFocusable = true
                        addView(ui.art(entries.firstOrNull()?.first?.cover, 120, corner = 8),
                            LinearLayout.LayoutParams(ui.dp(46), ui.dp(46)))
                        addView(ui.column().apply {
                            setPadding(ui.dp(12), 0, ui.dp(8), 0)
                            addView(ui.line(artist, 16, bold = true))
                            addView(ui.space(3))
                            addView(ui.line(trackCount(entries.size), 14, ui.palette.muted))
                        }, ui.weight())
                        addView(ui.line(sizeLabel, 15, ui.palette.muted).apply {
                            fontFeatureSettings = "tnum"
                            setPadding(ui.dp(4), 0, ui.dp(4), 0)
                        })
                        addView(ui.icon(Symbol.TRASH, "Удалить скачанное: $artist", ui.palette.muted, click = removeArtist).apply {
                            iconSize = 17
                        }, LinearLayout.LayoutParams(ui.dp(36), ui.dp(40)))
                        setOnClickListener { removeArtist() }
                    }
                })
            }
        }
    }

    private fun stats(): Unit = loadRows {
        val uid = store.requireUser().uid
        val period = statsDays
        val liked = store.likes.value
        val data = store.listening.summary(uid, period, liked)
        val saved = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { store.files.downloaded().size }
        val cachedCovers = store.cachedArtistCovers(data.artists.map { it.first.id }.filter(String::isNotBlank))
        if (userId != uid || route.screen != Screen.STATS) return@loadRows emptyList()
        statsClearButton?.apply {
            isEnabled = data.hasHistory
            alpha = if (data.hasHistory) 1f else .38f
        }
        buildList {
            add(Row.Layout { ui.statsTabs(period) { next ->
                statsDays = next
                stats()
            } })
            add(Row.Layout { ui.statsDashboard(period,data,liked.size,saved) })
            if (data.count > 0) {
                if (data.songs.isNotEmpty()) add(heading("Любимые треки"))
                addAll(trackRows(data.songs.map { it.first }, PlayContext(name = "Любимые треки"), numbered = true,
                    trailingLabels = data.songs.map { plural(it.second, "раз", "раза", "раз") }))
                if (data.artists.isNotEmpty()) {
                    add(heading("Любимые исполнители"))
                    val missing = data.artists.map { it.first.id }.filter { it.isNotBlank() && cachedCovers[it] == null }
                    if (missing.isNotEmpty() && !store.offline) {
                        action(onError = {}) {
                            val added = store.loadMissingArtistCovers(missing)
                            if (added.isNotEmpty() && userId == uid && route.screen == Screen.STATS && statsDays == period) {
                                stats()
                            }
                        }
                    }
                    add(shelfRow(data.artists.map { (artist, count) ->
                        artist.copy(cover = cachedCovers[artist.id] ?: artist.cover, subtitle = plural(count, "раз", "раза", "раз"))
                    }))
                }
            }
        }
    }

    internal fun waveSettings() {
        showWaveFilters(::applyHomeFilters)
    }

    private fun applyHomeFilters(summary:String) {
        waveReturn.clear()
        startWave(listOf(MY_WAVE),HOME_LABEL,applied=summary)
    }

    private fun waveCalibration() {
        showWaveCalibration(home?.recent.orEmpty(), onSearch = {
            closePlayer()
            switchTab(Tab.SEARCH)
            searchField?.requestFocus()
        }) {
            if (route.screen == Screen.SETTINGS) settings(loadAi = false, force = true)
        }
    }

    internal fun bottomSheet(body: View, dark: Boolean = false, scrollContent: Boolean = true): android.app.Dialog {
        val dialog = if (dark) android.app.Dialog(this, android.R.style.Theme_Material_Dialog) else android.app.Dialog(this)
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        val container: FrameLayout = if (scrollContent) android.widget.ScrollView(this).apply { isFillViewport = true }
            else FrameLayout(this)
        container.apply {
            background = ui.shape(if (dark) Palette.panel else ui.palette.panel, 24)
            clipToOutline = true
            addView(body, FrameLayout.LayoutParams(-1, if (scrollContent) -2 else -1))
        }
        dialog.setContentView(container)
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setGravity(Gravity.BOTTOM)
            setDimAmount(.45f)
            addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        }
        return dialog
    }

    private fun cancelWaveRequest() {
        playRequest++
        waveJob?.cancel()
        waveJob = null
        if (returningHome) finishHomeReturn()
        if(requestedFilters!=null || filterProblem!=null) {
            requestedFilters=null
            filterProblem=null
            waveHead?.bindHero()
        }
    }

    private fun startWave(seeds: List<String>, name: String, color: String? = null, lookupArtist: Boolean = false,
                          resumeHome: Boolean = false, applied:String?=null) {
        if (resumeHome && returningHome) return
        cancelWaveRequest()
        if (controlsPc) {
            playOnComputer(PcRemoteProtocol.wave(seeds))
            return
        }
        val request = playRequest
        val account = userId ?: return
        val artist = lookupArtist || ArtistStation.artistId(seeds) != null
        if (resumeHome) {
            homePhase = HomeReturnPhase.REQUESTING
            syncHomeTitle()
        }
        if(applied!=null) {
            requestedFilters=applied
            if(applied.isBlank())activeFilters=null
            waveHead?.bindHero()
        }
        fun current() = request == playRequest && userId == account && store.profile.value?.uid == account
        waveJob = action(onError = { message ->
            if (current() && !isFinishing && !isDestroyed) {
                if(applied!=null) {
                    requestedFilters=null
                    filterProblem=HomeWaveFilters.failure(message,applied)
                    waveHead?.bindHero()
                }
                if (resumeHome) homeFailed(message)
                else if (artist) confirm("Не удалось включить «$name»", "Повторить", message) {
                    if (current()) startWave(seeds, name, color, lookupArtist)
                } else toast(message)
            }
        }) {
            if (artist) {
                if (store.offline) throw MusicError("Для этой подборки нужен интернет")
                val skipAi = store.wavePrefs().skipAi
                val ready = ArtistStation.load(seeds, name, ::current,
                    search = { query -> store.online { search(query, "artist", 0).cards } },
                    start = { selected -> store.online { startWave(selected) } },
                    tracks = { id -> store.online { artistTracks(id) } },
                    allowed = { it.id !in store.dislikes.value && !(skipAi && it.markedAi) && store.canPlay(it) },
                ) ?: return@action
                val source = PlayContext("radio", ready.item, name, ready.wave.session, color)
                commitPlayback(ready.wave.tracks, 0, source, false, request)
                return@action
            }
            val homeKey = if (seeds == listOf(MY_WAVE) && !store.offline) store.waveReturnKey(account) else null
            if (resumeHome && homeKey != null && current()) {
                val ready = waveReturn.take(homeKey, SystemClock.elapsedRealtime(), controller?.currentMediaItem?.mediaId) {
                    it.id !in store.dislikes.value && it.id !in homeKey.hidden && store.canPlay(it)
                }
                if (ready != null) {
                    val origin = PlayContext("radio", MY_WAVE, HOME_LABEL, ready.session, color)
                    commitPlayback(ready.tracks, 0, origin, false, request, homeKey, resumed = true)
                    return@action
                }
            }
            suspend fun playAvailable() {
                if (seeds != listOf(MY_WAVE)) throw MusicError("Для этой подборки нужен интернет")
                val saved=store.offlineWave()
                if(!current())return
                if(saved.isEmpty()) throw MusicError("Нет доступных записей. Проверьте сеть или скачайте музыку.")
                commitPlayback(saved,0,PlayContext("radio",MY_WAVE,HOME_LABEL),false,request,
                    confirmed=applied?.let { HomeWaveFilters.confirmed(it,offline=true) })
            }
            val wave = if (store.offline) null else try {
                store.startWaveWithPreferences(account,seeds,homeKey)
            } catch (error: MusicError) {
                if (error.status in listOf(401,403,429) ||
                    (error.cause !is java.io.IOException && !(applied!=null && error.status in 500..599))) throw error
                null
            }
            if (!current()) return@action
            if (wave == null || applied!=null && wave.tracks.isEmpty())return@action playAvailable()
            if (wave.tracks.isEmpty()) throw MusicError("Волна пока не предложила треков")
            val source = PlayContext("radio", seeds.joinToString(","), name, wave.session, color)
            var tuned = store.withPersonalWave(source, wave.tracks).filter(store::canPlay)
            if(tuned.isEmpty() && applied!=null)return@action playAvailable()
            if (tuned.isEmpty()) {
                val next = store.online { waveMore(wave.session,PersonalWave.remoteQueue(wave.tracks)) }
                tuned = store.withPersonalWave(source,next).filter(store::canPlay)
            }
            if (tuned.isEmpty()) throw MusicError("В этом наборе нет подходящих треков. Попробуйте ещё раз")
            if (current()) commitPlayback(tuned, 0, source, false, request, homeKey,
                confirmed=applied?.let { HomeWaveFilters.confirmed(it,approximate=wave.approximate) })
        }
    }

    internal fun currentTrack() = QueueItems.track(controller?.currentMediaItem)

    internal fun playTracks(tracks: List<Track>, index: Int, source: PlayContext, shuffle: Boolean? = null) {
        cancelWaveRequest()
        val selected = tracks.getOrNull(index) ?: return
        if (AfterTrack.fromSearch(source, selected)) {
            // Search results are alternatives, not an ordered playlist.
            commitPlayback(listOf(selected), 0, source.copy(item = selected.id), false, playRequest)
        } else commitPlayback(tracks, index, source, shuffle, playRequest)
    }

    private fun commitPlayback(tracks: List<Track>, index: Int, source: PlayContext, shuffle: Boolean?, request: Long,
                               homeKey: WaveReturn.Key? = null, resumed: Boolean = false, confirmed:String?=null) {
        if (request != playRequest) return
        val track = tracks.getOrNull(index) ?: return
        if (controlsPc) {
            val start = (index - 16).coerceIn(0, (tracks.size - 64).coerceAtLeast(0))
            val window = tracks.subList(start, minOf(start + 64, tracks.size))
            val selection = PcRemoteProtocol.select(window.map { it.id }, index - start)
            if (shuffle != null) selection?.put("shuffle", shuffle)
            if (AfterTrack.fromSearch(source, track)) selection?.put("searchWave", true)
            playOnComputer(selection)
            return
        }
        if (!store.canPlay(track)) {
            if (track.isPodcastEpisode) toast("Выпуск недоступен")
            else findRecording(track, { attachRecording(track) }) { replacement ->
                if (request == playRequest && store.canPlay(replacement)) {
                    val queue = tracks.toMutableList().apply { set(index, replacement) }
                    playTracks(queue, index, source, shuffle)
                } else toast("Выберите трек заново")
            }
            return
        }
        val selected = tracks.withIndex().filter { store.canPlay(it.value) }
        val start = selected.indexOfFirst { it.index == index }.coerceAtLeast(0)
        val items = selected.map { QueueItems.make(it.value, source) }
        withPlayer {
            if (request != playRequest) return@withPlayer
            if (homeKey != null && homeKey.uid != store.profile.value?.uid) return@withPlayer
            if (store.offline) waveReturn.clear()
            else if (homeKey != null && source.wave != null) waveReturn.started(source.wave, homeKey)
            else {
                val previous = QueueItems.context(currentMediaItem)
                waveReturn.leave(previous, SystemClock.elapsedRealtime()) {
                    // Never restore a manual insertion, a different station or an already played entry.
                    val from = currentMediaItemIndex + 1
                    (from until minOf(mediaItemCount, from + WaveReturn.LIMIT)).mapNotNull { i ->
                        val item = getMediaItemAt(i)
                        if (item.mediaId == currentMediaItem?.mediaId || QueueItems.context(item) != previous) null
                        else QueueItems.track(item)
                    }
                }
            }
            if (shuffle != null) shuffleModeEnabled = shuffle
            if (returningHome) homePhase = HomeReturnPhase.BUFFERING
            setMediaItems(items, start, 0)
            prepare()
            play()
            if(confirmed!=null) {
                requestedFilters=null
                filterProblem=null
                activeFilters=confirmed.takeIf(String::isNotBlank)?.let { source.wave to it }
                waveHead?.bindHero()
            }
            if (source.kind == "search") {
                // Keep search open. The next visit to Home starts at the current song.
                roots.getValue(Tab.HOME).position = null
                val wasTrending = trending
                trending = false
                if (route.screen == Screen.HOME) {
                    if (wasTrending) {
                        showHome()
                        updateWaveContent()
                    }
                    list?.setSelection(0)
                }
            }
            if (!resumed && source.kind == "radio") source.wave?.let { session ->
                store.scope.launch { optional { store.online { waveFeedback(session, "radioStarted") } } }
            }
        }
    }

    private fun withPlayer(block: MediaController.() -> Unit) {
        controller?.let { it.block(); return }
        pendingPlayback = { controller?.block() }
        if (controllerFuture == null) connectPlayer()
    }

    private fun enqueue(track: Track, next: Boolean) = enqueue(listOf(track), next)

    private fun enqueue(tracks: List<Track>, next: Boolean) {
        if (controlsPc) {
            playOnComputer(PcRemoteProtocol.select(tracks.take(64).map { it.id }, 0)?.put("insert", next))
            return
        }
        val available = tracks.filter { store.canPlay(it) }
        if (available.isEmpty()) { toast("Нет доступных треков"); return }
        val beforeConnect = if (controller == null) pendingPlayback else null
        withPlayer {
            beforeConnect?.invoke()
            val source = PlayContext(name = "Очередь")
            if (mediaItemCount == 0) {
                if (!next || available.size == 1) playTracks(available, 0, source)
                else {
                    cancelWaveRequest()
                    setMediaItems(available.mapIndexed { i, track ->
                        if (i == 0) QueueItems.make(track, source) else QueueItems.nextItem(track)
                    }, 0, 0L)
                    prepare()
                    play()
                    toast("Следом в очереди · ${trackCount(available.size - 1)}")
                }
            } else if (next) {
                val at = QueueItems.nextInsertion(this)
                val pending = at - currentMediaItemIndex - 1 + available.size
                addMediaItems(at, available.map(QueueItems::nextItem))
                toast("Следом в очереди · ${trackCount(pending)}")
            } else {
                addMediaItems(available.map { QueueItems.make(it, source) })
                toast("В очередь добавлено: ${trackCount(available.size)}")
            }
        }
    }

    internal fun toggle() {
        if (controlsPc) {
            pcCommand(if (displayedPc?.playing == true) "pause" else "play")
            return
        }
        if (returningHome || requestedFilters != null) cancelWaveRequest()
        controller?.let {
            if (it.isPlaying || it.playWhenReady && it.playbackState == Player.STATE_BUFFERING) it.pause()
            else {
                if (it.playbackState == Player.STATE_ENDED) it.seekTo(0)
                if (it.playbackState == Player.STATE_IDLE) it.prepare()
                it.play()
            }
        }
    }

    internal fun previous() {
        if (returningHome || requestedFilters != null) cancelWaveRequest()
        controller?.let {
            root.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
            it.seekToPrevious()
        }
    }

    internal fun previousTrack() {
        if (returningHome || requestedFilters != null) cancelWaveRequest()
        controller?.let { player ->
            root.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
            player.sendCustomCommand(androidx.media3.session.SessionCommand(QueueItems.SWIPE_PREVIOUS, Bundle.EMPTY), Bundle.EMPTY)
        }
    }
    internal fun next() {
        if (returningHome || requestedFilters != null) cancelWaveRequest()
        controller?.let { player ->
            root.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
            if (player.hasNextMediaItem()) player.seekToNextMediaItem()
            else {
                player.sendCustomCommand(androidx.media3.session.SessionCommand(QueueItems.EXTEND_WAVE, Bundle.EMPTY), Bundle.EMPTY)
            }
        }
    }

    private fun measuredGeometry(): PlayerGeometry {
        val config=resources.configuration
        val scale=resources.displayMetrics.density
        val hidden = store.preferences.getBoolean(PlayerGeometry.SIDE_HIDDEN, false)
        if (root.width<=0 || root.height<=0) return PlayerGeometry(config.screenWidthDp,config.screenHeightDp,hidden,carMode)
        return PlayerGeometry((root.width/scale + .5f).toInt(),(root.height/scale + .5f).toInt(),hidden,carMode)
    }

    internal fun adaptOpenPlayer() {
        val panel = playerPanel ?: return
        if (isFinishing || isDestroyed || !root.isAttachedToWindow) return
        val next = measuredGeometry().let { if (panel.sceneOpen) it.forScene() else it }
        if (panel.geometry.layoutMode == next.layoutMode) return
        setPlayerLayout(panel, panel.sceneOpen)
    }

    // Only the view changes. Keep the media session, queue and background screens untouched.
    internal fun setPlayerLayout(panel: PlayerPanel, tune: Boolean, lyrics: Boolean = panel.returnToLyrics) {
        if (panel !== playerPanel || isFinishing || isDestroyed || !root.isAttachedToWindow) return
        if (tune && store.localRole() == null) return
        panel.dismiss()
        root.removeView(panel.view)
        playerPanel = null
        mountPlayer(animate = false, lyrics = lyrics, tune = tune)
    }

    private fun showPlayer() = presentPlayer(!openPlayerOnConnect)

    private fun presentPlayer(animate: Boolean) {
        if (displayedTrack() == null || userId == null || playerPanel != null || videoPanel != null) return
        hideKeyboard()
        openPlayerOnConnect = false
        closingPlayer?.let { view -> view.animate().cancel(); root.removeView(view) }
        closingPlayer = null
        waveHead?.pauseArt()
        if (::miniPager.isInitialized) miniPager.covered = true
        scene?.covered = true
        shakeGesture.listen(false)
        val tune = displayedPc == null && restoreSqScene && store.localRole() != null
        restoreSqScene = false
        mountPlayer(animate, restoreLyrics, tune)
        restoreLyrics = false
    }

    private fun mountPlayer(animate: Boolean, lyrics: Boolean, tune: Boolean) {
        val geometry = measuredGeometry().let { if (tune) it.forScene() else it }
        if (!carMode) return attachPlayer(geometry, animate, lyrics, tune, simple = false)
        // Some head units ship incomplete media/graphics frameworks. Only retry
        // the initial view attachment, never playback commands or account work.
        for (simple in listOf(false, true)) {
            val failure = try {
                attachPlayer(geometry, animate && !simple, lyrics, tune, simple)
                if (simple) toast("Плеер открыт без эффектов")
                return
            } catch (e: LinkageError) {
                e
            } catch (e: RuntimeException) {
                if (e is java.util.concurrent.CancellationException) throw e
                e
            }
            val location = failure.stackTrace.firstOrNull { it.className.startsWith("music.tune.android.") }
            val code = failure.javaClass.simpleName + (location?.let { " · " + it.fileName + " " + it.lineNumber } ?: "")
            if (errorLog.size >= 50) errorLog.removeLast()
            errorLog.addFirst("Открытие плеера · $code")
            val partial = playerPanel
            playerPanel = null
            partial?.view?.animate()?.cancel()
            partial?.dismiss()
            partial?.view?.let { root.removeView(it) }
        }
        uncoverPlayerHost()
        if (route.screen == Screen.HOME) waveHead?.resumeGlow()
        toast("Не удалось открыть плеер. Музыкой можно управлять внизу экрана")
    }

    private fun attachPlayer(geometry: PlayerGeometry, animate: Boolean, lyrics: Boolean, tune: Boolean, simple: Boolean) {
        val panel = PlayerPanel(this, lyrics, geometry, tune, simple)
        playerPanel = panel
        panel.let {
            content.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            bottomDock?.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            root.addView(it.view, FrameLayout.LayoutParams(-1, -1))
            it.applyInsets(systemInsets)
            if (animate && playbackMotion.enabled) {
                it.view.translationY = root.height.toFloat()
                it.view.animate().translationY(0f).setDuration(250).start()
            }
            it.update()
            if (tune) it.attachScene()
        }
        reattachToast()
        updateSystemBars()
    }

    private fun uncoverPlayerHost() {
        root.post { syncShake() }
        if (::miniPager.isInitialized) miniPager.covered = false
        scene?.covered = false
        content.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        bottomDock?.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
    }

    internal fun closePlayer(animate: Boolean = false) {
        val panel = playerPanel ?: return
        panel.dismiss()
        playerPanel = null
        uncoverPlayerHost()
        if (animate) {
            closingPlayer = panel.view
            panel.view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            panel.view.animate().translationY(root.height.toFloat()).setDuration(220).withEndAction {
                root.removeView(panel.view)
                if (closingPlayer === panel.view) closingPlayer = null
            }.start()
        } else root.removeView(panel.view)
        if (route.screen == Screen.HOME) waveHead?.resumeGlow()
        reattachToast()
        updateSystemBars()
    }

    private fun showVideo(card: Card) {
        closePlayer()
        closeVideo()
        controller?.pause()
        videoPanel = ClipPanel(this, card).also {
            scene?.covered = true
            content.visibility = View.INVISIBLE
            stage?.visibility = View.INVISIBLE
            bottomDock?.visibility = View.INVISIBLE
            root.addView(it.view, FrameLayout.LayoutParams(-1, -1))
            it.applyInsets(systemInsets)
            it.load()
        }
        updateSystemBars()
    }

    internal fun closeVideo() {
        val panel = videoPanel ?: return
        scene?.covered = false
        panel.release()
        root.removeView(panel.view)
        videoPanel = null
        if (::content.isInitialized) content.visibility = View.VISIBLE
        stage?.visibility = View.VISIBLE
        bottomDock?.visibility = View.VISIBLE
        if (route.screen == Screen.HOME) waveHead?.resumeGlow()
        updateSystemBars()
    }

    override fun onStop() {
        if (coverMotion?.isRunning == true) coverMotion?.end()
        referencePlayer?.pause()
        playbackMotion.stop()
        videoPanel?.pause()
        super.onStop()
    }

    override fun onStart() {
        super.onStart()
        playbackMotion.start()
    }

    private val shakeGesture by lazy { WaveShake(this) {
        if (route.screen == Screen.HOME && !trending && playerPanel == null && hasWindowFocus()) waveHead?.shake()
    } }

    private fun syncShake() {
        shakeGesture.listen(hasWindowFocus() && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
            route.screen == Screen.HOME && !trending && playerPanel == null && waveHead?.shakeAvailable() == true)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (::root.isInitialized) syncShake()
    }

    override fun onPause() {
        shakeGesture.listen(false)
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        root.post { syncShake() }
        waveHead?.refreshVolume()
        store.files.resumeForegroundQueue()
        root.post {
            if (incomingLyrics != null || geniusReturn != null) {
                offerLyricImport()
                return@post
            }
            if (!isFinishing && !isDestroyed && userId != null && !store.offline &&
                lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                store.preferences.getBoolean("updatesAtStart", true)) {
                availableUpdate?.takeIf { it.code != announcedUpdate }?.let(::showUpdate)
            }
        }
    }

    private fun updateSystemBars() {
        val light = ui.palette.light && userId != null && playerPanel == null && videoPanel == null
        val barColor = if (playerPanel == null && videoPanel == null) detailChrome else Color.TRANSPARENT
        if (lastStatusBarColor != barColor) {
            lastStatusBarColor = barColor
            @Suppress("DEPRECATION")
            window.statusBarColor = barColor
        }
        if (lastSystemBarLight != light) {
            lastSystemBarLight = light
            webStep {
                androidx.core.view.WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = light
                    isAppearanceLightNavigationBars = light
                }
            }
        }
    }

    internal fun setIcon(view: IconView, icon: Symbol, label: String, color: Int = Palette.text) {
        val animate = view.symbol != icon && (view.symbol == Symbol.PLAY || view.symbol == Symbol.PAUSE) &&
            (icon == Symbol.PLAY || icon == Symbol.PAUSE)
        val dirty = view.symbol != icon || view.tint != color
        view.symbol = icon
        view.tint = color
        if (view.contentDescription != label) {
            view.contentDescription = label
            view.tooltipText = label
        }
        if (animate) view.animateGlyph()
        if (dirty) view.invalidate()
    }

    override fun onEvents(player: Player, events: Player.Events) {
        if (events.size() == 1 && events.contains(Player.EVENT_VOLUME_CHANGED)) return
        if (returningHome && player === controller) {
            when (homePhase.audioEvent(events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION),
                player.isPlaying || player.playbackState == Player.STATE_READY, player.playerError != null)) {
                HomeReturnPhase.Event.FAILED -> homeFailed("Не удалось воспроизвести трек")
                HomeReturnPhase.Event.READY -> finishHomeReturn()
                HomeReturnPhase.Event.SUPERSEDED -> cancelWaveRequest()
                HomeReturnPhase.Event.WAIT -> Unit
            }
        }
        if (events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION) ||
            (events.contains(Player.EVENT_IS_PLAYING_CHANGED) && player.isPlaying)) {
            player.currentMediaItem?.mediaId?.let(waveReturn::played)
        }
        updatePlaying()
        if (events.containsAny(Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_IS_PLAYING_CHANGED, Player.EVENT_PLAYBACK_STATE_CHANGED)) {
            if (route.screen == Screen.HOME) waveHead?.bindHero()
            if (events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION)) {
                if (route.screen != Screen.HOME) refreshRows()
            } else if (events.containsAny(Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_IS_PLAYING_CHANGED)) {
                val visible = list
                val currentId = currentTrack()?.id
                if (visible != null) for (index in 0 until visible.childCount) {
                    (visible.getChildAt(index).tag as? ItemRow)?.updatePlayback(currentId, player.isPlaying)
                }
            }
            playbackBindings.toList().forEach { it() }
        }
        if (events.containsAny(Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_TIMELINE_CHANGED)) {
            if (route.screen == Screen.HOME) waveHead?.bindWheel()
            updateWaveContent()
        }
    }

    private fun updatePlaying() {
        if (!::mini.isInitialized || userId == null) return
        val pc = store.pcRemote.state.value.takeIf { it.onPhone }
        displayedPc = pc
        homeOutput?.update(pc)
        miniPager.computer = pc != null
        miniPager.canLike = pc?.canLike ?: true
        val track = displayedTrack()
        hasMiniTrack = track != null
        if (route.screen == Screen.HOME && !trending) {
            syncHomeTitle()
            waveHead?.bindHero()
        }
        syncDock()
        if (pc != null) {
            miniPager.bind(null, track, null, playing = pc.playing,
                likes = if (pc.liked) setOf(pc.trackId) else emptySet())
            miniPager.progress(pc.position, pc.duration)
            playerPanel?.update()
            return
        }
        if (track != null) {
            val player = controller
            fun adjacent(index: Int?): Track? =
                if (player == null || index == null || index !in 0 until player.mediaItemCount || index == player.currentMediaItemIndex) null
                else QueueItems.track(player.getMediaItemAt(index))
            miniPager.bind(adjacent(player?.previousMediaItemIndex), track, adjacent(player?.nextMediaItemIndex),
                playing = player?.let { it.isPlaying || it.playWhenReady && it.playbackState == Player.STATE_BUFFERING } == true,
                buffering = player?.playbackState == Player.STATE_BUFFERING,
                likes = store.likes.value, index = player?.currentMediaItemIndex ?: -1)

            if (openPlayerOnConnect && playerPanel == null) showPlayer()
        } else {
            miniPager.bind(null, null, null)
            closePlayer()
        }
        playerPanel?.update()
        updateProgress()
    }

    private fun updateProgress() {
        val player = controller ?: return
        val position = player.currentPosition
        val length = player.duration
        val pc = displayedPc
        if (playerPanel == null) homeOutput?.update(pc)
        if (::miniPager.isInitialized && mini.isShown) {
            if (pc == null) miniPager.progress(position, length)
            else miniPager.progress(pc.estimatedPosition(SystemClock.elapsedRealtime()), pc.duration)
        }
        playerPanel?.progress()
    }

    override fun onDestroy() {
        coverMotion?.cancel()
        pcRemoteSheet?.dismiss()
        bridgeScanResult = null
        personalForm.detach()
        store.preferences.unregisterOnSharedPreferenceChangeListener(widgetStyleObserver)
        if (explicitFlac && !isChangingConfigurations) store.files.cancelFlacExport()
        referencePlayer?.release()
        referencePlayer = null
        updatePrompt?.dismiss()
        updatePrompt = null
        toastHide?.let { if (::root.isInitialized) root.removeCallbacks(it) }
        toastHide = null
        toastHost?.animate()?.cancel()
        toastHost = null
        toastPill = null
        videoPanel?.release()
        playerPanel?.dismiss()
        controller?.removeListener(this)
        controllerFuture?.let(MediaController::releaseFuture)
        super.onDestroy()
    }

    private inner class PageAdapter : BaseAdapter() {
        private var data = emptyList<Row>()
        fun replace(rows: List<Row>) { data = rows; notifyDataSetChanged() }
        override fun getCount() = data.size
        override fun getItem(position: Int) = data[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getViewTypeCount() = 4
        override fun getItemViewType(position: Int) = when (val row = data[position]) {
            is Row.Layout -> if (row.cache) android.widget.Adapter.IGNORE_ITEM_VIEW_TYPE else 0
            is Row.Music -> 1
            is Row.Entry -> 2
            Row.WaveHead -> 3
        }
        override fun getView(position: Int, convert: View?, parent: ViewGroup): View = when (val row = data[position]) {
            is Row.Layout -> row.obtain(parent)
            is Row.Music -> ((convert?.tag as? ItemRow) ?: ItemRow(track = true)).apply { bind(row) }.view
            is Row.Entry -> ((convert?.tag as? ItemRow) ?: ItemRow(track = false)).apply { bind(row) }.view
            Row.WaveHead -> (
                (convert?.tag as? HomeWaveHead)?.takeIf { it.matchesTheme() }
                    ?: cachedHomeWaveHead?.takeIf { it.view.parent !== parent && it.matchesTheme() }?.also {
                        (it.view.parent as? ViewGroup)?.removeView(it.view)
                    }
                    ?: HomeWaveHead().also {
                        it.view.tag = it
                        cachedHomeWaveHead = it
                    }
            ).also { head ->
                waveHead = head
                head.view.post { syncShake() }
                head.bindHero()
                head.bindWheel()
                updateWordCard()
            }.view
        }
    }

    private inner class ItemRow(track: Boolean) {
        private var rank: TextView? = null
        private val art = ui.art(null, 200, corner = if (track) 8 else 10)
        private val number = ui.text("", 16, ui.palette.muted).apply {
            gravity = Gravity.CENTER
            fontFeatureSettings = "tnum"
        }
        private val selection = IconView(this@MainActivity, Symbol.CIRCLE, ui.palette.muted).apply { iconSize = 23; visibility = View.GONE }
        private val playback = PlayingBars(this@MainActivity, ui.palette.accentText)
        private val overlay = FrameLayout(this@MainActivity).apply {
            addView(playback, FrameLayout.LayoutParams(ui.dp(18), ui.dp(18), Gravity.CENTER))
            visibility = View.GONE
        }
        private val leading = FrameLayout(this@MainActivity).apply {
            addView(art, FrameLayout.LayoutParams(-1, -1))
            addView(number, FrameLayout.LayoutParams(-1, -1))
            addView(selection, FrameLayout.LayoutParams(-1, -1))
            addView(this@ItemRow.overlay, FrameLayout.LayoutParams(-1, -1))
            number.visibility = View.GONE
        }
        private val title = TrackTitle(ui, 16)
        private val sub = ui.line("", 14, ui.palette.muted)
        private val historySource = ui.line("", 12, ui.palette.muted).apply { visibility = View.GONE }
        private val state = ui.line("", 13, ui.palette.muted).apply { fontFeatureSettings = "tnum" }
        private val favorite = IconView(this@MainActivity, Symbol.HEART_FILLED, ui.palette.accentText).apply { iconSize = 13; visibility = View.GONE }
        private val downloadRing = ProgressRingView(this@MainActivity, ui.palette.lifted, ui.palette.accent).apply { visibility = View.GONE }
        private val downloaded = IconView(this@MainActivity, Symbol.DOWNLOAD_CIRCLE, ui.palette.accentText).apply { iconSize = 12; visibility = View.GONE }
        private val more = ui.icon(Symbol.MORE, "Ещё", ui.palette.muted) {}.apply {
            iconSize = 18
            setOnClickListener { menu?.invoke(it) }
        }
        private var menu: ((View) -> Unit)? = null
        private var boundId: String? = null
        val view = ui.row().apply {
            tag = this@ItemRow
            minimumHeight = ui.dp(if (track) 60 else 64)
            setPadding(ui.dp(16), ui.dp(5), if (track) ui.dp(6) else ui.dp(16), ui.dp(5))
            background = ui.touch(showSelection = track)
            val size = if (track) 50 else 56
            addView(leading, LinearLayout.LayoutParams(ui.dp(size), ui.dp(size)))
            addView(ui.column().apply {
                setPadding(ui.dp(12), 0, ui.dp(4), 0)
                addView(title, ui.full())
                addView(ui.space(3))
                addView(ui.row().apply {
                    if (track) addView(downloaded, LinearLayout.LayoutParams(ui.dp(13), ui.dp(13)).apply { marginEnd = ui.dp(5) })
                    addView(sub, ui.weight())
                }, ui.full())
                if (track) addView(historySource, ui.full())
            }, ui.weight())
            if (track) addView(favorite, LinearLayout.LayoutParams(ui.dp(22), ui.dp(27)))
            if (track) addView(downloadRing, LinearLayout.LayoutParams(ui.dp(20), ui.dp(20)).apply {
                marginStart = ui.dp(4)
                marginEnd = ui.dp(4)
            })
            addView(state)
            if (track) addView(more, LinearLayout.LayoutParams(ui.dp(36), ui.dp(44)))
            isFocusable = true
            if (track) observePlayback { playback.running = boundId == displayedTrack()?.id && displayedPlaying() }
        }
        @android.annotation.SuppressLint("ClickableViewAccessibility")
        private fun bindReorderHandle(index: Int?) {
            setIcon(more, if (index == null) Symbol.MORE else Symbol.REORDER,
                if (index == null) "Ещё" else "Переместить «${title.label.text}»", ui.palette.muted)
            if (index == null) {
                more.setOnTouchListener(null)
                return
            }
            val slop = ViewConfiguration.get(this@MainActivity).scaledTouchSlop
            var start = 0f
            var moved = false
            more.setOnTouchListener { handle, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        start = event.rawY
                        moved = false
                        handle.parent.requestDisallowInterceptTouchEvent(true)
                        handle.isPressed = true
                    }
                    MotionEvent.ACTION_MOVE -> if (!moved && kotlin.math.abs(event.rawY - start) > slop) {
                        moved = true
                        handle.isPressed = false
                        val trackList = list as? PlaylistTrackList
                        val last = details?.tracks?.lastIndex ?: index
                        if (reorderJob?.isActive == true) toast("Сохраняется порядок треков")
                        else if (trackList?.lift(view, event.rawX, index, last, ::movePlaylistTrack) == true) {
                            handle.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        }
                        handle.parent.requestDisallowInterceptTouchEvent(false)
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        handle.isPressed = false
                        handle.parent.requestDisallowInterceptTouchEvent(false)
                        if (!moved && event.actionMasked == MotionEvent.ACTION_UP) handle.performClick()
                    }
                }
                true
            }
        }

        fun bind(row: Row.Music) {
            val track = row.track
            if (row.chartPosition == null) rank?.visibility = View.GONE else {
                val label = rank ?: ui.line("", 15, ui.palette.accentText, bold = true).apply {
                    gravity = Gravity.CENTER
                    fontFeatureSettings = "tnum"
                    minWidth = ui.dp(26)
                    view.addView(this, 0, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = ui.dp(8) })
                    rank = this
                }
                label.text = row.chartPosition.toString()
                label.visibility = View.VISIBLE
            }
            boundId = track.id
            art.bind(track.artworkUri, 200)
            title.bind(track)
            val playing = displayedTrack()?.id == track.id
            val checked = selecting && track.id in selectedTracks
            number.text = row.number?.toString().orEmpty()
            number.visibility = if (row.number != null && !selecting && !playing) View.VISIBLE else View.GONE
            selection.visibility = if (selecting) View.VISIBLE else View.GONE
            setIcon(selection, if (checked) Symbol.CHECK_CIRCLE else Symbol.CIRCLE, if (checked) "Выбрано" else "Не выбрано",
                if (checked) ui.palette.accentText else ui.palette.muted)
            art.visibility = if (row.number != null || selecting) View.GONE else View.VISIBLE
            overlay.visibility = if (playing && !selecting) View.VISIBLE else View.GONE
            overlay.background = if (row.number == null) ui.shape(0x99000000.toInt(), 8) else null
            playback.running = playing && displayedPlaying()
            // The numbered album row owns a transport button, independent of the title.
            val albumControl = row.number != null && route.card?.kind == Kind.ALBUM && !selecting && playing &&
                (controlsPc || currentTrack()?.album?.id == track.album?.id)
            leading.setOnClickListener(null)
            leading.isClickable = albumControl
            leading.contentDescription = if (albumControl) "Пауза или продолжить" else null
            if (albumControl) leading.setOnClickListener {
                if (displayedTrack()?.id == track.id && (controlsPc || currentTrack()?.album?.id == track.album?.id)) toggle()
            }
            leading.layoutParams = LinearLayout.LayoutParams(ui.dp(if (row.number == null || selecting) 50 else 30), ui.dp(50))
            val saved = store.files.has(track)
            val unavailable = !store.canPlay(track)
            val disliked = route.screen != Screen.DISLIKES && track.id in store.dislikes.value
            view.alpha = if (unavailable || disliked) .4f else 1f
            title.label.setTextColor(when {
                playing -> ui.palette.accentText; unavailable -> ui.palette.muted; else -> ui.palette.text
            })
            sub.text = track.artistText.ifBlank { track.album?.title.orEmpty() }
            historySource.text = track.historySource.orEmpty()
            historySource.visibility = if (route.screen == Screen.HISTORY && historySource.text.isNotBlank()) View.VISIBLE else View.GONE
            downloaded.visibility = if (saved) View.VISIBLE else View.GONE
            updateDownloadStatus(store.files.status.value)
            state.text = row.trailingLabel ?: if (row.number != null && track.duration > 0) timeLabel(track.duration) else ""
            more.visibility = if (selecting) View.INVISIBLE else View.VISIBLE
            val index = row.reorderIndex
            menu = if (index == null) row.menu else { anchor -> reorderActions(anchor, index) }
            bindReorderHandle(index)
            view.isSelected = checked
            // ListView owns isSelected during layout. Use a separate tint for the linked row.
            val highlighted = !selecting && route.linkedTrack?.id == track.id
            if (view.isActivated != highlighted) {
                view.isActivated = highlighted
                view.background = ui.touch(if (highlighted) AppAccents.tint(0x24) else Color.TRANSPARENT, showSelection = true)
            }
            if (index == null) {
                view.setOnClickListener { if (selecting) toggleSelected(track) else row.play() }
                view.setOnLongClickListener { if (selecting) toggleSelected(track) else row.menu(it); true }
            } else {
                view.setOnClickListener(null)
                view.setOnLongClickListener(null)
                view.isClickable = false
                view.isLongClickable = false
            }
        }

        fun updatePlayback(currentId: String?, isPlaying: Boolean) {
            playback.running = boundId != null && boundId == currentId && isPlaying
        }

        fun updateDownloadStatus(states: Map<String, DownloadStatus>) {
            val id = boundId ?: return
            val percent = states[id]?.percent
            if (percent != null) {
                favorite.visibility = View.GONE
                downloadRing.visibility = View.VISIBLE
                downloadRing.progress = percent / 100f
            } else {
                downloadRing.visibility = View.GONE
                favorite.visibility = if (id in store.likes.value) View.VISIBLE else View.GONE
            }
        }
        fun bind(row: Row.Entry) {
            art.bind(row.card.cover, 100)
            title.label.textSize = if (row.card.kind == Kind.ALBUM) 17f else 16f
            title.label.text = row.card.title
            sub.text = row.card.subtitle.ifBlank { row.card.kind.label }
            state.text = ""
            view.setOnClickListener { row.open() }
            view.setOnLongClickListener { cardMenu(row.card, it); true }
        }
    }

    companion object {
        private const val TOP_BUTTON_DP = 46
        private const val DOWNLOAD_PROGRESS = "download-progress"
        internal const val OPEN_PLAYER = "music.tune.android.OPEN_PLAYER"
        internal const val OPEN_DOWNLOADS = "music.tune.android.OPEN_DOWNLOADS"
        private val SHORTCUTS = setOf("music.tune.android.SHORTCUT_WAVE", "music.tune.android.SHORTCUT_SEARCH", "music.tune.android.SHORTCUT_LIKES", OPEN_DOWNLOADS, WIDGET_SHORTCUT)
        private const val MY_WAVE = HOME_SEED
        private val ID = Regex("[0-9]+")
        private val COLLECTION_REFRESH_PAGES = setOf(Screen.DETAILS, Screen.LIKES, Screen.DISLIKES,
            Screen.HISTORY, Screen.ALBUMS, Screen.ARTISTS, Screen.PODCASTS, Screen.BOOKS)
        private val REFRESHABLE_SCREENS = setOf(
            Screen.HOME, Screen.LIBRARY, Screen.CONCERTS, Screen.HIDDEN_ARTISTS,
            Screen.PERSONAL, Screen.LIKES, Screen.DISLIKES, Screen.HISTORY,
            Screen.DETAILS, Screen.ARTIST_TRACKS, Screen.ARTIST_COLLECTION, Screen.ARTIST_WAVE,
            Screen.STATIONS, Screen.WAVE_ROOMS, Screen.CLIPS, Screen.KIDS,
            Screen.ALBUMS, Screen.ARTISTS, Screen.PODCASTS, Screen.BOOKS
        )
        private val FAVORITE = View.generateViewId()
        private val DETAIL_HEADER_TITLE = View.generateViewId()
        private val CONCERT_CITY_BUTTON = View.generateViewId()
        private val ROOM_ID = Regex("[a-zA-Z0-9_-]{1,150}")
        private val SHARED_LINK = Regex("""https://music\.yandex\.(?:ru|com|kz)/[^\s<>"»]+""")
        private val TUNE_LINK = Regex("""tune://[^\s<>"»]+""")
        private val HEADER_FADE_SCREENS = setOf(
            Screen.DETAILS, Screen.PERSONAL, Screen.LIKES, Screen.DISLIKES, Screen.DOWNLOADS, Screen.HISTORY,
            Screen.ARTIST_TRACKS, Screen.ARTIST_COLLECTION, Screen.ARTIST_WAVE
        )
        private val TONE_CHROME_SCREENS = setOf(
            Screen.DETAILS, Screen.ARTIST_TRACKS, Screen.ARTIST_COLLECTION, Screen.ARTIST_WAVE
        )
        private val WAVE_SETTING_ORDER = listOf(
            "settingDiversity:favorite", "settingDiversity:discover", "settingDiversity:popular",
            "settingMoodEnergy:active", "settingMoodEnergy:fun", "settingMoodEnergy:calm", "settingMoodEnergy:sad",
            "settingLanguage:russian", "settingLanguage:not-russian", "settingLanguage:without-words",
        )
        private val WAVE_SETTING_LABELS = mapOf(
            WaveMoodPrefs.CHIP to "Микс настроений",
            "settingDiversity:favorite" to "Любимое",
            "settingDiversity:discover" to "Незнакомое",
            "settingDiversity:popular" to "Популярное",
            "settingMoodEnergy:active" to "Бодрое",
            "settingMoodEnergy:fun" to "Весёлое",
            "settingMoodEnergy:calm" to "Спокойное",
            "settingMoodEnergy:sad" to "Грустное",
            "settingLanguage:russian" to "Русский",
            "settingLanguage:not-russian" to "Иностранный",
            "settingLanguage:without-words" to "Без слов",
        )
        private val FILTERS = listOf("Всё" to "track,album,artist,playlist,podcast,podcast_episode", "Треки" to "track",
            "Исполнители" to "artist", "Альбомы" to "album", "Плейлисты" to "playlist",
            "Подкасты" to "podcast", "По тексту" to "lyrics")
    }
}
