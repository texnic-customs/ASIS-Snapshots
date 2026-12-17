package music.tune.android

import android.view.KeyEvent
import android.view.WindowManager
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun MainActivity.showModerationQueue(account: String) {
    val grant = LocalGrants(store.preferences).envelope(account) ?: return
    if (ModerationAccess.current(store, account, grant)) ReviewPanel(this, account, grant).show()
}

private val issueNames = mapOf(
    "lyrics" to "Предложенный текст", "missing" to "Нет текста",
    "timing" to "Синхронизация текста", "mute" to "Запись с изменениями"
)
private val decisionNames = mapOf(
    "approved" to "Опубликовать", "revise" to "На исправление", "rejected" to "Отклонить",
    "withdrawn" to "Снять с публикации", "confirmed" to "Подтвердить",
    "absent" to "Ошибка не найдена", "edition" to "Другое издание", "duplicate" to "Дубликат"
)
private val stateNames = decisionNames + mapOf(
    "pending" to "На проверке", "approved" to "Опубликовано", "rejected" to "Отклонено",
    "withdrawn" to "Снято с публикации", "confirmed" to "Подтверждено"
)

private class ReviewPanel(
    private val host: MainActivity, private val uid: String, private val grant: String
) : DefaultLifecycleObserver {
    private val panel = ToolPanel(host, "Модерация") { close() }
    private val store = host.store
    private val scope = host.lifecycleScope
    private var work: Job? = null
    private var timeout: Job? = null
    private var session: ModerationSession? = null
    private var items = emptyList<ModerationItem>()
    private val cursors = mutableListOf<Long?>(null)
    private var selected: ModerationItem? = null
    private var offset = 0
    private var busy = false
    private var freshConnection = false
    @Volatile private var closed = false

    fun show() {
        panel.sheet.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        panel.sheet.setOnKeyListener { _, key, event ->
            if (key != KeyEvent.KEYCODE_BACK || selected == null || busy) false
            else {
                if (event.action == KeyEvent.ACTION_UP) showList()
                true
            }
        }
        panel.show()
        host.lifecycle.addObserver(this)
        load()
    }

    override fun onStop(owner: LifecycleOwner) = panel.sheet.dismiss()
    override fun onDestroy(owner: LifecycleOwner) = close()

    private fun close() {
        if (closed) return
        closed = true
        host.lifecycle.removeObserver(this)
        work?.cancel()
        retire()
        panel.list.removeAllViews()
    }

    private fun retire() {
        timeout?.cancel()
        session?.let { current -> store.scope.launch(Dispatchers.IO) { current.end() } }
        session = null
        selected = null
        items = emptyList()
    }

    private fun allowed(): Boolean {
        if (closed || !panel.sheet.isShowing) return false
        if (ModerationAccess.current(store, uid, grant)) return true
        panel.sheet.dismiss()
        return false
    }

    private fun clear() {
        panel.list.removeAllViews()
        panel.scroll.scrollTo(0, 0)
    }

    private fun github() {
        panel.row("Обращения на GitHub", "Публичные заявки · отдельный список", Symbol.BALLOON) {
            if (allowed()) host.showPublicIssues(uid)
        }
    }

    private fun retry(message: String, keepSession: Boolean = false) {
        busy = false
        if (!keepSession || session?.expired != false) retire()
        else items = emptyList()
        clear()
        panel.section("Закрытые заявки ASIS")
        panel.note(message)
        panel.row("Обновить очередь", icon = Symbol.REPEAT) { load() }
        github()
    }

    // Keep the server handle owned by this screen even when dismissal races with sign-in.
    private suspend fun connect(): ModerationSession {
        session?.takeUnless { it.expired }?.let { return it }
        retire()
        var created: ModerationSession? = null
        try {
            val current = withContext(Dispatchers.IO) {
                ModerationApi.open(store, uid, grant, freshConnection) { !closed }.also { created = it }
            }
            if (!allowed()) throw CancellationException()
            session = current
            timeout = scope.launch {
                delay((current.expiresAtMs - System.currentTimeMillis()).coerceIn(0L, 600_000L))
                if (session === current && allowed()) {
                    work?.cancel()
                    retry("Сеанс завершён. Обновите очередь, чтобы продолжить проверку.")
                }
            }
            return current
        } finally {
            created?.takeUnless { it === session }?.let { orphan ->
                store.scope.launch(Dispatchers.IO) { orphan.end() }
            }
        }
    }

    private fun load(item: ModerationItem? = null, decision: String? = null) {
        if (!allowed() || busy) return
        val saving = item != null && decision != null
        if (saving && (selected !== item || session?.expired != false)) {
            retry("Сеанс завершён. Откройте заявку заново и проверьте её статус.")
            return
        }
        busy = true
        selected = null
        work?.cancel()
        clear()
        panel.note(if (saving) "Сохраняем решение…" else "Открываем очередь…")
        github()
        work = scope.launch {
            var saved = false
            try {
                // Never re-authenticate or repeat a decision behind the user's back.
                val current = if (item != null && decision != null) {
                    val existing = session ?: return@launch
                    withContext(Dispatchers.IO) {
                        existing.decide(item, decision, verified = decision == "approved")
                    }
                    saved = true
                    existing
                } else connect()
                val before = cursors.last()
                val rows = withContext(Dispatchers.IO) { current.page(before) }
                if (!allowed() || session !== current) return@launch
                items = rows
                busy = false
                showList()
                if (saved) host.toast("Решение сохранено")
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                if (!allowed()) return@launch
                val failure = error as? ModerationFailure
                val reason = failure?.message ?: "Не удалось загрузить данные."
                if (failure?.retryable == true && failure.status == 0) freshConnection = true
                retry(when {
                    saved -> "Решение сохранено. " + reason
                    saving && "Обновите очередь" !in reason -> reason + " Обновите очередь и проверьте статус заявки."
                    else -> reason
                }, keepSession = failure?.retryable == true)
            }
        }
    }

    private fun showList() {
        if (!allowed() || busy) return
        selected = null
        work?.cancel()
        clear()
        github()
        panel.section("Закрытые заявки ASIS")
        panel.row("Обновить очередь", "Страница " + cursors.size, Symbol.REPEAT) { load() }
        if (cursors.size > 1) {
            panel.row("Предыдущая страница", icon = Symbol.BACK) {
                if (!busy && allowed()) {
                    cursors.removeAt(cursors.lastIndex)
                    offset = 0
                    load()
                }
            }
        }
        if (items.isEmpty()) panel.note(if (cursors.size == 1)
            "Закрытых заявок пока нет. Обращения из GitHub доступны в отдельном списке."
            else "Больше заявок нет.")
        for (item in items) {
            val name = issueNames[item.kind] ?: "Заявка"
            val state = stateNames[item.state] ?: "На проверке"
            panel.row("#${item.id} · $name", "Трек ${item.track} · ${timeLabel(item.stamp)} · $state") {
                if (allowed() && !busy) {
                    offset = panel.scroll.scrollY
                    details(item)
                }
            }
        }
        if (items.size == 25) {
            panel.row("Следующая страница", icon = Symbol.ARROW_DOWN) {
                if (!busy && allowed()) {
                    cursors.add(items.last().id)
                    offset = 0
                    load()
                }
            }
        }
        panel.scroll.post { if (selected == null && !busy && !closed) panel.scroll.scrollTo(0, offset) }
    }

    private fun details(item: ModerationItem) {
        if (session?.expired != false) return retry("Сеанс завершён. Обновите очередь.")
        selected = item
        clear()
        panel.row("К заявкам", icon = Symbol.BACK) { showList() }
        panel.section("#${item.id} · " + issueNames[item.kind].orEmpty())
        panel.note(listOfNotNull(
            stateNames[item.state], "Трек ${item.track} · Альбом ${item.album}",
            timeLabel(item.stamp) + " / " + timeLabel(item.duration),
            item.lang.takeIf { it.isNotBlank() }, item.source.takeIf { it.isNotBlank() }
        ).joinToString("\n"))
        val status = panel.note("Можно прослушать это издание в ASIS.")
        panel.row("Слушать трек", "Заменит текущую очередь", Symbol.PLAY) {
            if (allowed() && selected === item && work?.isActive != true) {
                status.text = "Ищем запись…"
                work = scope.launch {
                    val track = try {
                        store.online {
                            val exact = tracks(listOf(item.track)).firstOrNull {
                                it.id == item.track && it.album?.id == item.album
                            }
                            exact ?: album(Card(Kind.ALBUM, item.album, "Альбом")).let { page ->
                                page.tracks.firstOrNull { it.id == item.track }?.copy(album = page.card)
                            }
                        }
                    } catch (cancel: CancellationException) { throw cancel }
                    catch (_: Exception) { null }
                    if (!allowed() || selected !== item) return@launch
                    if (track == null) status.text = "Не удалось открыть это издание."
                    else {
                        status.text = track.shareCaption()
                        host.playTracks(listOf(track), 0, PlayContext(name = track.title))
                    }
                }
            }
        }
        if (item.content.isNotBlank()) {
            panel.section(if (item.kind == "lyrics") "Текст" else "Комментарий")
            panel.note(item.content)
        }
        panel.section("Решение")
        for (code in item.actions) {
            if (code == item.state) continue
            val label = decisionNames[code] ?: continue
            panel.row(label, icon = if (code == "approved" || code == "confirmed") Symbol.CHECK else Symbol.EDIT) {
                if (!allowed() || selected !== item || busy) return@row
                val question = if (code == "approved")
                    "Подтверждаю, что проверил издание, текст и разрешение на публикацию. Текст станет доступен всем."
                else "Заявка #${item.id} · Трек ${item.track}\nСохранить решение?"
                host.tuneConfirm(label, if (code == "approved") "Опубликовать" else "Сохранить", question,
                    destructive = code == "withdrawn" || code == "rejected") {
                    if (selected === item && allowed()) load(item, code)
                }
            }
        }
    }
}
