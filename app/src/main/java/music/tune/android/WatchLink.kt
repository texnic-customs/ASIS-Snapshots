package music.tune.android

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import com.google.android.gms.tasks.Task
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.Node
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal suspend fun <T> Task<T>.watchResult(): T = suspendCancellableCoroutine { continuation ->
    addOnCompleteListener { result ->
        if (continuation.isActive) {
            if (result.isSuccessful) continuation.resume(result.result)
            else continuation.resumeWithException(MusicError("Нет связи между часами и телефоном"))
        }
    }
}

internal suspend fun Context.localWatchNodes(): List<Node> =
    Wearable.getNodeClient(applicationContext).connectedNodes.watchResult().filter { it.isNearby }

internal suspend fun Context.sendWatch(node: String, path: String, message: JSONObject) {
    Wearable.getMessageClient(applicationContext)
        .sendMessage(node, path, message.toString().toByteArray(Charsets.UTF_8)).watchResult()
}

// A binding authorizes only this phone-watch pair and this account, never another
// account on a shared device. No account credentials go in SharedPreferences.
internal class WatchBinding(context: Context) {
    private val prefs = context.getSharedPreferences("watch.binding.v1", Context.MODE_PRIVATE)

    fun get(): WatchPeer? {
        val link = prefs.getString("link", null)?.takeIf(WatchWire::validId) ?: return null
        return WatchPeer(
            prefs.getString("node", null) ?: return null,
            prefs.getString("owner", null) ?: return null,
            link
        )
    }

    fun set(node: String, uid: String, link: String) {
        require(WatchWire.validId(link) && node.isNotBlank() && uid.isNotBlank())
        prefs.edit().putString("node",node).putString("owner",digest(uid)).putString("link",link).apply()
    }

    fun forget() = prefs.edit().clear().apply()
}

internal class WatchLink(private val host: Context) {
    private val store get() = (host.applicationContext as TuneApp).store
    private val binding = WatchBinding(host)
    private val previews = WatchPreviewCache()
    private var pairing = false
    private var revision = 0

    fun paired(): Boolean {
        val uid = store.profile.value?.uid ?: return false
        return binding.get()?.owner == digest(uid)
    }

    fun forget() {
        revision++
        previews.clear()
        binding.forget()
    }

    private fun foreground() = host is ComponentActivity && !host.isFinishing && !host.isDestroyed &&
        host.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)

    private suspend fun nearby(node: String) {
        if (host.localWatchNodes().none { it.id == node })
            throw MusicError("Телефон не рядом. Проверьте Bluetooth")
    }

    private suspend fun ask(node: String, request: JSONObject): JSONObject {
        val client = Wearable.getMessageClient(host.applicationContext)
        val result = CompletableDeferred<JSONObject>()
        val id = request.getString("id")
        previews.prepare(request)
        val listener = MessageClient.OnMessageReceivedListener { event ->
            if (event.sourceNodeId == node && event.path == WatchWire.REPLY) {
                val packet = WatchWire.read(event.data)
                if (packet?.optString("id") == id) result.complete(packet)
            }
        }
        try {
            client.addListener(listener).watchResult()
            currentCoroutineContext().ensureActive()
            host.sendWatch(node, WatchWire.REQUEST, request)
            return result.await().also { previews.restore(request, it) }
        } finally {
            result.cancel()
            runCatching { client.removeListener(listener) }
        }
    }

    suspend fun pair(onCode: (String) -> Unit) {
        if (pairing) throw MusicError("Связь уже настраивается")
        pairing = true
        val attempt = ++revision
        val requestId = WatchWire.id()
        var pendingNode: String? = null
        var signedIn = false
        try {
            withTimeout(WatchWire.WINDOW_MS) {
                val nodes = withTimeout(8_000) { host.localWatchNodes() }
                val phone = nodes.singleOrNull() ?: throw MusicError(if (nodes.isEmpty())
                    "Поднесите телефон и проверьте Bluetooth" else "Оставьте рядом один связанный телефон")
                val keys = withContext(Dispatchers.Default) { WatchWire.keyPair() }
                val publicKey = WatchWire.publicPart(keys)
                fun checkScreen() {
                    if (revision != attempt || !foreground()) throw CancellationException("Pairing cancelled")
                }
                checkScreen()
                onCode(WatchWire.code(requestId, publicKey))
                pendingNode = phone.id
                val response = ask(phone.id, JSONObject().put("id", requestId)
                    .put("action","pair").put("key", publicKey))
                when (response.optString("status")) {
                    "denied" -> throw MusicError("Запрос отклонён на телефоне")
                    "busy" -> throw MusicError("На телефоне ждёт другой запрос")
                    "logout" -> throw MusicError("Войдите в ASIS на телефоне")
                    "approved" -> Unit
                    else -> throw MusicError("Обновите ASIS на телефоне и повторите")
                }
                checkScreen()
                nearby(phone.id)
                val grant = withContext(Dispatchers.Default) { WatchWire.open(keys,response,requestId) }
                checkScreen()
                try {
                    store.login(grant.getString("token"), keepCurrentAccount = true)
                    signedIn = true
                    binding.forget()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: MusicError) {
                    if (e.status == 409) throw e
                    throw MusicError("Проверьте аккаунт и сеть часов")
                } catch (_: Exception) {
                    throw MusicError("Не удалось войти. Проверьте интернет на часах")
                } finally { grant.remove("token") }
                checkScreen()
                val link = grant.getString("link")
                val uid = store.requireUser().uid
                val ack = withTimeout(8_000) {
                    ask(phone.id, JSONObject().put("id", WatchWire.id()).put("action", "finish").put("link",link))
                }
                checkScreen()
                if (ack.optString("status") != "linked" || store.profile.value?.uid != uid)
                    throw MusicError("Пульт не подключён. Повторите сопряжение")
                binding.set(phone.id,uid,link)
                pendingNode = null
            }
        } catch (_: TimeoutCancellationException) {
            if (signedIn) throw MusicError("Вход выполнен. Повторите подключение пульта")
            throw MusicError("Нет ответа. Откройте настройки часов в ASIS на телефоне и повторите")
        } catch (e: CancellationException) {
            throw e
        } catch (e: MusicError) {
            if (signedIn) throw MusicError("Вход выполнен. Повторите подключение пульта")
            throw e
        } catch (_: Exception) {
            if (signedIn) throw MusicError("Вход выполнен. Повторите подключение пульта")
            throw MusicError("Проверьте Bluetooth и версию ASIS на телефоне")
        } finally {
            pairing = false
            pendingNode?.let { node ->
                // Best effort only. Requests also expire on the phone.
                runCatching {
                    val packet = JSONObject().put("action","cancel").put("id",requestId)
                    Wearable.getMessageClient(host.applicationContext)
                        .sendMessage(node, WatchWire.REQUEST, packet.toString().toByteArray())
                }
            }
        }
    }

    suspend fun move(action:String, queue:QueueHandoff?=null, expected:String?=null):QueueHandoff? {
        require(action in listOf("moveRead","movePause","movePlay"))
        val peer=binding.get()?.takeIf{paired()} ?: throw MusicError("Свяжите часы с телефоном",401)
        val reply=withTimeout(14000L){
            nearby(peer.node)
            if(!foreground()||binding.get()!=peer||!paired()) throw MusicError("Связь прервана",401)
            ask(peer.node,JSONObject().put("id",WatchWire.id()).put("action",action).put("link",peer.link)
                .put("queue",queue?.pack()).put("expected",expected))
        }
        if(binding.get()!=peer||!paired()) throw MusicError("Связь прервана",401)
        if(reply.optString("status")!="handoff") throw MusicError("Нужен доступный трек каталога",404)
        return if(action=="movePlay") null else QueueHandoff.parse(reply.optJSONObject("queue"))
            ?: throw MusicError("Очередь недоступна",404)
    }

    suspend fun command(action: String = "state", positionMs: Long? = null, trackId: String? = null,
                        tileState: Boolean? = null, lyrics: Boolean = false): WatchPhoneState {
        if (!WatchWire.action(action)) throw MusicError("Команда не поддерживается")
        val peer = binding.get()?.takeIf { paired() } ?: throw MusicError("Свяжите часы с телефоном")
        try {
            return withTimeout(if (action == "state") 6_000 else 14_000) {
                nearby(peer.node)
                val tile = BuildConfig.IS_WATCH && host is android.app.Service &&
                    (action == "state" || (tileState != null && !trackId.isNullOrBlank() &&
                        action in setOf("like", "previous", "toggle", "next")))
                if ((!foreground() && !tile) || binding.get() != peer || !paired())
                    throw MusicError("Пульт отключён")
                val request = JSONObject().put("id",WatchWire.id()).put("action",action).put("link",peer.link)
                if (lyrics && !tile && action == "state") request.put("lyrics", true)
                if (tile && tileState != null) request.put("tileTrack", trackId).put("tileState", tileState)
                if (action == "seek") {
                    if (positionMs == null || positionMs < 0 || trackId.isNullOrBlank())
                        throw MusicError("Выберите трек на телефоне")
                    request.put("position",positionMs).put("trackId",trackId)
                }
                val reply = ask(peer.node,request)
                if (binding.get() != peer || !paired()) throw MusicError("Пульт отключён")
                when (reply.optString("status")) {
                    "state" -> WatchWire.state(reply)
                    "revoked" -> {
                        forget()
                        throw MusicError("Доступ пульта отключён. Свяжите часы снова")
                    }
                    "logout" -> throw MusicError("Проверьте аккаунт в ASIS на телефоне")
                    "empty" -> throw MusicError("Запустите музыку на телефоне")
                    "busy" -> throw MusicError("Телефон занят. Повторите через пару секунд")
                    else -> throw MusicError("Откройте ASIS на телефоне и повторите")
                }
            }
        } catch (_: TimeoutCancellationException) {
            throw MusicError("Телефон не ответил")
        } catch (e: CancellationException) {
            throw e
        } catch (e: MusicError) {
            throw e
        } catch (_: Exception) {
            throw MusicError("Проверьте подключение к телефону")
        }
    }
}
