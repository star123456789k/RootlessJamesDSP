package me.timschneeberger.rootlessjamesdsp.utils

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class AudioOutputGuardTest {

    @Test
    fun alignEvenSampleCount_truncatesOddAndNonPositiveCounts() {
        assertEquals(0, AudioOutputGuard.alignEvenSampleCount(-6))
        assertEquals(0, AudioOutputGuard.alignEvenSampleCount(0))
        assertEquals(0, AudioOutputGuard.alignEvenSampleCount(1))
        assertEquals(2, AudioOutputGuard.alignEvenSampleCount(2))
        assertEquals(2, AudioOutputGuard.alignEvenSampleCount(3))
        assertEquals(1920, AudioOutputGuard.alignEvenSampleCount(1921))
    }

    @Test
    fun sanitizeFloatBlock_zerosNonFiniteAndClampsOutOfRangeOnlyWithinSampleCount() {
        val buf = floatArrayOf(
            0.5f,
            Float.NaN,
            Float.POSITIVE_INFINITY,
            Float.NEGATIVE_INFINITY,
            2.5f,
            -3.1f,
            Float.NaN, // outside sampleCount, must remain untouched
        )

        val nonFinite = AudioOutputGuard.sanitizeFloatBlock(buf, 6)

        assertEquals(3, nonFinite)
        assertEquals(0.5f, buf[0], 0f)
        assertEquals(0f, buf[1], 0f)
        assertEquals(0f, buf[2], 0f)
        assertEquals(0f, buf[3], 0f)
        assertEquals(1f, buf[4], 0f)
        assertEquals(-1f, buf[5], 0f)
        assertEquals(true, buf[6].isNaN())
    }

    @Test
    fun applyFadeInFloat_rampsStereoFramesAcrossBlocksWithoutAllocating() {
        val totalFrames = 4
        val block1 = floatArrayOf(1f, -1f, 1f, -1f) // 2 frames
        val pos1 = AudioOutputGuard.applyFadeInFloat(block1, block1.size, 0, totalFrames)
        assertEquals(2, pos1)
        assertArrayEquals(floatArrayOf(0f, -0f, 0.25f, -0.25f), block1, 1e-6f)

        val block2 = floatArrayOf(1f, -1f, 1f, -1f, 1f, -1f) // 3 frames (finishes ramp + 1 full-scale)
        val pos2 = AudioOutputGuard.applyFadeInFloat(block2, block2.size, pos1, totalFrames)
        assertEquals(4, pos2)
        assertArrayEquals(floatArrayOf(0.5f, -0.5f, 0.75f, -0.75f, 1f, -1f), block2, 1e-6f)
    }

    @Test
    fun applyFadeInShort_rampsStereoFramesSmoothly() {
        val totalFrames = 4
        val block = shortArrayOf(1000, -1000, 1000, -1000, 1000, -1000, 1000, -1000)
        val pos = AudioOutputGuard.applyFadeInShort(block, block.size, 0, totalFrames)
        assertEquals(4, pos)
        assertArrayEquals(shortArrayOf(0, 0, 250, -250, 500, -500, 750, -750), block)
    }
}
