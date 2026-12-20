package music.tune.android

import org.json.JSONArray
import org.json.JSONObject

internal object SqImageScale {
    const val LEGACY = 100
    const val CENTER = 300
    fun shift(progress: Int) = progress.coerceIn(0, CENTER * 2) - CENTER
    fun progress(shift: Int) = shift.coerceIn(-CENTER, CENTER) + CENTER
    fun label(shift: Int) = when {
        shift < 0 -> "Левее на ${-shift}%"
        shift > 0 -> "Правее на $shift%"
        else -> "Без сдвига"
    }

    fun adjust(mix: SqMix, left: Boolean, shift: Int): SqMix {
        val value = shift.coerceIn(-CENTER, CENTER)
        return if (left) mix.copy(lcShift = value) else mix.copy(rcShift = value)
    }
}

/** All delays are signed hundredths of a millisecond, positive delays the right side. */
internal data class SqEqualizer(val gains: List<Float> = emptyList(), val preamp: Float = 1f) {
    val active get() = preamp != 1f || gains.any { it != 0f }
    init {
        require((gains.isEmpty() || gains.size == 10) && gains.all { it in -12f..12f })
        require(preamp in .5f..1.5f)
    }
}

internal data class SqProfile(
    val name: String,
    val mix: SqMix = SqMix(),
    val enabled: Boolean = true,
    val anchors: List<Int> = listOf(1000, 500, 0, -500, -1000)
) {
    init {
        require(name.isNotBlank() && name.length <= 24 && mix.delay in -1000..1000)
        require(anchors.size == 5 && anchors[2] == 0 && anchors.first() <= 1000 && anchors.last() >= -1000)
        require(anchors.zipWithNext().all { (a, b) -> a > b })
        require(mix.position == null && !mix.invertRight)
    }
    fun anchorRange(i: Int): IntRange? {
        if (i !in anchors.indices || i == 2) return null
        val lower = if (i == anchors.lastIndex) -1000 else anchors[i + 1] + 1
        val upper = if (i == 0) 1000 else anchors[i - 1] - 1
        return lower..upper
    }
    fun calibrate(i: Int): SqProfile? {
        val range = anchorRange(i) ?: return null
        if (mix.delay !in range) return null
        return copy(anchors = anchors.mapIndexed { j, d -> if (i == j) mix.delay else d })
    }
    fun encode(): JSONObject {
        val out = JSONObject().put("name", name).put("delay", mix.delay).put("left", mix.leftLevel)
            .put("balance", mix.balance)
            .put("right", mix.rightLevel).put("enabled", enabled).put("anchors", JSONArray(anchors))
        // Preserve the closest readable position if the app rolls back to 2.4.1.
        fun putShift(key: String, shift: Int) {
            val base = shift.coerceIn(-SqImageScale.LEGACY, SqImageScale.LEGACY)
            out.put(key, base)
            if (base != shift) out.put(key + "Wide", shift)
        }
        putShift("lcShift", mix.lcShift)
        putShift("rcShift", mix.rcShift)
        mix.eq?.let { eq ->
            out.put("eq", JSONObject().put("enabled", eq.gains.isNotEmpty())
                .put("preamp", eq.preamp.toDouble()).put("gains", JSONArray(eq.gains.ifEmpty { List(10) { 0f } })))
        }
        return out
    }
    companion object {
        fun initial(index: Int) = SqProfile(listOf("Вся сцена", "Водитель", "Пассажир")[index])
        fun parse(v: JSONObject): SqProfile {
            val eq = v.optJSONObject("eq")?.let { e -> if (!e.getBoolean("enabled")) SqEqualizer()
                else SqEqualizer(List(10) { e.getJSONArray("gains").getDouble(it).toFloat() }, e.getDouble("preamp").toFloat()) }
            val steering = v.has("lcShift") || v.has("rcShift") || v.has("lcShiftWide") || v.has("rcShiftWide")
            fun shift(key: String): Int {
                if (!steering) return 0
                val base = v.get(key) as Int
                val limit = SqImageScale.LEGACY
                require(base in -limit..limit)
                if (!v.has(key + "Wide")) return base
                val wide = v.get(key + "Wide") as Int
                require(wide != base && wide.coerceIn(-limit, limit) == base)
                return wide
            }
            return SqProfile(v.getString("name"), SqMix(delay = v.getInt("delay"), leftLevel = v.getInt("left"),
                balance = if (v.has("balance")) v.get("balance") as Int else 0,
                rightLevel = v.getInt("right"), eq = eq, lcShift = shift("lcShift"), rcShift = shift("rcShift")), v.getBoolean("enabled"), List(5) { v.getJSONArray("anchors").getInt(it) })
        }
    }
}

internal data class SqBank(
    val active: Int = 0,
    val slots: List<SqProfile> = List(3) { SqProfile.initial(it) }
) {
    init { require(active in 0..2 && slots.size == 3) }
    val selected get() = slots[active]
    fun withBalance(percent: Int) = save(selected.copy(mix = selected.mix.copy(balance = percent)))
    fun withSpeaker(position: Int) = save(selected.copy(mix = selected.mix.stageAt(position)))
    fun save(p: SqProfile) = copy(slots = slots.mapIndexed { i, old -> if (i == active) p else old })
    fun encode() = JSONObject().put("version", 3).put("active", active)
        .put("slots", JSONArray(slots.map { it.encode() })).toString()
    companion object {
        fun parse(text: String): SqBank? = runCatching {
            val doc = JSONObject(text)
            require(doc.getInt("version") == 3)
            SqBank(doc.getInt("active"), List(3) { SqProfile.parse(doc.getJSONArray("slots").getJSONObject(it)) })
        }.getOrNull()
        fun migrate(scene: SqMix?, delay: Int?, enabled: Boolean): SqBank {
            val old = scene ?: SqMix()
            val mix = SqMix(delay = delay ?: old.delay, leftLevel = old.leftLevel, rightLevel = old.rightLevel)
            return SqBank().save(SqProfile.initial(0).copy(mix = mix, enabled = enabled))
        }
    }
}
