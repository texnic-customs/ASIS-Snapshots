package music.tune.android

import org.junit.Assert.assertEquals
import org.junit.Test

class WaveMoodTest {
    @Test fun allFiveAnchorsAndNeutralZone() {
        for(i in 0..4) assertEquals(i,WaveMood.at(WaveMood.x(i),WaveMood.y(i)))
        assertEquals(0,WaveMood.at(.58f,.44f))
        assertEquals(4,WaveMood.at(0f,1f))
        assertEquals("settingMoodEnergy:calm",WaveMood.keys[3])
    }
}
