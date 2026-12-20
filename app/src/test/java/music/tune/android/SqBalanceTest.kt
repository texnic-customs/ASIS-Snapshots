package music.tune.android

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs

class SqBalanceTest {
    @Test fun savedIndependentlyAndResetWithoutTouchingOtherEdits() {
        val mix = SqMix(delay = -35, leftLevel = -10, rightLevel = -30, lcShift = 61,
            rcShift = -7, eq = SqEqualizer(List(10) { 2f }))
        val bank = SqBank(active = 1).save(SqProfile("Авто", mix))
        val next = bank.withBalance(-37)
        assertEquals(mix.copy(balance = -37), next.selected.mix)
        assertEquals(next, SqBank.parse(next.encode()))
        assertEquals(bank, next.withBalance(0))
        assertEquals(0, next.copy(active = 2).selected.mix.balance)
        assertEquals(-37, next.copy(active = 2).withBalance(50).copy(active = 1).selected.mix.balance)
        val old = JSONObject(next.encode())
        val record = old.getJSONArray("slots").getJSONObject(1)
        record.remove("balance")
        assertEquals(bank, SqBank.parse(old.toString()))
        for (invalid in listOf(-101, 101, 0.1, "1")) {
            record.put("balance", invalid)
            assertNull(SqBank.parse(old.toString()))
        }
    }

    @Test fun impulseStaysStereoAndArrivesWithoutDelay() {
        val mixer = SqMixer(48000)
        val zero = floatArrayOf(0f, 0f)
        for (balance in listOf(-100, -50, 0, 50, 100, 0)) {
            val mix = SqMix(balance = balance)
            mixer.configure(mix)
            repeat(1920) { mixer.process(zero) }
            val ratio = SqPoint.LC.right / SqPoint.LC.left
            val weak = when (abs(balance)) { 100 -> 0f; 50 -> ratio; else -> 1f }
            val impulse = floatArrayOf(1f, -1f)
            mixer.process(impulse)
            assertEquals(if (balance > 0) weak else 1f, impulse[0], 1e-6f)
            assertEquals(if (balance < 0) -weak else -1f, impulse[1], 1e-6f)
            mixer.process(zero)
            assertArrayEquals(floatArrayOf(0f, 0f), zero, 0f)
        }
        assertFalse(mixer.active)
    }

    @Test fun intermediateStepsAreSymmetricAndNeverBoost() {
        var previous = 1f
        for (step in 0..100) {
            val left = SqMix(balance = -step)
            val right = SqMix(balance = step)
            assertEquals(1f, left.directL, 0f)
            assertEquals(1f, right.directR, 0f)
            assertEquals(left.directR, right.directL, 0f)
            assertTrue(left.directR in 0f..previous)
            previous = left.directR
        }
        val mixer = SqMixer(48000)
        var last = floatArrayOf(1f, 1f)
        for (balance in listOf(-100, 100, -50, 0)) {
            mixer.configure(SqMix(balance = balance))
            repeat(if (balance != 0) 432 else 1920) {
                val frame = floatArrayOf(1f, 1f)
                mixer.process(frame)
                for (i in 0..1) assertTrue(abs(frame[i] - last[i]) < .001f)
                last = frame
            }
        }
        assertArrayEquals(floatArrayOf(1f, 1f), last, 0f)
    }
}
