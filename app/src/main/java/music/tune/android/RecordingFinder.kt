package music.tune.android

import android.widget.LinearLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs

// Only this migrated built-in track has a corresponding public identifier.
internal fun Track.publicEdition() = if (id == PersonalSongs.NOW) copy(id = PersonalSongs.SHARED_NOW) else this

/** Match editions, not covers or remixes. No automatic substitution based on a name. */
internal object RecordingFinder {
    fun query(track: Track): String? {
        val lead = track.artists.firstOrNull()?.title?.trim().orEmpty()
        if (lead.isEmpty() || track.title.isBlank() || track.isPodcastEpisode) return null
        return "$lead ${track.title.trim()}"
    }

    fun canAskYandex(track: Track): Boolean {
        val text = query(track) ?: return false
        return !track.uploaded && !PersonalSongs.personalId(track.id) && !SearchAliases.privateQuery(text)
    }

    // An unavailable public song is a valid target. Imported files and user uploads
    // must never turn into public library entries just because the listener is an admin.
    fun sharedTarget(track: Track, role: LocalRole?): Boolean {
        if (role != LocalRole.ADMIN || track.isPodcastEpisode || track.uploaded ||
            track.duration <= 0 || PersonalSongs.personalId(track.id)) return false
        val albumId = track.album?.id.orEmpty()
        return track.id.matches(Regex("[1-9][0-9]{0,9}")) &&
            (albumId.isBlank() || albumId == "0" || albumId.matches(Regex("[1-9][0-9]{0,8}"))) &&
            track.artists.none { PersonalSongs.privateArtist(it.id) }
    }

    fun matches(original: Track, candidates: List<Track>, playable: (Track) -> Boolean): List<Track> {
        if (query(original) == null) return emptyList()
        val title = creditKey(original.title)
        val lead = original.artists.first()
        val artist = creditKey(lead.title)
        return candidates.asSequence().filter { item ->
            val first = item.artists.firstOrNull() ?: return@filter false
            item.id != original.id && !item.isPodcastEpisode && creditKey(item.title) == title &&
                ((lead.id.isNotBlank() && first.id == lead.id) || creditKey(first.title) == artist) &&
                playable(item)
        }.distinctBy { it.id }.sortedWith(compareBy<Track> { it.explicit != original.explicit }
            .thenBy { if (original.duration > 0 && it.duration > 0) abs(original.duration - it.duration) else Long.MAX_VALUE })
            .take(6).toList()
    }
}

internal fun MainActivity.findRecording(
    original: Track, attachFile: () -> Unit, play: (Track) -> Unit,
) {
    val uid = store.profile.value?.uid ?: return
    val dark = TuneUi(this)
    val content = dark.column().apply { setPadding(dark.dp(20), dark.dp(14), dark.dp(20), dark.dp(20)) }
    val dialog = bottomSheet(content, dark = true)
    val results = dark.column()
    val query = RecordingFinder.query(original)
    val remote = !store.offline && RecordingFinder.canAskYandex(original)
    val message = dark.text("Проверяем медиатеку…", 14, dark.palette.muted)
    fun active() = dialog.isShowing && uid == store.profile.value?.uid && !isFinishing && !isDestroyed
    content.addView(dark.row().apply {
        addView(dark.text("Другие записи", 23, bold = true), dark.weight())
        addView(dark.icon(Symbol.CLOSE, "Закрыть") { dialog.dismiss() })
    })
    content.addView(dark.text(listOf(original.artistText, original.title).filter(String::isNotBlank).joinToString(" · "), 16, bold = true))
    content.addView(dark.space(10))
    content.addView(message)
    content.addView(results)
    content.addView(dark.space(16))
    val find = dark.button("Найти в Яндекс Музыке", primary = true) {}
    if (remote) {
        content.addView(find, dark.full())
        content.addView(dark.space(8))
    }
    val shared = ModerationAccess.enabled && RecordingFinder.sharedTarget(original, store.localRole())
    if (shared) {
        content.addView(dark.button("Заменить трек", primary = true) {
            if (!active()) return@button
            if (store.offline) {
                message.text = "Для публикации в ASIS подключитесь к сети и выключите офлайн-режим."
                return@button
            }
            if (!RecordingFinder.sharedTarget(original, store.localRole())) {
                message.text = "Войдите в админку и откройте трек заново."
                return@button
            }
            dialog.dismiss()
            showLibraryEditor(original, pickAudio = true)
        }, dark.full())
        content.addView(dark.space(6))
        content.addView(dark.text("После подтверждения любой человек сможет скачать файл с GitHub.", 14, dark.palette.muted))
        content.addView(dark.space(8))
    }
    content.addView(dark.button(if (shared) "Только на этом устройстве" else "Привязать свой аудиофайл", primary = !remote && !shared) {
        if (active()) { dialog.dismiss(); attachFile() }
    }, dark.full())
    dialog.window?.setWindowAnimations(R.style.TuneSheetAnimation)
    dialog.show()
    dialog.window?.setLayout(-1, -2)

    var pending: kotlinx.coroutines.Job? = null
    dialog.setOnDismissListener { pending?.cancel() }
    fun lookup(online: Boolean) {
        pending?.cancel()
        find.isEnabled = !online
        message.text = if (online) "Ищем другие издания…" else "Проверяем медиатеку…"
        pending = action(onError = {
            if (active()) {
                find.isEnabled = true
                message.text = "Не удалось завершить поиск. Можно выбрать файл на телефоне."
            }
        }) {
            val choices = withContext(Dispatchers.IO) {
                if (query == null || uid != store.profile.value?.uid) return@withContext emptyList()
                val local = store.personal.all() + store.files.downloaded()
                val onDevice = local.mapTo(hashSetOf()) { it.id }
                val others = if (online) store.searchPage(query, "track", 0).tracks
                    else store.cachedSearch(query, "track")?.tracks.orEmpty()
                RecordingFinder.matches(original, local + others) {
                    if (store.offline) it.id in onDevice || store.files.hasReplacement(it)
                    else store.canPlay(it)
                }
            }
            if (!active()) return@action
            find.isEnabled = true
            results.removeAllViews()
            message.text = when {
                choices.isNotEmpty() -> "Выберите, что включить. Плейлист останется без изменений."
                !online && remote -> "На устройстве совпадений нет. Можно проверить другие издания в Яндекс Музыке."
                shared -> "Другого издания нет. Выберите запись для этого трека."
                else -> "Других доступных записей не найдено. Можно привязать файл на телефоне."
            }
            for (recording in choices) {
                val detail = listOfNotNull(
                    if (PersonalSongs.personalId(recording.id)) "На телефоне" else recording.album?.title,
                    recording.duration.takeIf { it > 0 }?.let(::timeLabel),
                    "Explicit".takeIf { recording.explicit }
                ).joinToString(" · ")
                results.addView(dark.row().apply {
                    minimumHeight = dark.dp(68)
                    background = dark.touch()
                    addView(dark.art(recording.cover, 160, corner = 7), LinearLayout.LayoutParams(dark.dp(46), dark.dp(46)))
                    addView(dark.column().apply {
                        setPadding(dark.dp(12), 0, dark.dp(6), 0)
                        addView(dark.line(recording.title, 16, bold = true))
                        addView(dark.line(detail.ifBlank { recording.artistText }, 13, dark.palette.muted))
                    }, dark.weight())
                    setOnClickListener {
                        if (active()) { dialog.dismiss(); play(recording) }
                    }
                    addView(dark.icon(Symbol.PLAY, "Включить запись", dark.palette.accentText) { performClick() })
                }, dark.full())
            }
        }
    }
    find.setOnClickListener { if (active() && remote) lookup(true) }
    lookup(false)
}
