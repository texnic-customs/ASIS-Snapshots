package music.tune.android

import android.content.Context

// The watch module shares phone UI sources but never ships or loads the native decoder.
@Suppress("UNUSED_PARAMETER")
internal object PhoneWordSync {
    fun label(plan: RhythmLyrics) = ""
    fun installed(context: Context, plan: RhythmLyrics) = false
    suspend fun fetch(context: Context, plan: RhythmLyrics, progress: (Int) -> Unit) = Unit
    suspend fun follow(context: Context, plan: RhythmLyrics, expected: () -> Int,
                       preview: (Int,Long) -> Unit = { _, _ -> },
                       file: java.io.File? = null,
                       apply: (Int,Long) -> Unit) = Unit
}
