package nl.koen.autoscherm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeedVolumeTest {
    @Test fun looptOpMetDeSnelheid() {
        assertEquals(0.75f, SpeedVolume.level(0f), 0.001f)
        assertEquals(0.75f, SpeedVolume.level(50f), 0.001f)
        assertEquals(0.87f, SpeedVolume.level(80f), 0.001f)
        assertEquals(1f, SpeedVolume.level(130f), 0.001f)
        for (v in 0..149) assertTrue(SpeedVolume.level(v.toFloat()) <= SpeedVolume.level(v + 1f))
    }
}
