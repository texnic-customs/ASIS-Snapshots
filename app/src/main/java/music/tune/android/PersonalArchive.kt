package music.tune.android

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/** Only these exact recordings from the owner's previous builds can be migrated.
 * They are independent of manual, per-account replacements in MusicFiles. */
internal data class LegacyRecording(val bytes: Long, val sha256: String)

internal val legacyRecordings = mapOf(
    "now.mp3" to LegacyRecording(3_980_422, "016847e0cf9d426f0f2b0bafadf482af04610c6799d54134df75830ee46b3ac8"),
    "london.mp3" to LegacyRecording(7_263_670, "124365abc82ac7b64058436836112ff5901c027c11ef5020f5674d54f3619b55"),
    "circus.mp3" to LegacyRecording(7_655_348, "59fccdf9f01158108c35b3542546094248a7d600b484a7d2425ff2c77cf94f6d")
)

/** Durable copies never use the app version in their filename. Read older caches
 * without deleting them, even if a copy is interrupted or storage is full. */
internal class PersonalArchive(
    private val directory: File,
    previous: File,
    private val packaged: Set<String>,
    private val recordings: Map<String, LegacyRecording> = legacyRecordings,
    private val open: (String) -> InputStream
) {
    private val legacy = previous.listFiles().orEmpty().filter {
        (it.name.substringBefore('-').toIntOrNull() ?: 0) in 1..112 && it.isFile
    }.sortedByDescending { it.name.substringBefore('-').toInt() }
    // A snapshot keeps view binding cheap. Verification and copying are IO work.
    @Volatile private var names = recordings.keys.filterTo(mutableSetOf()) { name ->
        !removed(name).isFile && (name in packaged || validLength(name, File(directory, name)) || candidates(name).any())
    }.toSet()
    private val verified = mutableSetOf<String>()

    private fun validLength(name: String, file: File) =
        file.isFile && file.length() == recordings.getValue(name).bytes

    private fun candidates(name: String) = legacy.asSequence().filter {
        it.name.substringAfter('-') == name && validLength(name, it)
    }

    fun available(name: String) = name in names

    private fun removed(name: String) = File(directory, ".$name.removed")

    /** Only the three known, device-wide migrations live here. Neither Downloads nor
     * per-account files are owned by this archive. Never erase an unrecognized file. */
    @Synchronized fun remove(name: String): Boolean {
        val info = recordings[name] ?: return false
        if (!available(name)) return false
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Не удалось открыть хранилище записей")
        val audio = File(directory,name)
        val copies = candidates(name).toList() + audio
        val matching = copies.filter { it.isFile && validLength(name,it) &&
            it.inputStream().use { input -> verifiedCopy(input, info) } }
        for (f in matching) {
            if (!f.delete() && f.exists()) throw IOException("Не удалось удалить копию из ASIS")
        }
        // Keep a small marker across updates, including builds that still contain the asset.
        val marker = removed(name)
        if (!marker.createNewFile() && !marker.isFile) throw IOException("Не удалось сохранить удаление")
        verified -= name
        names = names - name
        File(directory, audio.nameWithoutExtension + ".jpg").delete()
        return true
    }

    private fun verifiedCopy(input: InputStream, info: LegacyRecording, out: java.io.OutputStream? = null): Boolean {
        val hash = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        var size = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (read == 0 || size + read > info.bytes) return false
            size += read
            hash.update(buffer, 0, read)
            out?.write(buffer, 0, read)
        }
        return size == info.bytes && hash.digest().joinToString("") { "%02x".format(it) } == info.sha256
    }

    private fun copy(input: InputStream, destination: File, info: LegacyRecording): Boolean {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Не удалось создать каталог записей")
        val scratch = File.createTempFile("personal-", ".part", directory)
        try {
            scratch.outputStream().use { out ->
                if (!verifiedCopy(input, info, out)) return false
                out.fd.sync()
            }
            Files.move(scratch.toPath(), destination.toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            return true
        } finally {
            scratch.delete()
        }
    }

    @Synchronized fun file(name: String): File? {
        val info = recordings[name] ?: return null
        if (!available(name)) return null
        val target = File(directory, name)
        try {
            if (validLength(name, target) && (name in verified ||
                    target.inputStream().use { verifiedCopy(it, info) })) {
                verified += name
                return target
            }
            verified -= name
            if (name in packaged && open(name).use { copy(it, target, info) }) {
                verified += name
                return target
            }
            for (source in candidates(name)) {
                if (source.inputStream().use { copy(it, target, info) }) {
                    verified += name
                    return target
                }
            }
            // Never make an unavailable recording mask a playable public ID.
            if (name !in packaged) names = names - name
        } catch (_: IOException) {
            // Leave it eligible for another attempt after freeing disk space.
        }
        return null
    }

    /** Do not offer an in-app installation while an owner's asset would be lost. */
    fun preserve(): Boolean {
        var complete = true
        for (name in recordings.keys) {
            if (available(name) && file(name) == null && available(name)) complete = false
        }
        return complete
    }
}
