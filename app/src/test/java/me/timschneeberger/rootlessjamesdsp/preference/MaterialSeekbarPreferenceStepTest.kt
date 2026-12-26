package me.timschneeberger.rootlessjamesdsp.preference

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MaterialSeekbarPreferenceStepTest {

    @Test
    fun `ash 714 PAE slider ranges and steps are valid for Material Slider`() {
        assertTrue(MaterialSeekbarPreference.isStepValidForRange(0.0f, 1.0f, 0.01f))     // slider1
        assertTrue(MaterialSeekbarPreference.isStepValidForRange(-6.0f, 9.0f, 0.5f))     // slider2
        assertTrue(MaterialSeekbarPreference.isStepValidForRange(150.0f, 600.0f, 10.0f)) // slider3
        assertTrue(MaterialSeekbarPreference.isStepValidForRange(10.0f, 80.0f, 5.0f))    // slider4
        assertTrue(MaterialSeekbarPreference.isStepValidForRange(0.0f, 1.0f, 0.05f))     // slider5
    }

    @Test
    fun `invalid or non-divisible steps are rejected`() {
        assertFalse(MaterialSeekbarPreference.isStepValidForRange(0.0f, 1.0f, 0.0f))
        assertFalse(MaterialSeekbarPreference.isStepValidForRange(0.0f, 1.0f, -0.1f))
        assertFalse(MaterialSeekbarPreference.isStepValidForRange(0.0f, 1.0f, 0.3f))
        assertFalse(MaterialSeekbarPreference.isStepValidForRange(100.0f, 100.0f, 1.0f))
        assertFalse(MaterialSeekbarPreference.isStepValidForRange(0.0f, 10.0f, Float.NaN))
    }

    @Test
    fun `isIntegerStep distinguishes fractional and whole steps`() {
        assertFalse(MaterialSeekbarPreference.isIntegerStep(0.01f))
        assertFalse(MaterialSeekbarPreference.isIntegerStep(0.05f))
        assertFalse(MaterialSeekbarPreference.isIntegerStep(0.5f))
        assertFalse(MaterialSeekbarPreference.isIntegerStep(1.5f))
        assertTrue(MaterialSeekbarPreference.isIntegerStep(1.0f))
        assertTrue(MaterialSeekbarPreference.isIntegerStep(5.0f))
        assertTrue(MaterialSeekbarPreference.isIntegerStep(10.0f))
    }

    @Test
    fun `snapToStep respects non-zero min offset and clamps bounds`() {
        // slider3: 150..600 step 10
        assertEquals(420.0f, MaterialSeekbarPreference.snapToStep(423.4f, 150.0f, 600.0f, 10.0f), 1e-4f)
        assertEquals(150.0f, MaterialSeekbarPreference.snapToStep(100.0f, 150.0f, 600.0f, 10.0f), 1e-4f)
        assertEquals(600.0f, MaterialSeekbarPreference.snapToStep(999.0f, 150.0f, 600.0f, 10.0f), 1e-4f)

        // non-zero offset not divisible by step: 2..12 step 3 -> ticks 2, 5, 8, 11
        assertEquals(5.0f, MaterialSeekbarPreference.snapToStep(6.0f, 2.0f, 12.0f, 3.0f), 1e-4f)
        assertEquals(8.0f, MaterialSeekbarPreference.snapToStep(7.0f, 2.0f, 12.0f, 3.0f), 1e-4f)

        // slider2: -6..9 step 0.5
        assertEquals(3.0f, MaterialSeekbarPreference.snapToStep(3.17f, -6.0f, 9.0f, 0.5f), 1e-4f)
        assertEquals(-5.5f, MaterialSeekbarPreference.snapToStep(-5.4f, -6.0f, 9.0f, 0.5f), 1e-4f)

        // slider5: 0..1 step 0.05
        assertEquals(0.45f, MaterialSeekbarPreference.snapToStep(0.43f, 0.0f, 1.0f, 0.05f), 1e-4f)
        assertEquals(0.0f, MaterialSeekbarPreference.snapToStep(Float.NaN, 0.0f, 1.0f, 0.05f), 1e-4f)
    }

    @Test
    fun `snapToStep with disabled step only clamps`() {
        assertEquals(0.4321f, MaterialSeekbarPreference.snapToStep(0.4321f, 0.0f, 1.0f, 0.0f), 1e-6f)
        assertEquals(1.0f, MaterialSeekbarPreference.snapToStep(1.5f, 0.0f, 1.0f, 0.0f), 1e-6f)
    }
}
