package music.tune.android

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import java.math.BigInteger
import java.text.NumberFormat
import java.util.Locale

/** Derived from the phone updater's existing response. A 304 never replaces this in-memory snapshot. */
internal object ReleaseDownloads {
    private val cache = MutableStateFlow<String?>(null)
    private val current = cache.asStateFlow()
    private val stable = Regex("""v[0-9]{1,6}\.[0-9]{1,6}\.[0-9]{1,6}""")

    fun forRole(role: LocalRole?): StateFlow<String?>? =
        if (role == LocalRole.ADMIN) current else null

    fun record(releases: JSONArray) {
        // Unavailable counters must never prevent an update, even for a malformed response.
        cache.value = try { summary(releases) } catch (_: Exception) { null }
    }

    private enum class Platform(val label: String) {
        ANDROID("Android"), WINDOWS("Windows"), WATCH("Galaxy Watch"), LINUX("Linux")
    }

    private class Release(val version: String) {
        // An absent platform and a published file without a counter are different states.
        val counts = mutableMapOf<Platform, Long?>()
        val linuxFiles = mutableMapOf<String, Long?>()
        fun published(platform: Platform) =
            if (platform == Platform.LINUX) linuxFiles.isNotEmpty() else platform in counts
        fun counters(platform: Platform): List<Long?> =
            if (platform == Platform.LINUX) linuxFiles.values.toList() else listOf(counts[platform])
    }

    private fun summary(feed: JSONArray): String? {
        val versions = sortedMapOf<Long, Release>(reverseOrder())
        for (i in 0 until feed.length()) {
            val release = feed.optJSONObject(i) ?: continue
            if (release.opt("draft") != false || release.opt("prerelease") != false) continue
            val tag = release.opt("tag_name") as? String ?: continue
            if (!stable.matches(tag)) continue
            val version = tag.drop(1)
            // Each component fits six digits, so v2.0.10 sorts after v2.0.9.
            val order = version.split('.').fold(0L) { key, part -> key * 1_000_000 + part.toLong() }
            val row = versions.getOrPut(order) { Release(version) }
            val counts = row.counts
            val assets = release.optJSONArray("assets") ?: continue
            val names = mapOf(
                "ASIS-$version.apk" to Platform.ANDROID,
                "ASIS-$version-Windows-x64.exe" to Platform.WINDOWS,
                "ASIS-Watch-$version.apk" to Platform.WATCH
            )
            val linux = listOf("x64","arm64").flatMap { arch ->
                listOf("deb","rpm","AppImage","tar.gz").map { suffix -> "ASIS-$version-Linux-$arch.$suffix" }
            }
            val files=mutableMapOf<String,Long?>()
            for (j in 0 until assets.length()) {
                val file = assets.optJSONObject(j) ?: continue
                if (file.opt("state") != "uploaded") continue
                val name=file.opt("name") as? String ?: continue
                if(name !in linux && name !in names) continue
                if(files[name]!=null)continue
                files[name] = when (val value = file.opt("download_count")) {
                    is Int -> value.toLong()
                    is Long -> value
                    else -> null
                }?.takeIf { it >= 0 }
            }
            for ((name,count) in files) {
                val platform=names[name]
                if(platform!=null&&counts[platform]==null)counts[platform]=count
            }
            for ((name,count) in files) if (name in linux) {
                val artifact=name.substringAfter("-Linux-")
                if (row.linuxFiles[artifact] == null) row.linuxFiles[artifact] = count
            }
        }
        val releases = versions.values.take(20)
        val format = NumberFormat.getIntegerInstance(Locale.forLanguageTag("ru"))
        fun total(values: List<Long?>): String {
            val available = values.filterNotNull()
            if (available.isEmpty()) return "нет данных"
            val sum = available.fold(BigInteger.ZERO) { n, count -> n + count.toBigInteger() }
            return (if (available.size < values.size) "не менее " else "") + format.format(sum)
        }
        val all = releases.flatMap { it.counts.values + it.linuxFiles.values }
        if (all.none { it != null }) return null
        return buildString {
            append("Всего · ").append(total(all))
            for (platform in Platform.entries) {
                val rows = releases.filter { it.published(platform) }
                if(platform==Platform.LINUX && rows.isEmpty()) continue
                if (platform == Platform.LINUX) {
                    for (artifact in rows.flatMap { it.linuxFiles.keys }.distinct().sorted()) {
                        val values = rows.filter { artifact in it.linuxFiles }.map { it.linuxFiles[artifact] }
                        append("\nLinux · ").append(artifact.substringBefore('.')).append(" · ")
                            .append(artifact.substringAfter('.')).append(" · ").append(total(values))
                    }
                }
                append("\n").append(platform.label).append(" · ")
                append(total(rows.flatMap { it.counters(platform) }))
                val latest = rows.firstOrNull() ?: continue
                append("  /  ").append(latest.version).append(" · ")
                append(total(latest.counters(platform)))
            }
        }
    }
}
