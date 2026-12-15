package music.tune.android

import java.util.Locale
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject

private val publicNumber = Regex("[1-9][0-9]{0,9}")

internal fun Track.publicLink(): String? {
    if (uploaded || !id.matches(publicNumber) || AlternateVersions.isSyntheticTrackId(id)) return null
    val release = album?.id?.takeIf { it.matches(publicNumber) && !AlternateVersions.isSyntheticAlbumId(it) }
    return if (release == null) "https://music.yandex.ru/track/$id"
        else "https://music.yandex.ru/album/$release/track/$id"
}

// Only short, single-line metadata goes to the share sheet. A local recording can
// use its absolute filename as the title when its tags are missing.
internal fun plainMetadata(s: String, limit: Int = 90): String = s
    .replace(Regex("""(?i)(?:\w+://|[a-z]:[\\/]|(?:^|\s)[\\/](?=\S))[^\r\n]*"""), " ")
    .replace(Regex("""[\p{C}\s]+"""), " ").trim().take(limit).trimEnd()

internal fun Track.shareCaption(): String = listOf(artistText, title)
    .map { plainMetadata(it) }.filter { it.isNotBlank() }.joinToString(" · ")

internal fun artistMonogram(name: String): String = name.trim().split(Regex("\\s+"))
    .mapNotNull { it.firstOrNull(Char::isLetterOrDigit) }.take(2).joinToString("")
    .uppercase(Locale.ROOT).ifEmpty { "♪" }

internal fun reportTimestamp(ms: Long): String {
    val seconds = ms.coerceAtLeast(0) / 1000
    return String.format(Locale.ROOT, "%02d:%02d", seconds / 60, seconds % 60)
}

internal fun timestampMs(text: String): Long? {
    val m = Regex("""(\d{1,4}):([0-5]\d)""").matchEntire(text.trim()) ?: return null
    return (m.groupValues[1].toLong() * 60 + m.groupValues[2].toLong()) * 1000
}

internal data class TrackReport(
    val track: Track, val timeMs: Long, val problem: String, val comment: String
) {
    val link = track.publicLink()
    private val isLyrics = problem in textProblems
    val category = if (isLyrics) "Текст" else "Цензура"
    private val albumId = link?.substringAfter("/album/", "")?.substringBefore('/')?.ifBlank { null }
    val key = link?.let { "T" + track.id + "A" + (albumId ?: "0") }
    val title = "[$category] " + (key?.let { "[$it] " } ?: "") +
        track.shareCaption().replace('@', '＠').take(118)
    // Indented plain text keeps Markdown links, mentions and images inert in the issue.
    val body = buildString {
        appendLine("    Исполнитель: " + plainMetadata(track.artistText).ifBlank { "Не указан" })
        appendLine("    Трек: " + plainMetadata(track.title).ifBlank { "Без названия" })
        if (link != null) {
            appendLine("    ID трека: " + track.id)
            albumId?.let { appendLine("    ID альбома: " + it) }
        }
        appendLine("    Момент: " + reportTimestamp(timeMs))
        appendLine("    Проблема: " + problem)
        val note = plainMetadata(comment, 180)
        if (note.isNotBlank()) appendLine("    Комментарий: $note")
        if (link != null) append("\n$link")
    }.trimEnd()
    fun newIssueUrl() = "$ISSUES/new".toHttpUrl().newBuilder()
        .addQueryParameter("template", if (isLyrics) "lyrics.md" else "censorship.md")
        .addQueryParameter("title", title).addQueryParameter("body", body).build().toString()

    val searchQuery get() = key?.let { "repo:texnic-customs/ASIS is:issue is:open in:title $category $it" }
    fun matchingIssue(json: JSONObject): String? {
        val marker = key ?: return null
        val number = json.arr("items").objects().firstOrNull {
            it.optString("title").startsWith("[$category] [$marker]") && it.optString("state") == "open" &&
                !it.has("pull_request") && it.optInt("number") > 0
        }?.optInt("number") ?: return null
        return "$ISSUES/$number"
    }

    companion object {
        val textProblems = listOf("Нет синхронизации", "Текст отстаёт", "Текст спешит", "Неверный текст", "Нет текста")
        val problems = listOf("Заглушено слово", "Заменены слова", "Вырезан фрагмент") + textProblems
        const val ISSUES = "https://github.com/texnic-customs/ASIS/issues"
    }
}
