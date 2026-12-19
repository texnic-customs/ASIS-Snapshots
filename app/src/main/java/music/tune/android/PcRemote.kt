package music.tune.android

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.Socket

internal data class PcRemoteState(
    val connected: Boolean = false, val connecting: Boolean = false, val message: String = "",
    val trackId: String = "", val title: String = "", val artist: String = "",
    val playing: Boolean = false, val liked: Boolean = false, val canLike: Boolean = false,
    val position: Long = 0L, val duration: Long = 0L, val volume: Int = 0,
    val cover: String? = null, val mirror: Boolean = true
) {
    val hasTrack get() = connected && trackId.isNotBlank()
    val onPhone get() = mirror && hasTrack

    fun withSnapshot(next: PcRemoteState) = next.copy(
        mirror = mirror, cover = cover.takeIf { trackId == next.trackId }
    )

    fun displayTrack(): Track? {
        if (!onPhone) return null
        val names = if (artist.isBlank()) emptyList() else listOf(Card(Kind.ARTIST, "", artist))
        return Track(trackId, title.ifBlank { "Без названия" }, names, cover, duration)
    }

    fun sameDisplay(other: PcRemoteState) = mirror == other.mirror && trackId == other.trackId && title == other.title &&
        artist == other.artist && connected == other.connected && cover == other.cover &&
        playing == other.playing && liked == other.liked && canLike == other.canLike && duration == other.duration
}

internal object PcRemoteProtocol {
    fun command(cmd: String, value: Long, trackId: String): JSONObject? {
        if (cmd == "volume") {
            if (value !in 0L..100L || trackId.isNotEmpty()) return null
        } else {
            if (trackId.isBlank() || trackId.length > 512) return null
            when (cmd) {
                "seek" -> if (value !in 0L..86_400_000L) return null
                "play", "pause", "previous", "next", "like" -> if (value != 0L) return null
                else -> return null
            }
        }
        return JSONObject().put("cmd",cmd).put("trackId",trackId).put("value",value)
    }

    fun open(socket: Socket, uid: String, password: String, sync: Boolean): Pair<BridgePipe,String?> {
        // A non-alphabet prefix separates this session from the existing file protocol.
        val pipe = BridgePipe(socket, uid, "remote/2/" + password)
        pipe.put(JSONObject().put("hello",2).put("sync",sync))
        val response = read(pipe)
        require(response.getInt("hello") == 2)
        val transfer = if (sync) BridgeWire.password(response.getString("transfer")) else null
        return pipe to transfer
    }

    fun read(pipe: BridgePipe) = JSONObject(pipe.read(16384).toString(Charsets.UTF_8))

    fun state(data: JSONObject): PcRemoteState {
        val duration = data.getLong("duration").coerceIn(0L,86_400_000L)
        return PcRemoteState(
            connected = true,
            message = if (data.optBoolean("stale")) "Трек на компьютере сменился" else "Компьютер подключён",
            trackId = data.getString("trackId").also { require(it.length <= 512) },
            title = data.getString("title").take(512), artist = data.getString("artist").take(512),
            playing = data.getBoolean("playing"), liked = data.getBoolean("liked"),
            canLike = data.getBoolean("canLike"), position = data.getLong("position").coerceIn(0L,duration),
            duration = duration, volume = data.getInt("volume").coerceIn(0,100)
        )
    }
}

/** Owned by the signed-in store. A sheet can come and go without holding the socket. */
internal class PcRemote(private val store: MusicStore) {
    private val status = MutableStateFlow(PcRemoteState())
    val state = status.asStateFlow()
    private class Session(val uid: String) {
        val link = Socket()
        val commands = Channel<JSONObject>(8)
        var job: Job? = null
        var art: Job? = null
    }
    private var current: Session? = null

    @Synchronized
    fun disconnect() {
        val old = current
        current = null
        old?.art?.cancel()
        old?.job?.cancel()
        old?.commands?.close()
        runCatching { old?.link?.close() }
        status.value = PcRemoteState()
    }

    @Synchronized
    fun toggleMirror() {
        val now = status.value
        if (now.connected) status.value = now.copy(mirror = !now.mirror)
    }

    @Synchronized
    fun send(cmd: String, value: Long = 0L, expected: String? = null): Boolean {
        val session = current ?: return false
        val now = status.value
        if (expected != null && now.trackId != expected) return false
        if (!now.connected || store.profile.value?.uid != session.uid) return false
        if (cmd == "like" && !now.canLike) return false
        if (cmd == "seek" && value > now.duration) return false
        val request = PcRemoteProtocol.command(cmd,value,if (cmd == "volume") "" else now.trackId)
            ?: return false
        return session.commands.trySend(request).isSuccess
    }

    @Synchronized
    fun connect(host: String, code: String, sync: Boolean): Boolean {
        if (current != null) return false
        val uid = store.profile.value?.uid?.takeIf { it.isNotBlank() } ?: return false
        if (BridgeWire.remotePairing("ASIS:2:$host:$code") == null) return false
        if (sync && store.pcTransfers.state.value.active) {
            status.value = PcRemoteState(message = "Дождитесь окончания обмена или выберите «Только пульт»")
            return false
        }
        val session = Session(uid)
        current = session
        status.value = PcRemoteState(connecting = true, message = "Подключаемся к компьютеру…")
        session.job = store.scope.launch(Dispatchers.IO) {
            var reason = "Не удалось подключиться. Проверьте общую сеть, аккаунт, код и TCP 46271 на ПК."
            try {
                session.link.use { socket ->
                    val ip = BridgeWire.host(host)
                    socket.connect(InetSocketAddress(ip,46271), 8000)
                    socket.soTimeout = 12000
                    socket.tcpNoDelay = true
                    val (pipe, secret) = PcRemoteProtocol.open(socket,uid,code,sync)
                    synchronized(this@PcRemote) {
                        if (current !== session || store.profile.value?.uid != uid) return@launch
                        if (secret != null && !store.pcTransfers.start(uid,ip,secret)) {
                            reason = "Не удалось начать обмен. Повторите подключение после текущей передачи."
                            return@launch
                        }
                    }
                    reason = "Связь с ПК прервалась. Покажите новый QR-код на компьютере."
                    var next = JSONObject().put("cmd","poll")
                    while (isActive && store.profile.value?.uid == uid) {
                        pipe.put(next)
                        val snapshot = PcRemoteProtocol.state(PcRemoteProtocol.read(pipe))
                        synchronized(this@PcRemote) {
                            if (current !== session || store.profile.value?.uid != uid) return@launch
                            val previous = status.value
                            status.value = previous.withSnapshot(snapshot)
                            if (previous.trackId != snapshot.trackId) {
                                session.art?.cancel()
                                if (snapshot.hasTrack) session.art = store.scope.launch(Dispatchers.IO) {
                                    val id = snapshot.trackId
                                    val cover = optional {
                                        when {
                                            PersonalSongs.personalId(id) -> store.personal.all().find { it.id == id }
                                            store.offline || id.toLongOrNull() == null -> null
                                            else -> store.online { tracks(listOf(id)).find { it.id == id } }
                                        }?.cover
                                    }
                                    synchronized(this@PcRemote) {
                                        if (isActive && current === session && status.value.trackId == id)
                                            status.value = status.value.copy(cover = cover)
                                    }
                                }
                            }
                        }
                        next = withTimeoutOrNull(if (snapshot.playing) 800L else 1800L) {
                            session.commands.receive()
                        } ?: JSONObject().put("cmd","poll")
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Credentials and protocol details never go to logs or the UI.
            } finally {
                session.art?.cancel()
                session.commands.close()
                synchronized(this@PcRemote) {
                    if (current === session) {
                        current = null
                        status.value = PcRemoteState(message = reason)
                    }
                }
            }
        }
        return true
    }
}
