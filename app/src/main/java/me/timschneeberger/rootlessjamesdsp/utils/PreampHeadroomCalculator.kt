package me.timschneeberger.rootlessjamesdsp.utils

import me.timschneeberger.rootlessjamesdsp.model.ParametricEqBand
import me.timschneeberger.rootlessjamesdsp.model.ParametricEqChannel
import me.timschneeberger.rootlessjamesdsp.voiceisolation.Fft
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
    const val DEFAULT_NUM_POINTS = 512
    const val DEFAULT_MIN_FREQ = 20.0
    const val DEFAULT_MAX_FREQ = 20000.0
    private const val MAX_IR_ANALYZE_FRAMES = 65536
    private const val MIN_IR_FFT_SIZE = 1024
    const val MIN_PREAMP_DB = -30.0
    const val MAX_PREAMP_DB = 15.0

    data class HeadroomResult(
        val peakDb: Double,
        val safePreampDb: Double,
    )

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

    /**
     * Computes L/R IR magnitude response in dB on [gridFreqs] using power-of-two FFT
     * and conservative max-bin pooling within each logarithmic frequency bin window.
     */
    fun computeIrSpectrumDb(
        ir: FloatArray,
        irChannels: Int,
        irFrames: Int,
        sampleRate: Int,
        gridFreqs: DoubleArray,
    ): Pair<DoubleArray, DoubleArray> {
        val zeroL = DoubleArray(gridFreqs.size)
        val zeroR = DoubleArray(gridFreqs.size)
        if (irFrames <= 0 || sampleRate <= 0 || gridFreqs.isEmpty()) return zeroL to zeroR
        if (irChannels != 1 && irChannels != 2 && irChannels != 4) return zeroL to zeroR
        if (ir.size < irFrames.toLong() * irChannels.toLong()) return zeroL to zeroR

        val analyzeFrames = minOf(irFrames, MAX_IR_ANALYZE_FRAMES)
        val fftSize = nextPowerOfTwo(maxOf(analyzeFrames, MIN_IR_FFT_SIZE)).coerceAtMost(MAX_IR_ANALYZE_FRAMES)
        val bins = fftSize / 2 + 1
        val fft = Fft(fftSize)

        val chMags = Array(irChannels) { c ->
            val real = FloatArray(fftSize)
            val imag = FloatArray(fftSize)
            for (n in 0 until analyzeFrames) {
                val sample = ir[n * irChannels + c]
                real[n] = if (sample.isFinite()) sample else 0f
            }
            fft.transform(real, imag, inverse = false)
            DoubleArray(bins) { k ->
                hypot(real[k].toDouble(), imag[k].toDouble())
            }
        }

        val binMagL: DoubleArray
        val binMagR: DoubleArray
        when (irChannels) {
            1 -> {
                binMagL = chMags[0]
                binMagR = chMags[0]
            }
            2 -> {
                binMagL = chMags[0]
                binMagR = chMags[1]
            }
            else -> {
                // True-stereo 2x2 matrix [LL, LR, RL, RR]: worst-case coherent gain per output channel
                binMagL = DoubleArray(bins) { k -> chMags[0][k] + chMags[2][k] }
                binMagR = DoubleArray(bins) { k -> chMags[1][k] + chMags[3][k] }
            }
        }

        val lastIdx = gridFreqs.lastIndex
        val nyquistBin = bins - 1
        for (i in gridFreqs.indices) {
            val fLo = if (i == 0) gridFreqs[0] else sqrt(gridFreqs[i - 1] * gridFreqs[i])
            val fHi = if (i == lastIdx) gridFreqs[lastIdx] else sqrt(gridFreqs[i] * gridFreqs[i + 1])
            val binLo = (fLo * fftSize / sampleRate).roundToInt().coerceIn(0, nyquistBin)
            val binHi = (fHi * fftSize / sampleRate).roundToInt().coerceIn(binLo, nyquistBin)

            var maxL = 0.0
            var maxR = 0.0
            for (k in binLo..binHi) {
                if (binMagL[k] > maxL) maxL = binMagL[k]
                if (binMagR[k] > maxR) maxR = binMagR[k]
            }
            zeroL[i] = 20.0 * log10(maxOf(maxL, 1e-12))
            zeroR[i] = 20.0 * log10(maxOf(maxR, 1e-12))
        }
        return zeroL to zeroR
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

    fun computeSafePreampDb(peakDb: Double): Double {
        if (!peakDb.isFinite() || peakDb <= 0.0) return 0.0
        val raw = -ceil(peakDb * 10.0) / 10.0
        return raw.coerceIn(MIN_PREAMP_DB, 0.0)
    }

    fun computeCombinedHeadroom(
        peqBands: List<ParametricEqBand>,
        irSpectrum: Pair<DoubleArray, DoubleArray>?,
        sampleRate: Double = 48000.0,
    ): HeadroomResult {
        val sr = if (sampleRate.isFinite() && sampleRate > 0.0) sampleRate else 48000.0
        val hasIr = irSpectrum != null
        if (peqBands.isEmpty() && !hasIr) {
            return HeadroomResult(peakDb = 0.0, safePreampDb = 0.0)
        }

        val grid = buildFrequencyGrid(sr)
        val (peqL, peqR) = computePeqResponseDb(peqBands, sr, grid)
        val usableIr = irSpectrum?.takeIf {
            it.first.size == grid.size && it.second.size == grid.size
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
            safePreampDb = computeSafePreampDb(peakDb),
        )
    }

    private fun nextPowerOfTwo(minimum: Int): Int {
        var candidate = 1
        while (candidate < minimum) candidate = candidate shl 1
        return candidate
    }
}
