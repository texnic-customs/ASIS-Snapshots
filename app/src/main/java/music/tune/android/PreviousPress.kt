package music.tune.android

internal class PreviousPress {
    companion object { const val KEY = "restartOnPrevious" }
    private var first: Long? = null
    private var origin: String? = null
    fun reset() { first = null; origin = null }

    fun dispatch(enabled: Boolean, now: Long, controller: String?, hasPrevious: Boolean,
                 stopMix: () -> Unit, seekStart: () -> Unit, previous: () -> Unit) {
        stopMix()
        if (restart(enabled, now, controller) || !hasPrevious) seekStart() else previous()
    }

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
