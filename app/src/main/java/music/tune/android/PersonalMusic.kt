package music.tune.android

import android.content.Context
import android.net.Uri
import android.media.MediaMetadataRetriever
import android.provider.OpenableColumns
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.File
import java.util.Locale
import java.util.UUID

/** Keep public track IDs for replacements so likes, recommendations and album links still work. */
internal object PersonalSongs {
    fun imported(id: String) = personalId(id) && !bundled(id)

    fun artistPage(id: String, candidates: List<Track>): MusicPage? {
        if (id.isBlank()) return null
        val songs = candidates.filter { song -> song.artists.any { it.id == id } }.distinctBy { it.id }
        val artist = songs.firstOrNull()?.artists?.first { it.id == id } ?: return null
        val releases = songs.mapNotNull { it.album }.distinctBy { it.id }
        return MusicPage(artist, songs, ArtistDiscography.split(releases))
    }
    fun privateAlbum(id: String) = id.toLongOrNull()?.let { it in 8_000_000_000L..8_999_999_999L } == true
    fun privateArtist(id: String) = id.toLongOrNull()?.let { it in 800_000_000L..899_999_999L } == true
    // Separate from the legacy private import. Never send this ID to Yandex.
    const val SHARED_NOW = "9999211001"
    const val NOW = "810000000000001"
    const val LONDON = "132069094"
    const val CIRCUS = "118841478"
    val now = Track(NOW, "СЕЙЧАС", listOf(Card(Kind.ARTIST, "10213190", "NEWLIGHTCHILD")),
        cover = "tune-cover:personal-now", duration = 99210L, album = Card(Kind.ALBUM, "26642964", "IN MY DNA"), explicit = true,
        originalAvailable = false, alternate = true, year = 2023)
    val london = Track(LONDON, "4 am in London", listOf(Card(Kind.ARTIST, "4841426", "T-Fest")),
        cover = "tune-cover:personal-london", duration = 180980L, album = Card(Kind.ALBUM, "41355581", "4 am in London"), explicit = true,
        originalAvailable = true, alternate = true, year = 2024)
    val circus = Track(CIRCUS, "na Circus", listOf(
        Card(Kind.ARTIST, "12666124", "FRIENDLY THUG 52 NGG"),
        Card(Kind.ARTIST, "3246342", "Скриптонит")),
        cover = "music-avatars.music.yandex.net/get-music-content/17655650/fe410a6f.a.28026987-4/%%",
        duration = 191_548L, album = Card(Kind.ALBUM, "28026987", "Cristoforo Colombo"),
        explicit = true, originalAvailable = true, alternate = true, year = 2023)
    private val published by lazy { listOf(
        now.copy(id = SHARED_NOW,cover = "music-avatars.music.yandex.net/get-music-content/9837803/eb558b41.a.26642964-1/%%"),
        london.copy(cover = "music-avatars.music.yandex.net/get-music-content/17674835/6741de7c.a.41355581-1/%%"), circus) }

    fun sharedTrack(id: String, lookup: (String) -> SharedAudio.Entry?): Track? {
        val entry = lookup(id) ?: return null
        val song = published.firstOrNull { it.id == id } ?: run {
            if ((entry.artist.isBlank() && entry.artists.isEmpty()) || entry.title.isBlank()) return null
            val album = entry.album.takeUnless { it=="0" }?.let {
                Card(Kind.ALBUM,it,entry.release.ifBlank { entry.title },cover=entry.cover)
            }
            return Track(id,entry.title,entry.artists.ifEmpty { listOf(Card(Kind.ARTIST,entry.artistId,entry.artist)) },entry.cover,
                entry.duration,album,originalAvailable=false,alternate=true)
        }
        if (entry.album != song.album?.id) return null
        val cover = entry.cover ?: song.cover
        return song.copy(duration = entry.duration,cover=cover,album=song.album?.copy(cover=cover),
            title=entry.title.takeIf { entry.artists.isNotEmpty() && it.isNotBlank() } ?: song.title,
            artists=entry.artists.ifEmpty { song.artists })
    }
    fun sharedSearch(text: String, local: List<Track>, lookup: (String) -> SharedAudio.Entry?): List<Track> =
        search(published, text).mapNotNull { candidate ->
            val original = if (candidate.id == SHARED_NOW) NOW else candidate.id
            if (local.any { it.id == original || it.id == candidate.id ||
                (key(it.title) == key(candidate.title) && key(it.artistText) == key(candidate.artistText)) }) null
            else sharedTrack(candidate.id, lookup)
        }

    private val recordings = listOf(now to "now.mp3", london to "london.mp3", circus to "circus.mp3")
        .associateBy { it.first.id }
    val tracks = recordings.values.map { it.first }
    fun bundled(id: String) = id in recordings
    fun track(id: String) = recordings[id]?.first
    fun asset(id: String) = recordings[id]?.second
    fun personalId(id: String) = id == NOW || id.length == 15 && (id.startsWith("82") || id.startsWith("83"))
    private val separators = Regex("[^\\p{L}\\p{N}]")
    private fun key(s: String) = s.lowercase(Locale.ROOT).replace('ё','е').replace(separators,"")
    fun search(tracks: List<Track>, text: String): List<Track> {
        val q = key(text)
        if (q.isEmpty()) return emptyList()
        val terms = text.split(Regex("\\s+")).map(::key).filter(String::isNotEmpty)
        return tracks.filter {
            val title = key(it.title)
            val artist = key(it.artistText)
            val album = key(it.album?.title.orEmpty())
            val aliases = when (it.id) {
                NOW, SHARED_NOW -> listOf("newlightchild","неончайлд","ньюлайтчайлд","неолайтчайлд","neonchild","ньюлайтчилд")
                LONDON -> listOf("4утравлондоне","четыреутравлондоне","тфест")
                CIRCUS -> listOf("нациркус","насиркус","нацирк","френдлитаг","skryptonite","scriptonite")
                else -> emptyList()
            }
            q == it.id || q == title || q == artist || (q.length >= 2 && ((artist+title).contains(q) || (title+artist).contains(q) ||
                terms.all { part -> title.contains(part) || artist.contains(part) || album.contains(part) || aliases.any { a -> a.contains(part) } }))
        }.sortedByDescending { key(it.title) == q }
    }
}

internal class PersonalMusic(private val store: MusicStore) {
    private val context: Context get() = store.context
    private fun key(uid: String) = "private-tracks-v1:" + digest(uid)
    private val updates = Mutex()
    private val archive = PersonalArchive(
        File(context.noBackupFilesDir, "personal"), File(context.cacheDir, "personal"),
        context.assets.list("").orEmpty().toSet()
    ) { name -> context.assets.open(name) }

    fun hasBundled(id: String) = PersonalSongs.asset(id)?.let(archive::available) == true
    private fun included() = PersonalSongs.tracks.filter { hasBundled(it.id) }
    private data class Snapshot(val uid: String, val raw: String, val tracks: List<Track>) {
        val byId by lazy { tracks.associateBy { it.id } }
    }
    @Volatile private var latest: Snapshot? = null
    private fun read(uid: String): Snapshot {
        val raw = store.preferences.getString(key(uid), "[]").orEmpty()
        latest?.takeIf { it.uid == uid && it.raw == raw }?.let { return it }
        val tracks = JSONArray(raw).objects().mapNotNull { Track.parse(it) }.filter { PersonalSongs.imported(it.id) }
        return Snapshot(uid, raw, tracks).also { latest = it }
    }
    fun mine(): List<Track> = store.profile.value?.uid?.let { optional { read(it).tracks } }.orEmpty()
    fun all() = included() + store.visiblePersonal(mine())
    fun waveTracks() = included().filter { it.id == PersonalSongs.NOW } + store.visiblePersonal(mine())
    fun search(text: String) = SearchAliases.personal(all(), text)

    fun cards() = mine().asSequence().flatMap { it.artists + listOfNotNull(it.album) }
        .filter { it.id.isNotBlank() }.distinctBy { it.key }
    fun localCards(text: String): List<Card> {
        val query = creditKey(text)
        if (query.isBlank()) return emptyList()
        return cards().filter { SearchAliases.matchesCard(it, text) || creditKey(it.title).contains(query) }
            .sortedByDescending { creditKey(it.title) == query }.take(60).toList()
    }
    fun localPage(card: Card): MusicPage? {
        val tracks = when {
            card.kind == Kind.ALBUM && PersonalSongs.privateAlbum(card.id) -> store.visiblePersonal(mine()).filter { it.album?.id == card.id }
            card.kind == Kind.ARTIST && PersonalSongs.privateArtist(card.id) -> byArtist(card.id)
            else -> return null
        }
        if (tracks.isEmpty()) throw MusicError("Записей на этом устройстве больше нет", 404)
        val albums = tracks.mapNotNull { it.album }.distinctBy { it.id }
        val shelves = if (card.kind == Kind.ARTIST && albums.isNotEmpty()) listOf(Shelf("Альбомы", albums)) else emptyList()
        return MusicPage(card.copy(trackCount = tracks.size), tracks, shelves)
    }
    fun byId(id: String): Track? = when {
        hasBundled(id) -> PersonalSongs.track(id)
        PersonalSongs.personalId(id) -> store.profile.value?.uid?.let { optional { read(it).byId[id] } }
        else -> null
    }
    fun byArtist(id: String, title: String? = null): List<Track> =
        if (id.isEmpty()) emptyList() else all().filter { t -> t.artists.any {
            it.id == id || (it.id.isEmpty() && !title.isNullOrBlank() && it.title.equals(title,ignoreCase=true))
        } }
    private class TooLarge : Exception()
    private data class Preview(val track: Track, val bytes: Long)

    private fun inspect(uri: Uri): Preview {
        if (uri.scheme != "content") throw MusicError("Выберите аудиофайл на телефоне")
        val resolver = context.contentResolver
        val r = MediaMetadataRetriever()
        try {
            val bytes = resolver.openFileDescriptor(uri, "r")?.use { fd ->
                val length = fd.statSize
                if (!ImportLimits.validSize(length)) throw TooLarge()
                r.setDataSource(fd.fileDescriptor)
                length
            } ?: throw MusicError("Не удалось открыть файл")
            fun field(key: Int) = r.extractMetadata(key)
            val ms = field(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            if (ms <= 0L || field(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) != "yes" ||
                field(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes") throw MusicError("Нужен аудиофайл")
            val title = field(MediaMetadataRetriever.METADATA_KEY_TITLE)
            val artist = field(MediaMetadataRetriever.METADATA_KEY_ARTIST)
            val name = if (!title.isNullOrBlank() && !artist.isNullOrBlank()) null else optional {
                resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
            }
            val tags = LocalAudioTags.parse(name, title, artist,
                field(MediaMetadataRetriever.METADATA_KEY_ALBUM), field(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST),
                ms, field(MediaMetadataRetriever.METADATA_KEY_YEAR))
            val id = 820_000_000_000_000L + Math.floorMod(UUID.randomUUID().leastSignificantBits, 10_000_000_000_000L)
            val track = Track(id.toString(), tags.title, localArtists(tags.artist),
                album = tags.album.takeIf(String::isNotBlank)?.let { Card(Kind.ALBUM, "", it, tags.albumArtist) },
                duration = tags.duration, originalAvailable = false, alternate = true, year = tags.year)
            return Preview(track, bytes)
        } finally {
            r.release()
        }
    }

    fun preview(uri: Uri): Track = try {
        inspect(uri).track
    } catch (_: TooLarge) {
        throw MusicError("Нужен непустой аудиофайл до 300 МБ")
    }

    // Use only credits already present on the device. Avoid one network lookup
    // per file and avoid uploading private artist names, album tags or titles.
    private fun knownArtists(existing: List<Track>): LocalArtistIndex {
        val index = LocalArtistIndex()
        context.assets.open("catalog.tsv").bufferedReader().useLines { rows ->
            rows.forEach { row ->
                val fields = row.split('\t')
                if (fields.size >= 7) AlternateVersions.bundledEntry(fields).artists.forEach(index::note)
            }
        }
        included().forEach(index::include)
        store.files.downloaded().forEach(index::include)
        existing.forEach(index::include)
        return index
    }

    private fun checkUser(uid: String) {
        if (store.profile.value?.uid != uid) throw MusicError("Аккаунт сменился")
    }

    suspend fun add(track: Track, uri: Uri, uid: String = store.requireUser().uid, artist: Card? = null,
                    artwork: ByteArray? = null, lyrics: String? = null): Track {
        if (uri.scheme != "content") throw MusicError("Выберите аудиофайл на телефоне")
        check(PersonalSongs.imported(track.id))
        return updates.withLock {
            withContext(Dispatchers.IO) {
                checkUser(uid)
                val previous = read(uid).tracks
                if (previous.any { it.id == track.id }) throw MusicError("Эта запись уже добавлена")
                val enriched = knownArtists(previous).assign(track, artist)
                if (!lyrics.isNullOrBlank()) privateLyrics(lyrics)
                val size = context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize }
                    ?: throw MusicError("Не удалось открыть аудиофайл")
                if (!ImportLimits.canCopy(context.filesDir.usableSpace, size)) throw MusicError("Не хватает места для аудио")
                withContext(NonCancellable) {
                    checkUser(uid)
                    val cover = artwork?.let(store.overrides::storeImage)
                    val saved = if (cover == null) enriched else enriched.copy(cover = cover,
                        album = enriched.album?.copy(cover = cover))
                    try {
                        store.files.replace(saved, uri, uid)
                        if (!lyrics.isNullOrBlank()) {
                            store.savePrivateLyrics(saved, uid, store.files.lyricsRecording(uid, saved.id, false), lyrics)
                        }
                        checkUser(uid)
                        persist(uid, listOf(saved) + previous)
                        saved
                    } catch (error: Exception) {
                        MetadataOverrides.image(context, cover)?.delete()
                        store.deleteLyricDocument(saved, uid)
                        runCatching { store.files.removeReplacement(saved, uid) }
                        throw error
                    }
                }
            }
        }
    }

    /** Caller can update progress on its own dispatcher. Metadata probing and
     * validated, atomic audio copies are sequential I/O with bounded memory. */
    suspend fun importBatch(uris: List<Uri>, progress: ((Int, Int) -> Unit)? = null): PersonalImportReport {
        val uid = store.requireUser().uid
        val batch = uris.take(ImportLimits.batch)
        val caller = currentCoroutineContext().minusKey(kotlinx.coroutines.Job)
        return updates.withLock {
            withContext(Dispatchers.IO) {
                checkUser(uid)
                val previous = read(uid).tracks
                val credits = knownArtists(previous)
                val keys = (previous + included()).mapTo(hashSetOf()) { it.personalKey() }
                val ids = previous.mapTo(hashSetOf()) { it.id }
                val imported = mutableListOf<Track>()
                val seen = hashSetOf<Uri>()
                var duplicates = 0
                var failed = 0
                var excess = uris.size - batch.size
                var noSpace = 0
                var saved = 0
                fun checkpoint() {
                    if (saved == imported.size) return
                    persist(uid, imported + previous)
                    saved = imported.size
                }
                try {
                    for ((index, uri) in batch.withIndex()) {
                        currentCoroutineContext().ensureActive()
                        checkUser(uid)
                        if (!seen.add(uri)) duplicates++ else try {
                            val sample = inspect(uri)
                            val track = credits.assign(sample.track)
                            val key = track.personalKey()
                            when {
                                track.title.isBlank() -> failed++
                                key in keys -> duplicates++
                                track.id in ids -> failed++
                                !ImportLimits.canCopy(context.filesDir.usableSpace, sample.bytes) -> noSpace++
                                else -> {
                                    currentCoroutineContext().ensureActive()
                                    withContext(NonCancellable) {
                                        checkUser(uid)
                                        store.files.replace(track, uri)
                                        imported += track
                                        ids += track.id
                                        keys += key
                                    }
                                }
                            }
                        } catch (error: CancellationException) {
                            throw error
                        } catch (_: TooLarge) {
                            excess++
                        } catch (_: Exception) {
                            checkUser(uid)
                            failed++
                        }
                        if (imported.size - saved >= 16) checkpoint()
                        if (progress != null) withContext(caller) { progress(index + 1, batch.size) }
                    }
                } finally {
                    checkpoint()
                }
                PersonalImportReport(imported.size, duplicates, failed, excess, noSpace)
            }
        }
    }

    suspend fun mergeFromDesktop(uid:String, original:Track, title:String, artist: Card, artwork:ByteArray?, words:String?) =
        updates.withLock {
            withContext(Dispatchers.IO) {
                checkUser(uid)
                val previous = read(uid).tracks
                val old = previous.firstOrNull { it.id==original.id && PersonalSongs.imported(it.id) }
                    ?: throw MusicError("Песня изменена во время обмена")
                val candidate = old.withLeadArtist(artist).copy(title=title)
                val revised = knownArtists(previous).assign(candidate,artist.takeIf{it.id.isNotBlank()})
                    .copy(id=old.id)
                if (!words.isNullOrBlank()) {
                    privateLyrics(words)
                    store.savePrivateLyrics(old,uid,store.files.lyricsRecording(uid,old.id,false),words)
                }
                checkUser(uid)
                val cover = artwork?.let(store.overrides::storeImage) ?: old.cover
                val value = revised.copy(cover=cover,album=revised.album?.copy(cover=cover))
                val before = store.overrides.read(uid,"track",old.id)
                if (before.title.isNotBlank() || before.artist.isNotBlank() || (artwork!=null && before.cover.isNotBlank()))
                    store.overrides.write(uid,"track",old.id,before.copy(title="",artist="",cover=if(artwork!=null) "" else before.cover))
                persist(uid,previous.map { if(it.id==old.id) value else it })
                if(old.cover!=cover && previous.none { it.id!=old.id && it.cover==old.cover })
                    MetadataOverrides.image(context,old.cover)?.delete()
                Unit
            }
        }

    suspend fun remove(track: Track, uid: String) {
        val asset = PersonalSongs.asset(track.id)
        if (asset == null && !PersonalSongs.imported(track.id)) throw MusicError("Нет личной копии")
        updates.withLock {
            withContext(Dispatchers.IO + NonCancellable) {
                checkUser(uid)
                if (asset != null) {
                    if (!archive.remove(asset)) throw MusicError("Личная запись уже удалена")
                    PersonalSongs.track(track.id)?.cover?.let { covers = covers - it }
                    return@withContext
                }
                removeImport(track,uid)
            }
        }
        store.personalLibraryChanged()
    }

    private suspend fun removeImport(track: Track, uid: String) {
        val existing = read(uid).tracks
        val saved = existing.firstOrNull { it.id == track.id } ?: throw MusicError("Личная запись уже удалена")
        val keep = existing.filterNot { it.id == track.id }
        val cover = saved.cover
        store.files.removeReplacement(track, uid)
        store.deleteLyricDocument(track, uid)
        if (cover != null && keep.none { it.cover == cover }) MetadataOverrides.image(context, cover)?.delete()
        persist(uid, keep)
    }

    private fun persist(uid: String, tracks: List<Track>) {
        val raw = JSONArray(tracks.map(Track::stored)).toString()
        store.preferences.edit().putString(key(uid), raw).apply()
        latest = Snapshot(uid, raw, tracks)
    }

    fun bundledFile(id: String): File? = PersonalSongs.asset(id)?.let(archive::file)

    /** Cache only the small embedded images. Never pass private filesystem paths
     * to other apps, or send an audio file to an artwork service. */
    @Volatile private var covers: Map<String, File> = emptyMap()
    fun preservedCover(cover: String?): File? = cover?.let(covers::get)

    suspend fun prepareForUpdate(): Boolean = withContext(Dispatchers.IO) {
        updates.withLock { preserveRecordings() }
    }

    private fun preserveRecordings(): Boolean {
        val complete = archive.preserve()
        covers = included().mapNotNull { track ->
            val key = track.cover ?: return@mapNotNull null
            val file = bundledFile(track.id) ?: return@mapNotNull null
            val picture = optional { extractPicture(file) } ?: return@mapNotNull null
            key to picture
        }.toMap()
        return complete
    }

    private fun extractPicture(audio: File): File? {
        val cover = File(audio.parentFile, audio.nameWithoutExtension + ".jpg")
        if (cover.isFile && cover.length() > 0) return cover
        val reader = MediaMetadataRetriever()
        val image = try {
            reader.setDataSource(audio.absolutePath)
            reader.embeddedPicture?.takeIf { it.size in 1..256_000 } ?: return null
        } finally {
            reader.release()
        }
        val tmp = File.createTempFile("cover-", ".part", audio.parentFile)
        return try {
            tmp.writeBytes(image)
            if (tmp.renameTo(cover)) cover else null
        } finally {
            tmp.delete()
        }
    }
}
