package music.tune.android

import org.junit.Assert.*
import org.junit.Test

class SqProfilesTest {
    @Test fun quickSceneRoundTripsBothControlsForTheCurrentSeatOnly() {
        val profile = SqProfile("Водитель", SqMix(leftLevel = -10, lcShift = 7, rcShift = -2),
            anchors = listOf(940, 530, 0, -470, -890))
        val before = SqBank(active = 1).save(profile)
        val moved = before.withBalance(-50).withSpeaker(1000 - profile.anchors[1])
        val after = SqBank.parse(moved.encode())!!
        assertEquals(1, after.active)
        assertEquals(profile.copy(mix = profile.mix.copy(balance = -50, delay = 530)), after.selected)
        assertEquals(before.slots[0], after.slots[0])
        assertEquals(before.slots[2], after.slots[2])
        val finer = after.withSpeaker(after.selected.mix.speaker + 1)
        assertEquals(529, finer.selected.mix.delay)
        assertEquals(finer, SqBank.parse(finer.encode()))
        assertEquals(-50, finer.withSpeaker(1000).selected.mix.balance)
        assertEquals(529, finer.withBalance(0).selected.mix.delay)
        assertEquals(before, finer.withSpeaker(1000).withBalance(0))
    }
    @Test fun migratedProfileKeepsOnlyStereoEdits() {
        val old = SqMix(SqPoint.LC, -3, true, leftLevel = -28, rightLevel = -9)
        val bank = SqBank.migrate(old, 3, true)
        val next = bank.selected.mix
        assertEquals(3,next.delay)
        assertEquals(997,next.speaker)
        assertEquals(-28,next.leftLevel)
        assertEquals(-9,next.rightLevel)
        assertNull(next.position)
        assertFalse(next.invertRight)
        assertEquals(SqBank(), SqBank.migrate(SqMix(SqPoint.C),null,true))
        assertEquals(bank,SqBank.parse(bank.encode()))
    }
    @Test fun draftsDoNotLeakOrReplaceAdjacentSlots() {
        var b=SqBank()
        val drafts=b.slots.toMutableList()
        val eq=SqEqualizer(List(10){it * .5f},.84f)
        for (i in 0..2) {
            drafts[i]=drafts[i].copy(name="Кресло $i",mix=SqMix(delay=15+i,leftLevel=-i,eq=eq))
            b=b.copy(active=i)
            assertNotEquals(drafts[i],SqBank.parse(b.encode())!!.selected)
            b=b.save(drafts[i])
        }
        assertEquals(drafts,SqBank.parse(b.encode())!!.slots)
        b=b.save(SqProfile.initial(2))
        assertEquals(drafts.take(2),b.slots.take(2))
        assertEquals(SqProfile.initial(2),b.selected)
        assertNull(SqBank.parse(b.encode().dropLast(3)))
    }
    @Test fun calibratedPointsCannotCrossTheCentre() {
        val driver=SqProfile.initial(1).copy(mix=SqMix(delay=3))
        assertEquals(3,driver.calibrate(1)!!.anchors[1])
        assertNull(driver.calibrate(2))
        assertNull(driver.calibrate(3))
        assertNull(driver.calibrate(0))
    }
    @Test fun rangesFollowSavedNeighboursAndProtectTheCentre() {
        val p = SqProfile.initial(0).copy(anchors = listOf(801, 406, 0, -297, -955))
        assertEquals(407..1000, p.anchorRange(0))
        assertEquals(1..800, p.anchorRange(1))
        assertNull(p.anchorRange(2))
        assertEquals(-954..-1, p.anchorRange(3))
        assertEquals(-1000..-298, p.anchorRange(4))
        for (i in p.anchors.indices) {
            for (delay in -1000..1000) {
                val d = p.copy(mix = SqMix(delay = delay))
                val saved = d.calibrate(i)
                assertEquals(p.anchorRange(i)?.contains(delay) == true, saved != null)
                if (saved != null) {
                    assertEquals(delay, saved.anchors[i])
                    assertEquals(p.anchors.filterIndexed { j, _ -> j != i }, saved.anchors.filterIndexed { j, _ -> j != i })
                }
            }
        }
    }
    @Test fun saveButtonChangesOnlySelectedPresetInThisProfile() {
        val bank = SqBank(active = 1)
        val d = bank.selected.copy(mix = bank.selected.mix.stageAt(501))
        val saved = SqBank.parse(bank.save(d.calibrate(1)!!).encode())!!
        assertEquals(499, saved.selected.mix.delay)
        assertEquals(listOf(1000, 499, 0, -500, -1000), saved.selected.anchors)
        assertEquals(bank.slots[0], saved.slots[0])
        assertEquals(bank.slots[2], saved.slots[2])
        val ordinary = saved.save(saved.selected.copy(mix = SqMix(delay = 65)))
        assertEquals(saved.selected.anchors, SqBank.parse(ordinary.encode())!!.selected.anchors)
    }
    @Test fun positionOnlyDelaysOneChannelAndNeverSums() {
        for(rate in listOf(44100,48000)) {
            val result=SqMix().stageAt(999)
            val pcm=SqMixer(rate,result)
            val x=floatArrayOf(1f,-1f)
            pcm.process(x)
            assertEquals(1f,x[0],0f)
            assertEquals(-(1f-rate/100000f),x[1],1e-6f)
            val y=floatArrayOf(0f,0f)
            pcm.process(y)
            assertEquals(0f,y[0],0f)
            assertEquals(-rate/100000f,y[1],1e-6f)
            repeat(20) {
                pcm.configure(SqMix().stageAt(it*100))
                pcm.configure(SqMix().stageAt(1000))
                repeat(rate/25+1) { pcm.process(floatArrayOf(.75f,-.75f)) }
                val sample=floatArrayOf(.75f,-.75f)
                pcm.process(sample)
                assertArrayEquals(floatArrayOf(.75f,-.75f),sample,0f)
                assertFalse(pcm.active)
            }
        }
    }
    @Test fun manualOverlapAdaptsToTempoAndFallsBackWithoutAnalysis() {
        assertEquals(750L,quickDjSpan(null,null))
        assertEquals(1000L,quickDjSpan(120f,121f))
        assertEquals(750L,quickDjSpan(120f,174f))
        assertEquals(1450L,quickDjSpan(60f,60f))
        assertEquals(600L,quickDjSpan(210f,210f))
    }
}
