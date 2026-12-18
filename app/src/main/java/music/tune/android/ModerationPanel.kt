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
    val panel = ToolPanel(this,"Обращения на GitHub") {
        loading?.cancel()
        observer?.cancel()
        selected?.sheet?.dismiss()
    }
    fun allowed() = panel.sheet.isShowing && !isDestroyed && !isFinishing &&
        ModerationAccess.current(store,account,grant)
    fun github(url:String) {
        if (!allowed()) return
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
    lateinit var draw: ()->Unit
    fun update(action:String, numbers:List<Int> = emptyList()) {
        if (!allowed() || numbers.any { it in changing }) return
        changing.addAll(numbers)
        draw()
        lifecycleScope.launch {
            try {
                lock.withLock {
                    if (!allowed()) return@withLock
                    val result=withContext(Dispatchers.IO) {
                        val session=ModerationApi.open(store,account,grant,true){ !store.offline }
                        try { session.issues(action,numbers) }
                        finally { store.scope.launch(Dispatchers.IO) { runCatching { session.end() } } }
                    }
                    if (allowed()) {
                        marks=result
                        statusError=""
                    }
                }
            } catch (e:CancellationException) {throw e}
            catch (_:Exception) {
                statusError="Не удалось проверить отметки. Обновите список перед повтором."
                marks=null
            } finally {
                changing.removeAll(numbers.toSet())
                if (allowed()) draw()
            }
        }
    }
    fun showDetails(issue: PublicIssues.Issue) {
        if (!allowed()) return
        var reading:Job?=null
        val detail=ToolPanel(this,"Заявка #"+issue.number) { reading?.cancel() }
        selected=detail
        detail.section(issue.title)
        detail.note(issue.author+" · "+issue.created)
        detail.note(issue.body.ifBlank { "Без описания" })
        val id=issue.track
        if(id!=null) {
            detail.row("Проверить · "+reportTimestamp(issue.moment),"Открыть издание в библиотеке ASIS", Symbol.EDIT) {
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
        if(statusError.isNotBlank())panel.note(statusError)
        if(loading!=null)panel.note("Загружаем обращения…")
        else panel.row(if(error.isBlank())"Обновить список" else "Повторить",icon=Symbol.REPEAT){load(true)}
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
                n in changing -> "Обновляем…"
                marks==null -> "Проверяем статус"
                mark==null -> "Открыта"
                mark.pending(now) -> "Ожидает закрытия на GitHub"
                else -> "Обработано · закрытие через "+((mark.at+86400-now+3599)/3600)+" ч"
            }
            panel.row("#$n · "+issue.title,issue.author+" · "+issue.created+"\n"+issue.reason+" · "+state){showDetails(issue)}
            if(marks!=null && mark?.pending(now)!=true) panel.row(if(mark==null)"Обработано" else "Отменить обработку", icon=Symbol.CHECK) {
                update(if(mark==null)"done" else "undo",listOf(n))
            }
        }
        if(more && loading==null && page>1)panel.row("Загрузить ещё") { load(false) }
        panel.scroll.post {panel.scroll.scrollTo(0,top)}
    }
    panel.show()
    observer=lifecycleScope.launch { store.profile.collect { if(!allowed())panel.sheet.dismiss() } }
    load(true)
}
