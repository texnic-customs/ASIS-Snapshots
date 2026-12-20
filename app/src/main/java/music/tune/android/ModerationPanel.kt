package music.tune.android

import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class IssueMark(val at: Long, val dueNow: Boolean) {
    fun pending(now: Long) = dueNow || now >= at + 86400
}

internal fun MainActivity.showPublicIssues(account: String) {
    val grant = LocalGrants(store.preferences).envelope(account) ?: return
    if (!ModerationAccess.current(store,account,grant)) return
    var loading: Job? = null
    var observer: Job? = null
    var selected: ToolPanel? = null
    var sampleJob: Job? = null
    var sample: WavePreview? = null
    var listening: Int? = null
    fun stopSample() {
        sampleJob?.cancel()
        sampleJob=null
        listening=null
        sample?.close()
        sample=null
    }
    val panel = ToolPanel(this,"Обращения на GitHub") {
        loading?.cancel()
        observer?.cancel()
        stopSample()
        selected?.sheet?.dismiss()
    }
    fun allowed() = panel.sheet.isShowing && !isDestroyed && !isFinishing &&
        ModerationAccess.current(store,account,grant)
    fun github(url:String) {
        if (!allowed()) return
        stopSample()
        val intent=android.content.Intent(android.content.Intent.ACTION_VIEW,android.net.Uri.parse(url)).setPackage("com.github.android")
        runCatching { startActivity(intent) }.onFailure { browser(url) }
    }
    var marks: Map<Int, IssueMark>? = null
    val changing=mutableSetOf<Int>()
    val lock=Mutex()
    var lastSuccess=""
    var error=""
    var statusError=""
    val issues=linkedMapOf<Int,PublicIssues.Issue>()
    var page=1
    var more=true
    var retryReset=true
    lateinit var draw: ()->Unit
    fun listen(issue:PublicIssues.Issue) {
        if(!allowed())return
        val id=issue.track ?: return
        val cue=issue.cue ?: return
        val stopping=listening==issue.number
        stopSample()
        if(stopping) return draw()
        listening=issue.number
        draw()
        sampleJob=lifecycleScope.launch {
            val track=optional {
                currentTrack()?.takeIf(issue::matches)
                    ?: withContext(Dispatchers.IO) { store.versions.synthetic(id)?.takeIf(issue::matches) }
                    ?: if(store.offline)null else store.online { tracks(listOf(id)).firstOrNull(issue::matches) }
            }
            if(!allowed() || listening!=issue.number)return@launch
            if(!lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) {
                listening=null
                return@launch draw()
            }
            if(track==null || !store.canPlay(track) || PreviewSpan.at(track.duration,cue)==null) {
                listening=null
                toast("Проверьте издание и время в библиотеке ASIS")
                return@launch draw()
            }
            val player=WavePreview(this@showPublicIssues,account) { active,_ ->
                if(active==null)listening=null
                if(allowed())draw()
            }
            sample=player
            player.toggle(track,cue)
            if(player.id==null)stopSample()
        }
    }
    fun update(action:String, numbers:List<Int> = emptyList()) {
        if (!allowed() || numbers.any { it in changing }) return
        val updated=numbers.singleOrNull()?.let { issues[it]?.updated }
        changing.addAll(numbers)
        draw()
        lifecycleScope.launch {
            try {
                lock.withLock {
                    if (!allowed()) return@withLock
                    val result=withContext(Dispatchers.IO) {
                        val session=ModerationApi.open(store,account,grant,true){ !store.offline }
                        try {
                            try { session.issues(action,numbers,updated).also { check(issueChangeConfirmed(action,numbers,it)) } }
                            catch(e:CancellationException){throw e}
                            catch(e:Exception) {
                                if(action=="list")throw e
                                val current=session.issues("list",emptyList())
                                if(!issueChangeConfirmed(action,numbers,current))throw e
                                current
                            }
                        }
                        finally { store.scope.launch(Dispatchers.IO) { runCatching { session.end() } } }
                    }
                    if (allowed()) {
                        marks=result
                        statusError=""
                    }
                }
            } catch (e:CancellationException) {throw e}
            catch (e:Exception) {
                statusError=when((e as? ModerationFailure)?.status) {
                    401,403->"Проверьте вход администратора."
                    404,409->"Обращение закрыто или изменилось. Обновите список."
                    429->"Слишком много запросов. Повторите позже."
                    502,503,504->"GitHub временно недоступен. Повторите позже."
                    else->"Сервер не подтвердил статус обращения."
                }
                marks=null
            } finally {
                changing.removeAll(numbers.toSet())
                if (allowed()) draw()
            }
        }
    }
    fun showDetails(issue: PublicIssues.Issue) {
        if (!allowed()) return
        stopSample()
        var reading:Job?=null
        val detail=ToolPanel(this,"Заявка #"+issue.number) { reading?.cancel();stopSample() }
        selected=detail
        detail.section(issue.title)
        detail.note(issue.author+" · "+issue.created)
        detail.note(issue.body.ifBlank { "Без описания" })
        val id=issue.track
        if(id!=null) {
            if(issue.cue!=null)detail.row("Слушать с "+reportTimestamp(issue.moment),"Ещё одно нажатие остановит фрагмент",Symbol.PLAY) {
                listen(issue)
            }
            detail.row("Проверить · "+reportTimestamp(issue.moment),"Открыть издание в библиотеке ASIS", Symbol.EDIT) {
                stopSample()
                if(allowed()) showLibraryEditor(null,id,issue.album,issue.moment)
            }
        } else detail.row("Найти запись вручную",icon=Symbol.SEARCH) { if(allowed())showLibraryEditor(null) }
        detail.row("Открыть на GitHub",icon=Symbol.LINK) { github(issue.url) }
        detail.section("Комментарии")
        fun comments(p:Int) {
            if(reading?.isActive==true)return
            val note=detail.note("Загружаем…")
            reading=lifecycleScope.launch {
                val replies=PublicIssues.comments(issue.number,p)
                if(!allowed() || !detail.sheet.isShowing)return@launch
                detail.list.removeView(note)
                if(replies==null) {
                    detail.note("GitHub временно недоступен. Проверьте сеть или лимит запросов.")
                    detail.row("Повторить") { comments(p) }
                } else {
                    if(replies.first.isEmpty() && p==1)detail.note("Комментариев пока нет")
                    replies.first.forEach { detail.note(it) }
                    if(replies.second) {
                        lateinit var next: android.view.View
                        next=detail.row("Ещё комментарии") { detail.list.removeView(next);comments(p+1) }
                    }
                }
            }
        }
        detail.show()
        comments(1)
    }
    fun load(reset:Boolean) {
        if (!allowed() || loading?.isActive==true)return
        val request=if(reset)1 else page
        if(reset)update("list")
        loading=lifecycleScope.launch {
            val result=PublicIssues.load(request)
            if(!allowed())return@launch
            if(result==null) {
                retryReset=reset
                error="Не удалось загрузить список. Проверьте сеть или повторите после сброса лимита GitHub."
            } else {
                if(reset)issues.clear()
                result.issues.forEach{ issues[it.number]=it }
                page=request+1
                more=result.more
                error=""
                lastSuccess=android.text.format.DateFormat.getTimeFormat(this@showPublicIssues).format(java.util.Date())
            }
            loading=null
            draw()
        }
        draw()
    }
    draw={
        val top=panel.scroll.scrollY
        panel.list.removeAllViews()
        panel.row("Открыть на GitHub",icon=Symbol.LINK){github(TrackReport.ISSUES)}
        if(lastSuccess.isNotEmpty())panel.note("Обновлено в "+lastSuccess)
        if(error.isNotBlank())panel.note(error)
        if(statusError.isNotBlank()){
            panel.note(statusError)
            panel.row("Проверить статус",icon=Symbol.REPEAT){ update("list") }
        }
        if(loading!=null)panel.note("Загружаем обращения…")
        else panel.row(if(error.isBlank())"Обновить список" else "Повторить",icon=Symbol.REPEAT){load(error.isBlank() || retryReset)}
        if(issues.isEmpty() && !more)panel.note("Открытых обращений нет.")
        val now=System.currentTimeMillis()/1000
        val done=marks.orEmpty().filterValues { !it.pending(now) }.keys.toList()
        if(done.isNotEmpty())panel.row("Очистить заявки · "+done.size,"Закрыть обработанные на GitHub досрочно") {
            if(allowed())tuneConfirm("Очистить заявки?", "Закрыть обработанные",
                "Будет закрыто заявок: "+done.size+". История и комментарии сохранятся.",destructive=true) {
                if(allowed())update("clear",done)
            }
        }
        for(issue in issues.values) {
            val n=issue.number
            val mark=marks?.get(n)
            val state=when {
                n in changing -> "Сохраняем…"
                marks==null && statusError.isNotBlank() -> "Статус неизвестен"
                marks==null -> "Проверяем статус"
                mark==null -> "Открыта"
                mark.pending(now) -> "Ожидает закрытия на GitHub"
                else -> "Обработано · закрытие через "+((mark.at+86400-now+3599)/3600)+" ч"
            }
            panel.row("#$n · "+issue.title,issue.author+" · "+issue.created+"\n"+issue.reason+" · "+state){showDetails(issue)}
            if(issue.track!=null && issue.cue!=null) panel.row(
                if(listening==n)"Остановить фрагмент" else "Слушать с "+reportTimestamp(issue.moment),
                icon=if(listening==n)Symbol.PAUSE else Symbol.PLAY) { listen(issue) }
            if(marks!=null && n !in changing) panel.row(if(mark==null)"Обработано" else "Отменить обработку", icon=Symbol.CHECK) {
                update(if(mark==null)"done" else "undo",listOf(n))
            }
        }
        if(more && loading==null && page>1 && error.isBlank())panel.row("Загрузить ещё") { load(false) }
        panel.scroll.post {panel.scroll.scrollTo(0,top)}
    }
    panel.show()
    observer=lifecycleScope.launch { store.profile.collect { if(!allowed())panel.sheet.dismiss() } }
    load(true)
}

internal fun issueChangeConfirmed(action:String, ids:List<Int>, marks:Map<Int,IssueMark>) =
    if(action=="list")ids.isEmpty() else ids.isNotEmpty() && ids.all { id ->
        when(action){
            "done"->id in marks
            "undo"->id !in marks
            "clear"->marks[id]?.pending(0)==true
            else->false
        }
    }
