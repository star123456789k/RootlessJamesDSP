package me.timschneeberger.rootlessjamesdsp.utils

import me.timschneeberger.rootlessjamesdsp.model.ParametricEqBand
import me.timschneeberger.rootlessjamesdsp.model.ParametricEqChannel
import me.timschneeberger.rootlessjamesdsp.model.ParametricEqFilterType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PreampHeadroomCalculatorTest {

    @Test
    fun `empty PEQ and no IR yields zero baseline`() {
        val result = PreampHeadroomCalculator.computeCombinedHeadroom(
            peqBands = emptyList(),
            irSpectrum = null,
            sampleRate = 48000.0,
        )
        assertEquals(0.0, result.peakDb, 1e-6)
        assertEquals(0.0, result.safePreampDb, 1e-6)
    }

    @Test
    fun `single positive peaking band produces matching safe negative preamp`() {
        val bands = listOf(
            ParametricEqBand(1000.0, 6.0, 1.41, ParametricEqFilterType.PEAKING, ParametricEqChannel.LEFT_RIGHT),
        )
        val result = PreampHeadroomCalculator.computeCombinedHeadroom(
            peqBands = bands,
            irSpectrum = null,
            sampleRate = 48000.0,
        )
        assertEquals(6.0, result.peakDb, 0.1)
        assertTrue("Expected <= -6.0 dB, got ${result.safePreampDb}", result.safePreampDb <= -6.0)
        assertEquals(-6.0, result.safePreampDb, 0.1)
    }

    @Test
    fun `cut-only PEQ produces zero safe baseline`() {
        val bands = listOf(
            ParametricEqBand(500.0, -6.0, 1.0, ParametricEqFilterType.PEAKING, ParametricEqChannel.LEFT_RIGHT),
            ParametricEqBand(4000.0, -4.5, 1.5, ParametricEqFilterType.PEAKING, ParametricEqChannel.LEFT),
        )
        val result = PreampHeadroomCalculator.computeCombinedHeadroom(
            peqBands = bands,
            irSpectrum = null,
            sampleRate = 48000.0,
        )
        assertEquals(0.0, result.safePreampDb, 1e-6)
    }

    @Test
    fun `fractional peak rounds conservatively to next negative tenth dB`() {
        assertEquals(-3.1, PreampHeadroomCalculator.computeSafePreampDb(3.01), 1e-6)
        assertEquals(-3.0, PreampHeadroomCalculator.computeSafePreampDb(3.0), 1e-6)
        assertEquals(0.0, PreampHeadroomCalculator.computeSafePreampDb(-2.0), 1e-6)
        assertEquals(-30.0, PreampHeadroomCalculator.computeSafePreampDb(42.0), 1e-6)
    }

    @Test
    fun `scaled unit impulse response yields expected IR headroom`() {
        val ir = FloatArray(128)
        ir[0] = 2.0f // +6.0206 dB across all frequencies
        val grid = PreampHeadroomCalculator.buildFrequencyGrid(48000.0)
        val irSpec = PreampHeadroomCalculator.computeIrSpectrumDb(
            ir = ir,
            irChannels = 1,
            irFrames = 128,
            sampleRate = 48000,
            gridFreqs = grid,
        )
        val result = PreampHeadroomCalculator.computeCombinedHeadroom(
            peqBands = emptyList(),
            irSpectrum = irSpec,
            sampleRate = 48000.0,
        )
        assertEquals(6.0206, result.peakDb, 0.05)
        assertEquals(-6.1, result.safePreampDb, 1e-6)
    }

    @Test
    fun `combined PEQ and IR peaks sum on same frequency grid`() {
        val ir = FloatArray(128)
        ir[0] = 2.0f // +6.02 dB
        val grid = PreampHeadroomCalculator.buildFrequencyGrid(48000.0)
        val irSpec = PreampHeadroomCalculator.computeIrSpectrumDb(
            ir = ir,
            irChannels = 1,
            irFrames = 128,
            sampleRate = 48000,
            gridFreqs = grid,
        )
        val bands = listOf(
            ParametricEqBand(1000.0, 4.0, 1.41, ParametricEqFilterType.PEAKING, ParametricEqChannel.LEFT_RIGHT),
        )
        val result = PreampHeadroomCalculator.computeCombinedHeadroom(
            peqBands = bands,
            irSpectrum = irSpec,
            sampleRate = 48000.0,
        )
        assertEquals(10.02, result.peakDb, 0.1)
        assertEquals(-10.1, result.safePreampDb, 0.1)
    }

    @Test
    fun `true stereo 4ch IR uses worst-case coherent channel sum`() {
        // Interleaved 4ch: [LL, LR, RL, RR] at impulse frame 0 = [1.0, 0.0, 1.0, 0.0] -> L sum = 2.0 (+6.02 dB)
        val ir = FloatArray(64 * 4)
        ir[0] = 1.0f // LL
        ir[1] = 0.0f // LR
        ir[2] = 1.0f // RL
        ir[3] = 0.5f // RR
        val grid = PreampHeadroomCalculator.buildFrequencyGrid(48000.0)
        val irSpec = PreampHeadroomCalculator.computeIrSpectrumDb(
            ir = ir,
            irChannels = 4,
            irFrames = 64,
            sampleRate = 48000,
            gridFreqs = grid,
        )
        val result = PreampHeadroomCalculator.computeCombinedHeadroom(
            peqBands = emptyList(),
            irSpectrum = irSpec,
            sampleRate = 48000.0,
        )
        assertEquals(6.0206, result.peakDb, 0.05)
        assertEquals(-6.1, result.safePreampDb, 1e-6)
    }
}
