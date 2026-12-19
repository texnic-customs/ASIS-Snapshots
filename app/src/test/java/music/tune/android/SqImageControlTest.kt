package music.tune.android

import org.junit.Assert.*
import org.junit.Test

class SqImageControlTest {
    @Test fun shiftSaturatesAtBothEnds() {
        assertEquals(-300, SqImageScale.shift(0))
        assertEquals(-100, SqImageScale.shift(200))
        assertEquals(0, SqImageScale.shift(300))
        assertEquals(100, SqImageScale.shift(400))
        assertEquals(300, SqImageScale.shift(600))
        assertEquals(-300, SqImageScale.shift(-40))
        assertEquals(300, SqImageScale.shift(640))
        for (p in 0..600) {
            val s = SqImageScale.shift(p)
            assertTrue(s in -300..300)
            assertEquals(p, SqImageScale.progress(s))
        }
        assertEquals(0, SqImageScale.progress(-301))
        assertEquals(600, SqImageScale.progress(301))
    }

    @Test fun wideProfilesKeepLegacyValuesAndRejectInconsistentData() {
        val mix = SqMix(lcShift = -300, rcShift = 222)
        val bank = SqBank(active = 1).save(SqProfile.initial(1).copy(mix = mix))
        val doc = org.json.JSONObject(bank.encode())
        val slot = doc.getJSONArray("slots").getJSONObject(1)
        assertEquals(bank, SqBank.parse(doc.toString()))
        assertEquals(-100, slot.getInt("lcShift"))
        assertEquals(100, slot.getInt("rcShift"))
        slot.put("lcShiftWide", -301)
        assertNull(SqBank.parse(doc.toString()))
        slot.put("lcShiftWide", 300)
        assertNull(SqBank.parse(doc.toString()))
        slot.remove("lcShiftWide")
        slot.remove("rcShiftWide")
        assertEquals(SqMix(lcShift = -100, rcShift = 100), SqBank.parse(doc.toString())?.selected?.mix)
    }

    @Test fun labelsDescribeBothSides() {
        assertEquals("Без сдвига", SqImageScale.label(0))
        assertEquals("Левее на 7%", SqImageScale.label(-7))
        assertEquals("Правее на 7%", SqImageScale.label(7))
        assertEquals("Левее на 100%", SqImageScale.label(-100))
        assertEquals("Правее на 100%", SqImageScale.label(100))
    }

    @Test fun sidesAreIndependentAndReset() {
        val left = SqImageScale.adjust(SqMix(), true, 34)
        assertEquals(34, left.lcShift)
        assertEquals(0, left.rcShift)
        val both = SqImageScale.adjust(left, false, -18)
        assertEquals(34, both.lcShift)
        assertEquals(-18, both.rcShift)
        val reset = SqImageScale.adjust(both, false, 0)
        assertEquals(34, reset.lcShift)
        assertEquals(0, reset.rcShift)
        assertTrue(reset.active)
        assertFalse(SqImageScale.adjust(reset, true, 0).active)
        val shifted = SqImageScale.adjust(SqMix(delay = -17, leftLevel = -10), false, -304)
        assertEquals(SqMix(delay = -17, leftLevel = -10, rcShift = -300), shifted)
    }

    @Test fun localBankDoesNotAliasOtherOutputsOrAccounts() {
        val key = SqRoute.local.key("driver")
        assertFalse(SqRoute.local.manual)
        assertNotEquals(key, SqRoute.local.key("guest"))
        assertNotEquals(key, SqRoute("speaker", "Это устройство").key("driver"))
        assertNotEquals(key, SqRoute.named(3, "Это устройство")?.key("driver"))
        assertNotEquals(key, SqRoute("wired:3", "USB").key("driver"))
    }

    @Test fun shiftSurvivesRestart() {
        val bank = SqBank(active = 2)
            .save(SqProfile.initial(2).copy(mix = SqImageScale.adjust(SqMix(), false, 61)))
        val restored = requireNotNull(SqBank.parse(bank.encode()))
        assertEquals(bank, restored)
        assertEquals(61, restored.selected.mix.rcShift)
        assertEquals(0, restored.selected.mix.lcShift)
        assertEquals("Правее на 61%", SqImageScale.label(restored.selected.mix.rcShift))
        val doc = org.json.JSONObject(bank.encode())
        doc.getJSONArray("slots").getJSONObject(2).put("rcShift", 101)
        assertNull(SqBank.parse(doc.toString()))
    }
}
