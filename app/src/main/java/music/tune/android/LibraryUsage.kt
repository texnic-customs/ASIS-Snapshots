package music.tune.android

import org.json.JSONObject
import java.util.Locale

/** Reuse authorized history. Missing counters on older servers are not zeroes. */
internal fun libraryUsage(stats: JSONObject): String = buildString {
    fun JSONObject.count(field: String) = (opt(field) as? Number)?.toLong()?.takeIf { it >= 0 }
    fun bytes(n: Long) = when {
        n < 1_024L -> "$n Б"
        n < 1_048_576L -> String.format(Locale.ROOT,"%.1f КиБ",n / 1_024.0)
        else -> String.format(Locale.ROOT,"%.1f МиБ",n / 1_048_576.0)
    }
    val size = stats.count("indexBytes")
    val shards = stats.count("shards")
    val versions = stats.count("versions")
    val mirrored = stats.count("mirrored")
    appendLine("Записей ${stats.optInt("tracks")} · текстов ${stats.optInt("texts")} · с метками ${stats.optInt("timed")}")
    if (size != null && shards != null) appendLine("Индекс ${bytes(size)} · дополнительных частей $shards")
    if (versions != null && mirrored != null) {
        append("Одобрено редакций $versions · с копией на GitHub $mirrored")
        stats.count("textBytes")?.let { append(" · тексты ${bytes(it)}") }
        appendLine()
    }
    val parts = stats.optJSONArray("parts") ?: return@buildString
    for (i in 0 until parts.length()) {
        val p = parts.optJSONObject(i) ?: continue
        val part = p.count("part") ?: continue
        val count = p.count("count") ?: continue
        val free = p.count("free") ?: continue
        append("audio-$part · $count из 1000 · свободно $free")
        p.count("bytes")?.let { append(" · ${bytes(it)}") }
        appendLine()
        val pairs = p.count("pairs")
        if (pairs != null && pairs <= free / 2) {
            append("Резерв пар «трек + обложка» $pairs")
            if (free > pairs * 2) append(" · отдельных мест ${free - pairs * 2}")
            appendLine()
        }
        val audio = p.count("audio")
        val covers = p.count("covers")
        if (audio != null && covers != null) appendLine("Звук ${bytes(audio)} · обложки ${bytes(covers)}")
        p.count("older")?.let { appendLine("Вложений вне текущей версии $it") }
    }
}
