package me.timschneeberger.rootlessjamesdsp.utils

import me.timschneeberger.rootlessjamesdsp.model.ParametricEqBand
import me.timschneeberger.rootlessjamesdsp.model.ParametricEqChannel
import me.timschneeberger.rootlessjamesdsp.voiceisolation.Fft
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Computes combined frequency-domain headroom for the unified auto-preamp
 * across active PEQ (+ Squig) bands and Convolver impulse responses on the same
 * logarithmic frequency grid.
 */
object PreampHeadroomCalculator {
    const val DEFAULT_NUM_POINTS = 1024
    const val DEFAULT_MIN_FREQ = 20.0
    // Audible musical spectrum upper bound (excludes ultrasonic >16 kHz IR spikes)
    const val DEFAULT_MAX_FREQ = 16000.0
    private const val MAX_IR_ANALYZE_FRAMES = 65536
    private const val MIN_IR_FFT_SIZE = 1024
    // Half-width of 1/12-octave RMS smoothing window: 2^(1/24)
    private const val IR_SMOOTHING_HALF_RATIO = 1.029302236643492
    const val MIN_PREAMP_DB = -30.0
    const val MAX_PREAMP_DB = 15.0
    // Fixed safety margin (dB) for Opus/lossy inter-sample & transient peaks (e.g. YouTube Music -11 LUFS)
    const val SAFETY_MARGIN_DB = 0.5

    data class HeadroomResult(
        val peakDb: Double,
        val safePreampDb: Double,
    )

    data class IrAnalysis(
        val spectrumLeftDb: DoubleArray,
        val spectrumRightDb: DoubleArray,
        val loudnessDb: Double,
    )

    /**
     * Determines the effective preamp (dB) after a safe baseline recalculation.
     * Never raises a preamp that is already at or below [newBaselineDb].
     * Only lowers automatically when [forceAutoApply] is true, or when the new
     * baseline becomes stricter than both the previous baseline and [currentPreampDb].
     */
    fun resolveAutoPreampDb(
        currentPreampDb: Float,
        prevBaselineDb: Float,
        hasPrevBaseline: Boolean,
        newBaselineDb: Float,
        forceAutoApply: Boolean = false,
    ): Float {
        if (forceAutoApply) return newBaselineDb
        val shouldLower = if (!hasPrevBaseline) {
            newBaselineDb < currentPreampDb - 0.05f
        } else {
            newBaselineDb < prevBaselineDb - 0.05f && newBaselineDb < currentPreampDb - 0.05f
        }
        return if (shouldLower) newBaselineDb else currentPreampDb
    }

    private fun aWeightingPower(freqHz: Double): Double {
        val f2 = freqHz * freqHz
        val num = 148693636.0 * f2 * f2 // 12194^2 * f^4
        val d1 = f2 + 424.36            // f^2 + 20.6^2
        val d2 = f2 + 11599.29          // f^2 + 107.7^2
        val d3 = f2 + 544496.41         // f^2 + 737.9^2
        val d4 = f2 + 148693636.0       // f^2 + 12194^2
        val den = d1 * sqrt(d2 * d3) * d4
        if (den <= 0.0 || !den.isFinite()) return 0.0
        val ra = num / den
        return ra * ra
    }

    fun buildFrequencyGrid(
        sampleRate: Double,
        numPoints: Int = DEFAULT_NUM_POINTS,
        minFreq: Double = DEFAULT_MIN_FREQ,
        maxFreq: Double = DEFAULT_MAX_FREQ,
    ): DoubleArray {
        val sr = if (sampleRate.isFinite() && sampleRate > 0.0) sampleRate else 48000.0
        val effectiveMaxFreq = minOf(maxFreq, sr * 0.5 * 0.98).coerceAtLeast(minFreq + 1.0)
        val count = numPoints.coerceAtLeast(2)
        val logMin = ln(minFreq)
        val logMax = ln(effectiveMaxFreq)
        return DoubleArray(count) { i ->
            val t = i.toDouble() / (count - 1).toDouble()
            exp(logMin + t * (logMax - logMin))
        }
    }

    private fun practicalStereoEnvelope(reA: Double, imA: Double, reB: Double, imB: Double): Double {
        val mono = hypot(reA + reB, imA + imB)
        val anti = hypot(reA - reB, imA - imB)
        val uncorr = sqrt(reA * reA + imA * imA + reB * reB + imB * imB)
        return maxOf(mono, maxOf(anti, uncorr))
    }

    /**
     * Computes L/R IR magnitude response in dB on [gridFreqs] AND the perceived
     * IEC 61672 A-weighted pink-noise loudness shift (dB) across the audible band
     * (20 Hz – 16 kHz) in a single FFT pass.
     */
    fun computeIrAnalysis(
        ir: FloatArray,
        irChannels: Int,
        irFrames: Int,
        sampleRate: Int,
        gridFreqs: DoubleArray,
        ambientGainLinear: Double = 1.0,
    ): IrAnalysis {
        val zeroL = DoubleArray(gridFreqs.size)
        val zeroR = DoubleArray(gridFreqs.size)
        if (irFrames <= 0 || sampleRate <= 0 || gridFreqs.isEmpty()) {
            return IrAnalysis(zeroL, zeroR, 0.0)
        }
        if (irChannels != 1 && irChannels != 2 && irChannels != 4 && irChannels != 8) {
            return IrAnalysis(zeroL, zeroR, 0.0)
        }
        if (ir.size < irFrames.toLong() * irChannels.toLong()) {
            return IrAnalysis(zeroL, zeroR, 0.0)
        }

        val analyzeFrames = minOf(irFrames, MAX_IR_ANALYZE_FRAMES)
        val fftSize = nextPowerOfTwo(maxOf(analyzeFrames, MIN_IR_FFT_SIZE)).coerceAtMost(MAX_IR_ANALYZE_FRAMES)
        val bins = fftSize / 2 + 1
        val fft = Fft(fftSize)

        val chRe = Array(irChannels) { DoubleArray(bins) }
        val chIm = Array(irChannels) { DoubleArray(bins) }
        val workRe = FloatArray(fftSize)
        val workIm = FloatArray(fftSize)
        for (c in 0 until irChannels) {
            workRe.fill(0f)
            workIm.fill(0f)
            for (n in 0 until analyzeFrames) {
                val sample = ir[n * irChannels + c]
                workRe[n] = if (sample.isFinite()) sample else 0f
            }
            fft.transform(workRe, workIm, inverse = false)
            val reDst = chRe[c]
            val imDst = chIm[c]
            for (k in 0 until bins) {
                reDst[k] = workRe[k].toDouble()
                imDst[k] = workIm[k].toDouble()
            }
        }

        val binMagL = DoubleArray(bins)
        val binMagR = DoubleArray(bins)
        val loudnessMaxFreq = minOf(DEFAULT_MAX_FREQ, sampleRate * 0.5 * 0.98)
        var weightedPower = 0.0
        var weightSum = 0.0
        when (irChannels) {
            1 -> {
                val re0 = chRe[0]
                val im0 = chIm[0]
                for (k in 0 until bins) {
                    val r0 = re0[k]; val i0 = im0[k]
                    val mag = hypot(r0, i0)
                    binMagL[k] = mag
                    binMagR[k] = mag
                    if (k > 0) {
                        val f = k * sampleRate / fftSize.toDouble()
                        if (f in DEFAULT_MIN_FREQ..loudnessMaxFreq) {
                            val w = aWeightingPower(f) / f
                            weightedPower += w * (r0 * r0 + i0 * i0)
                            weightSum += w
                        }
                    }
                }
            }
            2 -> {
                val re0 = chRe[0]
                val im0 = chIm[0]
                val re1 = chRe[1]
                val im1 = chIm[1]
                for (k in 0 until bins) {
                    val r0 = re0[k]; val i0 = im0[k]
                    val r1 = re1[k]; val i1 = im1[k]
                    binMagL[k] = hypot(r0, i0)
                    binMagR[k] = hypot(r1, i1)
                    if (k > 0) {
                        val f = k * sampleRate / fftSize.toDouble()
                        if (f in DEFAULT_MIN_FREQ..loudnessMaxFreq) {
                            val w = aWeightingPower(f) / f
                            val pAvg = 0.5 * ((r0 * r0 + i0 * i0) + (r1 * r1 + i1 * i1))
                            weightedPower += w * pAvg
                            weightSum += w
                        }
                    }
                }
            }
            4 -> {
                // True-stereo 2x2 matrix [LL=0, LR=1, RL=2, RR=3]:
                // practical complex stereo envelope max(|H_LL + H_RL|, |H_LL - H_RL|, sqrt(|H_LL|^2 + |H_RL|^2))
                val re0 = chRe[0]; val im0 = chIm[0]
                val re1 = chRe[1]; val im1 = chIm[1]
                val re2 = chRe[2]; val im2 = chIm[2]
                val re3 = chRe[3]; val im3 = chIm[3]
                for (k in 0 until bins) {
                    val r0 = re0[k]; val i0 = im0[k]
                    val r1 = re1[k]; val i1 = im1[k]
                    val r2 = re2[k]; val i2 = im2[k]
                    val r3 = re3[k]; val i3 = im3[k]
                    binMagL[k] = practicalStereoEnvelope(r0, i0, r2, i2)
                    binMagR[k] = practicalStereoEnvelope(r1, i1, r3, i3)
                    if (k > 0) {
                        val f = k * sampleRate / fftSize.toDouble()
                        if (f in DEFAULT_MIN_FREQ..loudnessMaxFreq) {
                            val w = aWeightingPower(f) / f
                            val pUncorrL = (r0 * r0 + i0 * i0) + (r2 * r2 + i2 * i2)
                            val sumRL = r0 + r2; val sumIL = i0 + i2
                            val pMonoL = sumRL * sumRL + sumIL * sumIL
                            val pUncorrR = (r1 * r1 + i1 * i1) + (r3 * r3 + i3 * i3)
                            val sumRR = r1 + r3; val sumIR = i1 + i3
                            val pMonoR = sumRR * sumRR + sumIR * sumIR
                            // 50/50 mono + uncorrelated stereo music correlation (rho = 0.5)
                            val pAvg = 0.25 * (pMonoL + pUncorrL + pMonoR + pUncorrR)
                            weightedPower += w * pAvg
                            weightSum += w
                        }
                    }
                }
            }
            else -> {
                // Dual-Bus 8ch PAE [P_LL=0, P_LR=1, P_RL=2, P_RR=3, A_LL=4, A_LR=5, A_RL=6, A_RR=7]:
                // Since mPri + mAmb = 1, bound per-bin headroom by max(env(P + gA), env(P), env(gA))
                // where g = ambientGainLinear (>= 1.0 when LiveProg slider2 boosts Ambient), while
                // intrinsic IR loudness stays measured at unity (g = 1.0).
                val aGain = if (ambientGainLinear.isFinite() && ambientGainLinear > 0.0) ambientGainLinear else 1.0
                val pRe0 = chRe[0]; val pIm0 = chIm[0]
                val pRe1 = chRe[1]; val pIm1 = chIm[1]
                val pRe2 = chRe[2]; val pIm2 = chIm[2]
                val pRe3 = chRe[3]; val pIm3 = chIm[3]
                val aRe0 = chRe[4]; val aIm0 = chIm[4]
                val aRe1 = chRe[5]; val aIm1 = chIm[5]
                val aRe2 = chRe[6]; val aIm2 = chIm[6]
                val aRe3 = chRe[7]; val aIm3 = chIm[7]
                for (k in 0 until bins) {
                    val r0Raw = pRe0[k] + aRe0[k]; val i0Raw = pIm0[k] + aIm0[k]
                    val r1Raw = pRe1[k] + aRe1[k]; val i1Raw = pIm1[k] + aIm1[k]
                    val r2Raw = pRe2[k] + aRe2[k]; val i2Raw = pIm2[k] + aIm2[k]
                    val r3Raw = pRe3[k] + aRe3[k]; val i3Raw = pIm3[k] + aIm3[k]

                    val gaRe0 = aRe0[k] * aGain; val gaIm0 = aIm0[k] * aGain
                    val gaRe1 = aRe1[k] * aGain; val gaIm1 = aIm1[k] * aGain
                    val gaRe2 = aRe2[k] * aGain; val gaIm2 = aIm2[k] * aGain
                    val gaRe3 = aRe3[k] * aGain; val gaIm3 = aIm3[k] * aGain

                    val envPL = practicalStereoEnvelope(pRe0[k], pIm0[k], pRe2[k], pIm2[k])
                    val envAL = practicalStereoEnvelope(gaRe0, gaIm0, gaRe2, gaIm2)
                    val envSumL = practicalStereoEnvelope(pRe0[k] + gaRe0, pIm0[k] + gaIm0, pRe2[k] + gaRe2, pIm2[k] + gaIm2)
                    binMagL[k] = maxOf(envSumL, maxOf(envPL, envAL))

                    val envPR = practicalStereoEnvelope(pRe1[k], pIm1[k], pRe3[k], pIm3[k])
                    val envAR = practicalStereoEnvelope(gaRe1, gaIm1, gaRe3, gaIm3)
                    val envSumR = practicalStereoEnvelope(pRe1[k] + gaRe1, pIm1[k] + gaIm1, pRe3[k] + gaRe3, pIm3[k] + gaIm3)
                    binMagR[k] = maxOf(envSumR, maxOf(envPR, envAR))

                    if (k > 0) {
                        val f = k * sampleRate / fftSize.toDouble()
                        if (f in DEFAULT_MIN_FREQ..loudnessMaxFreq) {
                            val w = aWeightingPower(f) / f
                            val pUncorrL = (r0Raw * r0Raw + i0Raw * i0Raw) + (r2Raw * r2Raw + i2Raw * i2Raw)
                            val sumRL = r0Raw + r2Raw; val sumIL = i0Raw + i2Raw
                            val pMonoL = sumRL * sumRL + sumIL * sumIL
                            val pUncorrR = (r1Raw * r1Raw + i1Raw * i1Raw) + (r3Raw * r3Raw + i3Raw * i3Raw)
                            val sumRR = r1Raw + r3Raw; val sumIR = i1Raw + i3Raw
                            val pMonoR = sumRR * sumRR + sumIR * sumIR
                            val pAvg = 0.25 * (pMonoL + pUncorrL + pMonoR + pUncorrR)
                            weightedPower += w * pAvg
                            weightSum += w
                        }
                    }
                }
            }
        }

        val prefixSqL = DoubleArray(bins + 1)
        val prefixSqR = DoubleArray(bins + 1)
        for (k in 0 until bins) {
            val ml = binMagL[k]
            val mr = binMagR[k]
            prefixSqL[k + 1] = prefixSqL[k] + ml * ml
            prefixSqR[k + 1] = prefixSqR[k] + mr * mr
        }

        val nyquistBin = bins - 1
        for (i in gridFreqs.indices) {
            val f = gridFreqs[i]
            val fLo = f / IR_SMOOTHING_HALF_RATIO
            val fHi = f * IR_SMOOTHING_HALF_RATIO
            val binLo = (fLo * fftSize / sampleRate).roundToInt().coerceIn(0, nyquistBin)
            val binHi = (fHi * fftSize / sampleRate).roundToInt().coerceIn(binLo, nyquistBin)
            val count = (binHi - binLo + 1).toDouble()
            val rmsL = sqrt(((prefixSqL[binHi + 1] - prefixSqL[binLo]) / count).coerceAtLeast(0.0))
            val rmsR = sqrt(((prefixSqR[binHi + 1] - prefixSqR[binLo]) / count).coerceAtLeast(0.0))
            zeroL[i] = 20.0 * log10(maxOf(rmsL, 1e-12))
            zeroR[i] = 20.0 * log10(maxOf(rmsR, 1e-12))
        }
        val rawLoudnessDb = if (weightSum > 0.0) {
            10.0 * log10(maxOf(weightedPower / weightSum, 1e-12))
        } else {
            0.0
        }
        val loudnessDb = if (rawLoudnessDb.isFinite()) rawLoudnessDb else 0.0
        return IrAnalysis(zeroL, zeroR, loudnessDb)
    }

    /**
     * Computes L/R IR magnitude response in dB on [gridFreqs] using power-of-two FFT,
     * practical complex stereo envelope for 4-channel true-stereo and 8-channel dual-bus
     * PAE IRs, and 1/12-octave RMS smoothing across FFT bins.
     */
    fun computeIrSpectrumDb(
        ir: FloatArray,
        irChannels: Int,
        irFrames: Int,
        sampleRate: Int,
        gridFreqs: DoubleArray,
        ambientGainLinear: Double = 1.0,
    ): Pair<DoubleArray, DoubleArray> {
        val analysis = computeIrAnalysis(ir, irChannels, irFrames, sampleRate, gridFreqs, ambientGainLinear)
        return analysis.spectrumLeftDb to analysis.spectrumRightDb
    }

    /**
     * Computes perceived IEC 61672 A-weighted pink-noise loudness shift (dB) of an IR
     * across the audible band (20 Hz – 16 kHz).
     */
    fun computeIrLoudnessDb(
        ir: FloatArray,
        irChannels: Int,
        irFrames: Int,
        sampleRate: Int,
    ): Double {
        return computeIrAnalysis(
            ir = ir,
            irChannels = irChannels,
            irFrames = irFrames,
            sampleRate = sampleRate,
            gridFreqs = buildFrequencyGrid(sampleRate.toDouble()),
        ).loudnessDb
    }

    fun computePeqResponseDb(
        bands: List<ParametricEqBand>,
        sampleRate: Double,
        gridFreqs: DoubleArray,
    ): Pair<DoubleArray, DoubleArray> {
        val sr = if (sampleRate.isFinite() && sampleRate > 0.0) sampleRate else 48000.0
        val leftDb = DoubleArray(gridFreqs.size)
        val rightDb = DoubleArray(gridFreqs.size)
        if (bands.isEmpty() || gridFreqs.isEmpty()) return leftDb to rightDb

        for (band in bands) {
            if (!BiquadUtils.isFilterInputValid(band.frequency, band.gain, band.q, band.filterType, sr)) {
                continue
            }
            val applyL = band.channel == ParametricEqChannel.LEFT_RIGHT || band.channel == ParametricEqChannel.LEFT
            val applyR = band.channel == ParametricEqChannel.LEFT_RIGHT || band.channel == ParametricEqChannel.RIGHT
            val stages = BiquadUtils.cascadeFor(band, sr)
            for (coeffs in stages) {
                for (i in gridFreqs.indices) {
                    val magDb = BiquadUtils.magnitudeResponse(coeffs, gridFreqs[i], sr)
                    if (!magDb.isFinite()) continue
                    if (applyL) leftDb[i] += magDb
                    if (applyR) rightDb[i] += magDb
                }
            }
        }
        return leftDb to rightDb
    }

    fun computeSafePreampDb(peakDb: Double, safetyMarginDb: Double = 0.0): Double {
        val margin = if (safetyMarginDb.isFinite() && safetyMarginDb > 0.0) safetyMarginDb else 0.0
        val positivePeak = if (peakDb.isFinite() && peakDb > 0.0) peakDb else 0.0
        val totalBoost = positivePeak + margin
        if (totalBoost <= 0.0) return 0.0
        val raw = -ceil(totalBoost * 10.0) / 10.0
        return raw.coerceIn(MIN_PREAMP_DB, 0.0)
    }

    fun computePeqHeadroom(
        peqBands: List<ParametricEqBand>,
        sampleRate: Double = 48000.0,
        safetyMarginDb: Double = SAFETY_MARGIN_DB,
    ): HeadroomResult {
        return computeCombinedHeadroom(
            peqBands = peqBands,
            irSpectrum = null,
            sampleRate = sampleRate,
            irSampleRate = null,
            safetyMarginDb = safetyMarginDb,
        )
    }

    fun computeCombinedHeadroom(
        peqBands: List<ParametricEqBand>,
        irSpectrum: Pair<DoubleArray, DoubleArray>?,
        sampleRate: Double = 48000.0,
        irSampleRate: Double? = null,
        safetyMarginDb: Double = 0.0,
    ): HeadroomResult {
        val sr = if (sampleRate.isFinite() && sampleRate > 0.0) sampleRate else 48000.0
        val hasIr = irSpectrum != null
        if (peqBands.isEmpty() && !hasIr) {
            return HeadroomResult(
                peakDb = 0.0,
                safePreampDb = computeSafePreampDb(0.0, safetyMarginDb),
            )
        }

        val grid = buildFrequencyGrid(sr)
        val (peqL, peqR) = computePeqResponseDb(peqBands, sr, grid)
        val sampleRateMatches = irSampleRate == null ||
            (irSampleRate.isFinite() && irSampleRate > 0.0 && abs(irSampleRate - sr) < 1.0)
        val usableIr = irSpectrum?.takeIf {
            sampleRateMatches && it.first.size == grid.size && it.second.size == grid.size
        }

        var peakDb = 0.0
        for (i in grid.indices) {
            val lDb = peqL[i] + (usableIr?.first?.get(i) ?: 0.0)
            val rDb = peqR[i] + (usableIr?.second?.get(i) ?: 0.0)
            if (lDb.isFinite() && lDb > peakDb) peakDb = lDb
            if (rDb.isFinite() && rDb > peakDb) peakDb = rDb
        }
        return HeadroomResult(
            peakDb = peakDb,
            safePreampDb = computeSafePreampDb(peakDb, safetyMarginDb),
        )
    }

    private fun nextPowerOfTwo(minimum: Int): Int {
        var candidate = 1
        while (candidate < minimum) candidate = candidate shl 1
        return candidate
    }
}
