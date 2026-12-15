package music.tune.android

import java.io.File

/** Audio identity stays on the device. Provider URLs and local paths never enter the lyrics cache. */
internal data class LyricsRecording(
    val edition: AudioEdition,
    val key: String,
    val durationMs: Long = 0,
    val local: File? = null,
) {
    fun embedded(): LyricsText? = local?.let { optional { it.inputStream().buffered().use(::embeddedLyrics) } }

    fun lookupDuration(playerMs: Long, catalogMs: Long): Long = when {
        playerMs > 0 -> playerMs
        durationMs > 0 -> durationMs
        edition == AudioEdition.ORIGINAL -> catalogMs
        else -> 0L // A replacement may have a different intro and runtime.
    }

    // The Yandex ID points at their edition, even for an unrelated local replacement.
    fun fromYandex(text: LyricsText, playerMs: Long, catalogMs: Long): LyricsText =
        if (edition == AudioEdition.ORIGINAL && !lyricsDurationChanged(playerMs, catalogMs)) text
        else text.withoutTiming()

    companion object {
        val original = LyricsRecording(AudioEdition.ORIGINAL, "original")

        fun alternate(url: String?, revision: String?, duration: Long) =
            LyricsRecording(AudioEdition.ALTERNATE,
                "alternate-" + digest(url.orEmpty() + "|" + revision.orEmpty()), duration)

        fun fromFile(file: File) = LyricsRecording(AudioEdition.LOCAL,
            "local-" + digest(listOf(file.name, file.length(), file.lastModified()).joinToString("|")), local = file)
    }
}
