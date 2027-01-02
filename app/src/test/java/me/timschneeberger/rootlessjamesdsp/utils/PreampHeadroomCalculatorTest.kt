package me.timschneeberger.rootlessjamesdsp.utils

import me.timschneeberger.rootlessjamesdsp.model.ParametricEqBand
import me.timschneeberger.rootlessjamesdsp.model.ParametricEqChannel
import me.timschneeberger.rootlessjamesdsp.model.ParametricEqFilterType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt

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

    @Test
    fun `true stereo 4ch IR with 90-deg quadrature crosstalk uses practical complex stereo envelope`() {
        // LL = 1.0 at frame 0 (phase 0), RL = [+0.5, 0, -0.5] shifted by 1 frame -> pure quadrature at 12 kHz
        // Worst-case |H_LL|+|H_RL| at 12 kHz would be 1.0 + 1.0 = 2.0 (+6.02 dB),
        // while practical max(|LL+RL|, |LL-RL|, sqrt(|LL|^2+|RL|^2)) at 12 kHz is sqrt(2) (+3.01 dB).
        val ir = FloatArray(1024 * 4)
        ir[0] = 1.0f // LL[0] = 1.0
        ir[1 * 4 + 2] = 0.5f // RL[1] = +0.5
        ir[3 * 4 + 2] = -0.5f // RL[3] = -0.5
        val grid = PreampHeadroomCalculator.buildFrequencyGrid(48000.0)
        val irSpec = PreampHeadroomCalculator.computeIrSpectrumDb(
            ir = ir,
            irChannels = 4,
            irFrames = 1024,
            sampleRate = 48000,
            gridFreqs = grid,
        )
        val idx12k = grid.indices.minBy { kotlin.math.abs(grid[it] - 12000.0) }
        val gain12k = irSpec.first[idx12k]
        assertTrue("Expected ~+3.0 dB at 12 kHz (strictly < +4.0 dB vs +6.02 dB worst-case), got $gain12k", gain12k in 2.5..4.0)
    }

    @Test
    fun `narrow single-bin ringing spike is smoothed by 1_12-oct RMS window`() {
        val n = 4096
        val ir = FloatArray(n)
        ir[0] = 1.0f
        // Add single-bin sinusoid at ~10 kHz (inside audible 20..16000 Hz grid) whose raw DFT
        // bin magnitude is +9.5 dB, but carries almost no energy across a 1/12-oct auditory band.
        val bin = (10000.0 * n / 48000.0).roundToInt()
        for (i in 0 until n) {
            ir[i] += (4.0f / n) * cos(2.0 * PI * bin * i / n).toFloat()
        }
        val grid = PreampHeadroomCalculator.buildFrequencyGrid(48000.0)
        val irSpec = PreampHeadroomCalculator.computeIrSpectrumDb(
            ir = ir,
            irChannels = 1,
            irFrames = n,
            sampleRate = 48000,
            gridFreqs = grid,
        )
        val result = PreampHeadroomCalculator.computeCombinedHeadroom(
            peqBands = emptyList(),
            irSpectrum = irSpec,
            sampleRate = 48000.0,
        )
        assertTrue("Expected smoothed peak < 3.0 dB (not raw ~+9.5 dB spike), got ${result.peakDb}", result.peakDb < 3.0)
    }

    @Test
    fun `combined BRIR peak and PEQ cut cancel accurately across full band`() {
        // Generate an IR by passing a unit impulse through a +5.0 dB @ 10 kHz peaking biquad
        val irFrames = 2048
        val sr = 48000.0
        val boostBand = ParametricEqBand(10000.0, 5.0, 1.41, ParametricEqFilterType.PEAKING, ParametricEqChannel.LEFT_RIGHT)
        val c = BiquadUtils.computeCoefficients(boostBand.frequency, boostBand.gain, boostBand.q, boostBand.filterType, sr)
        val b0 = c.b0 / c.a0
        val b1 = c.b1 / c.a0
        val b2 = c.b2 / c.a0
        val a1 = c.a1 / c.a0
        val a2 = c.a2 / c.a0
        val ir = FloatArray(irFrames)
        var x1 = 0.0; var x2 = 0.0; var y1 = 0.0; var y2 = 0.0
        for (n in 0 until irFrames) {
            val x = if (n == 0) 1.0 else 0.0
            val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            ir[n] = y.toFloat()
            x2 = x1; x1 = x
            y2 = y1; y1 = y
        }

        val grid = PreampHeadroomCalculator.buildFrequencyGrid(sr)
        val irSpec = PreampHeadroomCalculator.computeIrSpectrumDb(
            ir = ir,
            irChannels = 1,
            irFrames = irFrames,
            sampleRate = 48000,
            gridFreqs = grid,
        )

        // IR alone: +5.0 dB peak -> -5.0 dB safe preamp
        val irOnly = PreampHeadroomCalculator.computeCombinedHeadroom(emptyList(), irSpec, sr, irSampleRate = sr)
        assertEquals(5.0, irOnly.peakDb, 0.25)

        // BRIR (+5 dB @ 10k) + PEQ (-3 dB @ 10k) -> +2 dB residual peak
        val cut3 = listOf(ParametricEqBand(10000.0, -3.0, 1.41, ParametricEqFilterType.PEAKING, ParametricEqChannel.LEFT_RIGHT))
        val withCut3 = PreampHeadroomCalculator.computeCombinedHeadroom(cut3, irSpec, sr, irSampleRate = sr)
        assertEquals(2.0, withCut3.peakDb, 0.25)
        assertEquals(-2.0, withCut3.safePreampDb, 0.3)

        // BRIR (+5 dB @ 10k) + PEQ (-5 dB @ 10k) -> ~0 dB flat combined response
        val cut5 = listOf(ParametricEqBand(10000.0, -5.0, 1.41, ParametricEqFilterType.PEAKING, ParametricEqChannel.LEFT_RIGHT))
        val withCut5 = PreampHeadroomCalculator.computeCombinedHeadroom(cut5, irSpec, sr, irSampleRate = sr)
        assertTrue("Expected full cancellation near 0 dB, got ${withCut5.peakDb}", withCut5.peakDb < 0.3)

        // Secondary boost elsewhere (+3.5 dB @ 4 kHz) becomes governing peak once 10 kHz is cut
        val cut10AndBoost4 = listOf(
            ParametricEqBand(10000.0, -5.0, 1.41, ParametricEqFilterType.PEAKING, ParametricEqChannel.LEFT_RIGHT),
            ParametricEqBand(4000.0, 3.5, 1.41, ParametricEqFilterType.PEAKING, ParametricEqChannel.LEFT_RIGHT),
        )
        val secondaryResult = PreampHeadroomCalculator.computeCombinedHeadroom(cut10AndBoost4, irSpec, sr, irSampleRate = sr)
        assertEquals(3.5, secondaryResult.peakDb, 0.3)
        assertEquals(-3.6, secondaryResult.safePreampDb, 0.3)
    }

    @Test
    fun `mismatched IR sample rate is safely ignored`() {
        val ir = FloatArray(128)
        ir[0] = 2.0f
        val grid22k = PreampHeadroomCalculator.buildFrequencyGrid(22050.0)
        val irSpec22k = PreampHeadroomCalculator.computeIrSpectrumDb(
            ir = ir,
            irChannels = 1,
            irFrames = 128,
            sampleRate = 22050,
            gridFreqs = grid22k,
        )
        val mismatched = PreampHeadroomCalculator.computeCombinedHeadroom(
            peqBands = emptyList(),
            irSpectrum = irSpec22k,
            sampleRate = 48000.0,
            irSampleRate = 22050.0,
        )
        assertEquals(0.0, mismatched.peakDb, 1e-6)
        assertEquals(0.0, mismatched.safePreampDb, 1e-6)
    }

    @Test
    fun `safety margin adds fixed headroom to PEQ peak and flat response`() {
        val margin = PreampHeadroomCalculator.SAFETY_MARGIN_DB
        assertEquals(0.5, margin, 1e-6)
        assertEquals(-0.5, PreampHeadroomCalculator.computeSafePreampDb(0.0, margin), 1e-6)
        assertEquals(-0.5, PreampHeadroomCalculator.computeSafePreampDb(-4.0, margin), 1e-6)
        assertEquals(-3.6, PreampHeadroomCalculator.computeSafePreampDb(3.01, margin), 1e-6)

        val bands = listOf(
            ParametricEqBand(1000.0, 4.0, 1.41, ParametricEqFilterType.PEAKING, ParametricEqChannel.LEFT_RIGHT),
        )
        val headroom = PreampHeadroomCalculator.computePeqHeadroom(bands, sampleRate = 48000.0)
        assertEquals(4.0, headroom.peakDb, 0.1)
        assertEquals(-4.5, headroom.safePreampDb, 0.1)
    }

    @Test
    fun `ultrasonic IR spike above 16 kHz is ignored while audible 4 kHz BRIR peak and PEQ cut cancel`() {
        val sr = 48000.0
        val irFrames = 2048
        val boost4k = ParametricEqBand(4000.0, 4.0, 1.41, ParametricEqFilterType.PEAKING, ParametricEqChannel.LEFT_RIGHT)
        val c = BiquadUtils.computeCoefficients(boost4k.frequency, boost4k.gain, boost4k.q, boost4k.filterType, sr)
        val b0 = c.b0 / c.a0; val b1 = c.b1 / c.a0; val b2 = c.b2 / c.a0
        val a1 = c.a1 / c.a0; val a2 = c.a2 / c.a0
        val ir = FloatArray(irFrames)
        var x1 = 0.0; var x2 = 0.0; var y1 = 0.0; var y2 = 0.0
        for (n in 0 until irFrames) {
            val x = if (n == 0) 1.0 else 0.0
            val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            ir[n] = y.toFloat()
            x2 = x1; x1 = x
            y2 = y1; y1 = y
        }
        // Add a strong +10 dB resonance around 18 kHz (above audible 16 kHz ceiling)
        val boost18k = ParametricEqBand(18000.0, 10.0, 4.0, ParametricEqFilterType.PEAKING, ParametricEqChannel.LEFT_RIGHT)
        val c2 = BiquadUtils.computeCoefficients(boost18k.frequency, boost18k.gain, boost18k.q, boost18k.filterType, sr)
        val b02 = c2.b0 / c2.a0; val b12 = c2.b1 / c2.a0; val b22 = c2.b2 / c2.a0
        val a12 = c2.a1 / c2.a0; val a22 = c2.a2 / c2.a0
        x1 = 0.0; x2 = 0.0; y1 = 0.0; y2 = 0.0
        for (n in 0 until irFrames) {
            val x = ir[n].toDouble()
            val y = b02 * x + b12 * x1 + b22 * x2 - a12 * y1 - a22 * y2
            ir[n] = y.toFloat()
            x2 = x1; x1 = x
            y2 = y1; y1 = y
        }

        val grid = PreampHeadroomCalculator.buildFrequencyGrid(sr)
        assertTrue(grid.last() <= 16000.0 + 1e-6)
        val irSpec = PreampHeadroomCalculator.computeIrSpectrumDb(
            ir = ir,
            irChannels = 1,
            irFrames = irFrames,
            sampleRate = 48000,
            gridFreqs = grid,
        )
        // Only the audible +4 dB @ 4 kHz peak should govern, not the +10 dB @ 18 kHz spike
        val irOnly = PreampHeadroomCalculator.computeCombinedHeadroom(emptyList(), irSpec, sr, irSampleRate = sr)
        assertEquals(4.0, irOnly.peakDb, 0.3)
        assertEquals(-4.0, irOnly.safePreampDb, 0.3)

        // Cutting 3 dB @ 4 kHz via PEQ cancels it down to ~+1 dB residual peak
        val cut3 = listOf(ParametricEqBand(4000.0, -3.0, 1.41, ParametricEqFilterType.PEAKING, ParametricEqChannel.LEFT_RIGHT))
        val combined = PreampHeadroomCalculator.computeCombinedHeadroom(cut3, irSpec, sr, irSampleRate = sr)
        assertEquals(1.0, combined.peakDb, 0.3)
        assertEquals(-1.0, combined.safePreampDb, 0.3)
    }

    @Test
    fun `dual-bus 8ch complementary split matches 4ch reference headroom`() {
        val frames = 128
        val ir4 = FloatArray(frames * 4)
        val ir8 = FloatArray(frames * 8)
        // Reference 4ch impulse: LL=1.0, LR=0.1, RL=0.4, RR=0.9 (P=60%, A=40%)
        val ref = floatArrayOf(1.0f, 0.1f, 0.4f, 0.9f)
        for (c in 0 until 4) {
            ir4[c] = ref[c]
            ir8[c] = ref[c] * 0.6f
            ir8[c + 4] = ref[c] * 0.4f
        }
        val grid = PreampHeadroomCalculator.buildFrequencyGrid(48000.0)
        val spec4 = PreampHeadroomCalculator.computeIrSpectrumDb(ir4, 4, frames, 48000, grid)
        val spec8 = PreampHeadroomCalculator.computeIrSpectrumDb(ir8, 8, frames, 48000, grid)
        val res4 = PreampHeadroomCalculator.computeCombinedHeadroom(emptyList(), spec4, 48000.0)
        val res8 = PreampHeadroomCalculator.computeCombinedHeadroom(emptyList(), spec8, 48000.0)
        assertEquals(res4.peakDb, res8.peakDb, 0.05)
        assertEquals(res4.safePreampDb, res8.safePreampDb, 1e-6)
    }

    @Test
    fun `dual-bus 8ch bounds dominant Primary-only and Ambient-only peaks`() {
        val frames = 128
        val grid = PreampHeadroomCalculator.buildFrequencyGrid(48000.0)

        // Primary dominant (+6.02 dB), Ambient cancels Primary in sum (LL: +2.0 vs -1.5)
        val irPriDom = FloatArray(frames * 8)
        irPriDom[0] = 2.0f   // P_LL = +2.0 (+6.02 dB)
        irPriDom[4] = -1.5f  // A_LL = -1.5 (sum = +0.5, would underreport without max(P,A,P+A))
        val specPri = PreampHeadroomCalculator.computeIrSpectrumDb(irPriDom, 8, frames, 48000, grid)
        val resPri = PreampHeadroomCalculator.computeCombinedHeadroom(emptyList(), specPri, 48000.0)
        assertEquals(6.0206, resPri.peakDb, 0.05)
        assertEquals(-6.1, resPri.safePreampDb, 1e-6)

        // Ambient dominant (+6.02 dB), Primary cancels Ambient in sum
        val irAmbDom = FloatArray(frames * 8)
        irAmbDom[3] = -1.5f  // P_RR = -1.5
        irAmbDom[7] = 2.0f   // A_RR = +2.0 (+6.02 dB)
        val specAmb = PreampHeadroomCalculator.computeIrSpectrumDb(irAmbDom, 8, frames, 48000, grid)
        val resAmb = PreampHeadroomCalculator.computeCombinedHeadroom(emptyList(), specAmb, 48000.0)
        assertEquals(6.0206, resAmb.peakDb, 0.05)
        assertEquals(-6.1, resAmb.safePreampDb, 1e-6)
    }

    @Test
    fun `dual-bus 8ch combines with PEQ boost and cut across audible band`() {
        val sr = 48000.0
        val frames = 16384
        val ir8 = FloatArray(frames * 8)
        // Build a +5 dB @ 2 kHz peaking filter impulse split 50/50 across Primary & Ambient
        val boost2k = ParametricEqBand(2000.0, 5.0, 1.41, ParametricEqFilterType.PEAKING, ParametricEqChannel.LEFT_RIGHT)
        val c = BiquadUtils.computeCoefficients(boost2k.frequency, boost2k.gain, boost2k.q, boost2k.filterType, sr)
        val b0 = c.b0 / c.a0; val b1 = c.b1 / c.a0; val b2 = c.b2 / c.a0
        val a1 = c.a1 / c.a0; val a2 = c.a2 / c.a0
        var x1 = 0.0; var x2 = 0.0; var y1 = 0.0; var y2 = 0.0
        for (n in 0 until frames) {
            val x = if (n == 0) 1.0 else 0.0
            val y = (b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2).toFloat()
            // P_LL, P_RR, A_LL, A_RR
            ir8[n * 8 + 0] = y * 0.5f
            ir8[n * 8 + 3] = y * 0.5f
            ir8[n * 8 + 4] = y * 0.5f
            ir8[n * 8 + 7] = y * 0.5f
            x2 = x1; x1 = x
            y2 = y1; y1 = y.toDouble()
        }
        val grid = PreampHeadroomCalculator.buildFrequencyGrid(sr)
        val spec8 = PreampHeadroomCalculator.computeIrSpectrumDb(ir8, 8, frames, 48000, grid)
        val irOnly = PreampHeadroomCalculator.computeCombinedHeadroom(emptyList(), spec8, sr, irSampleRate = sr)
        assertEquals(5.0, irOnly.peakDb, 0.3)

        val cut3 = listOf(ParametricEqBand(2000.0, -3.0, 1.41, ParametricEqFilterType.PEAKING, ParametricEqChannel.LEFT_RIGHT))
        val withCut = PreampHeadroomCalculator.computeCombinedHeadroom(cut3, spec8, sr, irSampleRate = sr)
        assertEquals(2.0, withCut.peakDb, 0.3)
        assertEquals(-2.0, withCut.safePreampDb, 0.3)

        val boost2 = listOf(ParametricEqBand(2000.0, 2.0, 1.41, ParametricEqFilterType.PEAKING, ParametricEqChannel.LEFT_RIGHT))
        val withBoost = PreampHeadroomCalculator.computeCombinedHeadroom(boost2, spec8, sr, irSampleRate = sr)
        assertEquals(7.0, withBoost.peakDb, 0.3)
        assertEquals(-7.0, withBoost.safePreampDb, 0.3)
    }

    @Test
    fun `resolveAutoPreampDb never raises preamp already at or below new margin`() {
        // User tracked previous baseline (-5.0), switched to convolver with looser margin (-2.0) -> stay -5.0
        assertEquals(
            -5.0f,
            PreampHeadroomCalculator.resolveAutoPreampDb(
                currentPreampDb = -5.0f,
                prevBaselineDb = -5.0f,
                hasPrevBaseline = true,
                newBaselineDb = -2.0f,
            ),
            1e-6f,
        )
        // User manually lowered preamp to -6.0, baseline tightened from -2.0 to -4.0 -> stay -6.0
        assertEquals(
            -6.0f,
            PreampHeadroomCalculator.resolveAutoPreampDb(
                currentPreampDb = -6.0f,
                prevBaselineDb = -2.0f,
                hasPrevBaseline = true,
                newBaselineDb = -4.0f,
            ),
            1e-6f,
        )
        // Convolver disabled (baseline returns to 0.0) while user preamp is -5.0 -> stay -5.0
        assertEquals(
            -5.0f,
            PreampHeadroomCalculator.resolveAutoPreampDb(
                currentPreampDb = -5.0f,
                prevBaselineDb = -5.0f,
                hasPrevBaseline = true,
                newBaselineDb = 0.0f,
            ),
            1e-6f,
        )
        // No previous baseline, current preamp -4.0 already safer than -2.0 -> stay -4.0
        assertEquals(
            -4.0f,
            PreampHeadroomCalculator.resolveAutoPreampDb(
                currentPreampDb = -4.0f,
                prevBaselineDb = 0.0f,
                hasPrevBaseline = false,
                newBaselineDb = -2.0f,
            ),
            1e-6f,
        )
    }

    @Test
    fun `resolveAutoPreampDb lowers only when new margin is stricter than current`() {
        assertEquals(
            -5.0f,
            PreampHeadroomCalculator.resolveAutoPreampDb(
                currentPreampDb = -2.0f,
                prevBaselineDb = -2.0f,
                hasPrevBaseline = true,
                newBaselineDb = -5.0f,
            ),
            1e-6f,
        )
        assertEquals(
            -5.0f,
            PreampHeadroomCalculator.resolveAutoPreampDb(
                currentPreampDb = -3.0f,
                prevBaselineDb = -2.0f,
                hasPrevBaseline = true,
                newBaselineDb = -5.0f,
            ),
            1e-6f,
        )
        // forceAutoApply overrides even when raising
        assertEquals(
            -1.0f,
            PreampHeadroomCalculator.resolveAutoPreampDb(
                currentPreampDb = -5.0f,
                prevBaselineDb = -5.0f,
                hasPrevBaseline = true,
                newBaselineDb = -1.0f,
                forceAutoApply = true,
            ),
            1e-6f,
        )
    }

    @Test
    fun `computeIrLoudnessDb reflects audible attenuation and ignores ultrasonic cuts`() {
        val sr = 48000
        val frames = 16384

        // Unity impulse -> 0 dB
        val unity = FloatArray(frames)
        unity[0] = 1.0f
        assertEquals(0.0, PreampHeadroomCalculator.computeIrLoudnessDb(unity, 1, frames, sr), 0.05)

        // Half-amplitude impulse -> -6.02 dB
        val half = FloatArray(frames)
        half[0] = 0.5f
        assertEquals(-6.0206, PreampHeadroomCalculator.computeIrLoudnessDb(half, 1, frames, sr), 0.05)

        // Wide -6 dB cut at 1 kHz (peak loudness sensitivity) should noticeably attenuate loudness
        val midCut = FloatArray(frames)
        val cMid = BiquadUtils.computeCoefficients(1000.0, -6.0, 0.7, ParametricEqFilterType.PEAKING, sr.toDouble())
        val b0m = cMid.b0 / cMid.a0; val b1m = cMid.b1 / cMid.a0; val b2m = cMid.b2 / cMid.a0
        val a1m = cMid.a1 / cMid.a0; val a2m = cMid.a2 / cMid.a0
        var x1 = 0.0; var x2 = 0.0; var y1 = 0.0; var y2 = 0.0
        for (n in 0 until frames) {
            val x = if (n == 0) 1.0 else 0.0
            val y = b0m * x + b1m * x1 + b2m * x2 - a1m * y1 - a2m * y2
            midCut[n] = y.toFloat()
            x2 = x1; x1 = x; y2 = y1; y1 = y
        }
        val midLoudness = PreampHeadroomCalculator.computeIrLoudnessDb(midCut, 1, frames, sr)
        assertTrue("Expected noticeable mid-band attenuation (< -1.5 dB), got $midLoudness", midLoudness < -1.5)

        // -6 dB cut at 18 kHz (above audible loudness focus) should barely affect perceived loudness
        val ultraCut = FloatArray(frames)
        val cUltra = BiquadUtils.computeCoefficients(18000.0, -6.0, 1.41, ParametricEqFilterType.PEAKING, sr.toDouble())
        val b0u = cUltra.b0 / cUltra.a0; val b1u = cUltra.b1 / cUltra.a0; val b2u = cUltra.b2 / cUltra.a0
        val a1u = cUltra.a1 / cUltra.a0; val a2u = cUltra.a2 / cUltra.a0
        x1 = 0.0; x2 = 0.0; y1 = 0.0; y2 = 0.0
        for (n in 0 until frames) {
            val x = if (n == 0) 1.0 else 0.0
            val y = b0u * x + b1u * x1 + b2u * x2 - a1u * y1 - a2u * y2
            ultraCut[n] = y.toFloat()
            x2 = x1; x1 = x; y2 = y1; y1 = y
        }
        val ultraLoudness = PreampHeadroomCalculator.computeIrLoudnessDb(ultraCut, 1, frames, sr)
        assertTrue("Expected minimal change for 18 kHz cut (> -0.2 dB), got $ultraLoudness", ultraLoudness > -0.2)
    }

    @Test
    fun `computeIrLoudnessDb matches between 4ch reference and 8ch complementary split`() {
        val frames = 128
        val ir4 = FloatArray(frames * 4)
        val ir8 = FloatArray(frames * 8)
        val ref = floatArrayOf(0.8f, 0.1f, 0.3f, 0.7f)
        for (c in 0 until 4) {
            ir4[c] = ref[c]
            ir8[c] = ref[c] * 0.65f
            ir8[c + 4] = ref[c] * 0.35f
        }
        val l4 = PreampHeadroomCalculator.computeIrLoudnessDb(ir4, 4, frames, 48000)
        val l8 = PreampHeadroomCalculator.computeIrLoudnessDb(ir8, 8, frames, 48000)
        assertEquals(l4, l8, 0.01)
    }

    @Test
    fun `dual-bus 8ch ambientGainLinear accounts for positive slider2 boost without changing IR loudness`() {
        val frames = 128
        val ir8 = FloatArray(frames * 8)
        // Primary = 0.5, Ambient = 0.5 -> unity sum (0 dB), with +6 dB ambient boost (2.0x) sum = 1.5 (+3.52 dB)
        ir8[0] = 0.5f // P_LL
        ir8[3] = 0.5f // P_RR
        ir8[4] = 0.5f // A_LL
        ir8[7] = 0.5f // A_RR
        val grid = PreampHeadroomCalculator.buildFrequencyGrid(48000.0)
        val unity = PreampHeadroomCalculator.computeIrAnalysis(ir8, 8, frames, 48000, grid, ambientGainLinear = 1.0)
        val boosted = PreampHeadroomCalculator.computeIrAnalysis(ir8, 8, frames, 48000, grid, ambientGainLinear = 2.0)

        // Intrinsic IR loudness stays unchanged (0 dB), while headroom reflects P + 2*A = 1.5 (+3.52 dB)
        assertEquals(0.0, unity.loudnessDb, 0.05)
        assertEquals(0.0, boosted.loudnessDb, 0.05)
        val resBoosted = PreampHeadroomCalculator.computeCombinedHeadroom(
            emptyList(),
            boosted.spectrumLeftDb to boosted.spectrumRightDb,
            48000.0,
        )
        assertEquals(3.5218, resBoosted.peakDb, 0.05)
        assertEquals(-3.6, resBoosted.safePreampDb, 1e-6)
    }
}
