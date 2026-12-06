package com.xpanmode.camera

import com.xpanmode.camera.model.AiEnhanceLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AiEnhanceParamsTest {

    @Test
    fun levelCyclingFollowsExpectedOrder() {
        assertEquals(AiEnhanceLevel.LIGHT, AiEnhanceLevel.OFF.next())
        assertEquals(AiEnhanceLevel.STRONG, AiEnhanceLevel.LIGHT.next())
        assertEquals(AiEnhanceLevel.OFF, AiEnhanceLevel.STRONG.next())
    }

    @Test
    fun parametersScaleMonotonicallyFromOffToStrong() {
        val off = AiEnhanceLevel.OFF.toParams()
        val light = AiEnhanceLevel.LIGHT.toParams()
        val strong = AiEnhanceLevel.STRONG.toParams()

        assertEquals(0f, off.chromaDenoise, 0.0001f)
        assertEquals(0f, off.lumaDenoise, 0.0001f)
        assertEquals(0f, off.sharpenStrength, 0.0001f)
        assertFalse(off.useMultiFrameBurst)

        assertTrue(light.chromaDenoise > off.chromaDenoise)
        assertTrue(light.lumaDenoise > off.lumaDenoise)
        assertTrue(light.sharpenStrength > off.sharpenStrength)
        assertFalse(light.useMultiFrameBurst)
        assertEquals(1, light.burstFrameCount)

        assertTrue(strong.chromaDenoise > light.chromaDenoise)
        assertTrue(strong.lumaDenoise > light.lumaDenoise)
        assertTrue(strong.sharpenStrength > light.sharpenStrength)
        assertTrue(strong.microContrast > light.microContrast)
        assertTrue(strong.useMultiFrameBurst)
        assertEquals(3, strong.burstFrameCount)
    }
}
