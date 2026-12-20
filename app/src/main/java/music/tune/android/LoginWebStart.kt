package music.tune.android

// Only one pending cookie cleanup may open a sign-in page. A late callback
// from a timeout, retry or previous activity must never open the new page.
internal class LoginWebStart {
    private var pending: Any? = null
    val waiting get() = pending != null

    fun begin(): Any? = if (waiting) null else Any().also { pending = it }

    fun accept(attempt: Any): Boolean {
        if (pending !== attempt) return false
        cancel()
        return true
    }

    fun cancel() { pending = null }
}

internal inline fun webStep(block: () -> Unit): Boolean = try {
    block()
    true
} catch (error: RuntimeException) {
    if (error is java.util.concurrent.CancellationException) throw error
    false
} catch (_: LinkageError) {
    // Incompatible framework or a missing provider library on some head units.
    false
}
