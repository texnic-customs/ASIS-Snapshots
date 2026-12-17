package music.tune.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackScaleTest {
    @Test fun batterySaverKeepsTheProgressEffectAtALowerCadence() {
        val normal = progressFrameDelay(true, true, saving = false, animatorsEnabled = true)
        assertTrue(normal > 0)
        for (animators in listOf(true, false)) {
            assertTrue(progressFrameDelay(true, true, saving = true, animatorsEnabled = animators) > normal)
        }
    }

    @Test fun explicitMotionOptOutAndStoppedViewsAlwaysWin() {
        for (saving in listOf(true, false)) {
            for (animators in listOf(true, false)) {
                assertEquals(0L, progressFrameDelay(false, true, saving, animators))
                assertEquals(0L, progressFrameDelay(true, false, saving, animators))
            }
        }
        assertEquals(0L, progressFrameDelay(true, true, saving = false, animatorsEnabled = false))
    }

    @Test fun oldPreferencesRemainValidAndCometIsTheFallback() {
        assertEquals(TrackScale.RIBBON, TrackScale.from(null))
        assertEquals(TrackScale.RIBBON, TrackScale.from("unknown"))
        assertEquals(TrackScale.COMET, TrackScale.from("comet"))
        assertEquals(TrackScale.EQUALIZER, TrackScale.from("played"))
        assertFalse(TrackScale.from("classic").animated)
        assertEquals(TrackScale.entries.size, trackScaleOptions.map { it.first }.distinct().size)
        trackScaleOptions.forEach { (id, name) ->
            assertEquals(id, TrackScale.from(id).id)
            assertEquals(name, TrackScale.from(id).title)
        }
    }

    @Test fun decorationFadesBeforeTheThumbAndNeverExtendsPastThePlayedSide() {
        for (distance in listOf(0f, .5f, 4f, 32f, 318f, 1200f)) {
            assertEquals(0f, scaleEnvelope(0f, distance, 14f), 0f)
            assertEquals(0f, scaleEnvelope(distance, distance, 14f), 0f)
            assertEquals(0f, scaleEnvelope(distance + 1f, distance, 14f), 0f)
            for (step in 0..100) {
                val x = distance * step / 100f
                val amount = scaleEnvelope(x, distance, 14f)
                assertTrue(amount in 0f..1f)
                assertEquals(amount, scaleEnvelope(distance - x, distance, 14f), .0001f)
            }
        }
        assertEquals(1f, scaleEnvelope(80f, 200f, 14f), 0f)
    }

    @Test fun soundSheetAndSettingsUseTheSameQualityCodesInTheSameOrder() {
        assertEquals(listOf("lossless", "nq", "lq"), soundQualityOptions.map { it.first })
        assertTrue(soundQualityOptions.all { it.second.isNotBlank() })
    }
}
