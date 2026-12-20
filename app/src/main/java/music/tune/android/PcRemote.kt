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
    val cover: String? = null, val mirror: Boolean = true,
    val supportsSelection: Boolean = false, val selection: String = "",
    val shuffle: Boolean = false, val repeat: Int = 0, val disliked: Boolean = false,
    val receivedAt: Long = 0, val metadata: Track? = null, val upcoming: List<Track> = emptyList(),
    val bluetoothName: String? = null, val waveProfile: String? = null, val sqProfile: String? = null
) {
    val hasTrack get() = connected && trackId.isNotBlank()
    val controlsPc get() = connected && mirror
    val onPhone get() = controlsPc && hasTrack

    fun estimatedPosition(now: Long): Long {
        val elapsed = if (playing && receivedAt > 0) (now - receivedAt).coerceIn(0L, 1100L) else 0L
        return (position + elapsed).coerceIn(0L, duration)
    }

    fun withSnapshot(next: PcRemoteState) = next.copy(
        mirror = mirror, metadata = metadata.takeIf { trackId == next.trackId }, cover = cover.takeIf { trackId == next.trackId }
    )

    fun displayTrack(): Track? {
        if (!onPhone) return null
        val names = if (artist.isBlank()) emptyList() else listOf(Card(Kind.ARTIST, "", artist))
        return Track(trackId, title.ifBlank { "Без названия" }, metadata?.artists?.takeIf { it.isNotEmpty() } ?: names,
            cover, duration, album = metadata?.album, explicit = metadata?.explicit == true)
    }

    fun sameDisplay(other: PcRemoteState) = mirror == other.mirror &&
        bluetoothName == other.bluetoothName && waveProfile == other.waveProfile && sqProfile == other.sqProfile &&
        metadata == other.metadata && upcoming == other.upcoming && shuffle == other.shuffle && repeat == other.repeat && disliked == other.disliked &&
        trackId == other.trackId && title == other.title &&
        artist == other.artist && connected == other.connected && cover == other.cover &&
        playing == other.playing && liked == other.liked && canLike == other.canLike && duration == other.duration
}

internal object PcRemoteProtocol {
    fun select(ids: List<String>, index: Int): JSONObject? {
        fun valid(id: String) = id.length in 1..19 && id.all { it in '0'..'9' } && !PersonalSongs.imported(id)
        val chosen = ids.getOrNull(index) ?: return null
        if (!valid(chosen)) return null
        val start = (index - 16).coerceIn(0, (ids.size - 64).coerceAtLeast(0))
        val window = ids.subList(start, minOf(ids.size, start + 64))
        val before = window.take(index - start).count(::valid)
        val keys = window.filter(::valid).map { if (it == PersonalSongs.NOW) PersonalSongs.SHARED_NOW else it }
        return JSONObject().put("cmd","select").put("ids",org.json.JSONArray(keys)).put("index",before)
    }

    fun wave(seeds: List<String>): JSONObject? {
        if (seeds.size !in 1..12 || seeds.any { it.length !in 1..160 || ':' !in it ||
                !it.matches(Regex("[a-zA-Z0-9:_.-]+")) }) return null
        return JSONObject().put("cmd","wave").put("seeds",org.json.JSONArray(seeds))
    }

    fun command(cmd: String, value: Long, trackId: String): JSONObject? {
        if (cmd == "volume") {
            if (value !in 0L..100L || trackId.isNotEmpty()) return null
        } else {
            if (trackId.isBlank() || trackId.length > 512) return null
            when (cmd) {
                "seek" -> if (value !in 0L..86_400_000L) return null
                "play", "pause", "previous", "next", "like", "dislike", "repeat", "shuffle" -> if (value != 0L) return null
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
        fun label(key: String) = (data.opt(key) as? String)?.let(::outputLabel)
        val duration = data.getLong("duration").coerceIn(0L,86_400_000L)
        return PcRemoteState(
            connected = true,
            bluetoothName = label("bluetoothName"), waveProfile = label("waveProfile"), sqProfile = label("sqProfile"),
            upcoming = buildList {
                val rows = data.optJSONArray("upcoming") ?: return@buildList
                for (i in 0 until minOf(8, rows.length())) {
                    val row = rows.getJSONObject(i)
                    add(Track(row.getString("id").take(96), row.getString("title").take(64),
                        listOf(Card(Kind.ARTIST, "", row.getString("artist").take(48)))))
                }
            },
            supportsSelection = data.optBoolean("select"), selection = data.optString("selection"),
            shuffle = data.optBoolean("shuffle"), repeat = data.optInt("repeat").coerceIn(0,2),
            disliked = data.optBoolean("disliked"),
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
    fun select(request: JSONObject?): String {
        val session = current
        val now = status.value
        return when {
            session == null || !now.controlsPc || store.profile.value?.uid != session.uid -> "Пульт отключён"
            !now.supportsSelection -> "Обновите ASIS на компьютере для выбора музыки с телефона"
            request == null -> "Этот источник недоступен на ПК"
            !session.commands.trySend(request).isSuccess -> "Повторите выбор через секунду"
            request.has("insert") -> "Отправлено в очередь ПК"
            else -> "Запускаем на компьютере"
        }
    }

    @Synchronized
    fun jump(from: String, offset: Int, target: String): Boolean {
        val now = status.value
        val session = current ?: return false
        if (!now.onPhone || session.uid != store.profile.value?.uid || now.trackId != from ||
            now.upcoming.getOrNull(offset - 1)?.id != target) return false
        return session.commands.trySend(JSONObject().put("cmd","jump").put("trackId",from)
            .put("value",offset).put("target",target)).isSuccess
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
        if (cmd in listOf("dislike","repeat","shuffle") && !now.supportsSelection) return false
        if ((cmd == "like" || cmd == "dislike") && !now.canLike) return false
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
                        val snapshot = PcRemoteProtocol.state(PcRemoteProtocol.read(pipe)).copy(receivedAt = android.os.SystemClock.elapsedRealtime())
                        synchronized(this@PcRemote) {
                            if (current !== session || store.profile.value?.uid != uid) return@launch
                            val previous = status.value
                            status.value = previous.withSnapshot(snapshot)
                            if (previous.trackId != snapshot.trackId) {
                                session.art?.cancel()
                                if (snapshot.hasTrack) session.art = store.scope.launch(Dispatchers.IO) {
                                    val id = snapshot.trackId
                                    val details = optional {
                                        when {
                                            PersonalSongs.personalId(id) -> store.personal.all().find { it.id == id }
                                            store.offline || id.toLongOrNull() == null -> null
                                            else -> store.online { tracks(listOf(id)).find { it.id == id } }
                                        }
                                    }
                                    synchronized(this@PcRemote) {
                                        if (isActive && current === session && status.value.trackId == id)
                                            status.value = status.value.copy(cover = details?.cover, metadata = details)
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
