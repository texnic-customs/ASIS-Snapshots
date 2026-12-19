package music.tune.android

internal class PreviousPress {
    companion object { const val KEY = "restartOnPrevious" }
    private var first: Long? = null
    private var origin: String? = null
    fun reset() { first = null; origin = null }

    fun restart(enabled: Boolean, now: Long, controller: String?): Boolean {
        val prior = first
        if (!enabled || (prior != null && controller == origin && now - prior in 0L..600L)) {
            reset()
            return false
        }
        first = now
        origin = controller
        return true
    }
}
