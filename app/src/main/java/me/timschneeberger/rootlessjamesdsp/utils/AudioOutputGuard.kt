package me.timschneeberger.rootlessjamesdsp.utils

import java.nio.FloatBuffer

/**
 * Zero-allocation audio output safety helpers for the real-time capture/DSP loop:
 * - Aligns partial reads to whole stereo frames so stale buffer tails never enter DSP.
 * - Sanitizes float DSP output against NaN/Inf/out-of-range spikes that cause
 *   full-scale screeching on Bluetooth A2DP / AudioFlinger PCM_FLOAT paths.
 * - Applies a short click-free fade-in ramp after AudioTrack start/resume.
 */
object AudioOutputGuard {
    /** Truncates [sampleCount] down to an even stereo sample count (0 if <= 0). */
    fun alignEvenSampleCount(sampleCount: Int): Int {
        if (sampleCount <= 0) return 0
        return sampleCount and 1.inv()
    }

    /**
     * Sanitizes [samples] in-place for `[0, sampleCount)`:
     * replaces any NaN/Inf with `0f` and clamps finite samples to `[-1f, 1f]`.
     *
     * @return number of non-finite (`NaN`/`Infinity`) samples found in this block.
     */
    fun sanitizeFloatBlock(samples: FloatArray, sampleCount: Int): Int {
        val count = sampleCount.coerceAtMost(samples.size)
        var nonFiniteCount = 0
        for (i in 0 until count) {
            val v = samples[i]
            if (!v.isFinite()) {
                samples[i] = 0f
                nonFiniteCount++
            } else if (v > 1f) {
                samples[i] = 1f
            } else if (v < -1f) {
                samples[i] = -1f
            }
        }
        return nonFiniteCount
    }

    /**
     * Applies a linear stereo fade-in across `[0, sampleCount)` starting at
     * [fadePositionFrames] out of [fadeTotalFrames].
     *
     * @return updated frame position after processing this block.
     */
    fun applyFadeInFloat(
        samples: FloatArray,
        sampleCount: Int,
        fadePositionFrames: Int,
        fadeTotalFrames: Int,
    ): Int {
        if (fadeTotalFrames <= 0 || fadePositionFrames >= fadeTotalFrames) {
            return fadeTotalFrames
        }
        val frames = alignEvenSampleCount(sampleCount.coerceAtMost(samples.size)) / 2
        var pos = fadePositionFrames.coerceAtLeast(0)
        for (frame in 0 until frames) {
            if (pos >= fadeTotalFrames) break
            val gain = pos.toFloat() / fadeTotalFrames.toFloat()
            val idx = frame * 2
            samples[idx] *= gain
            samples[idx + 1] *= gain
            pos++
        }
        return pos
    }

    /**
     * Zero-allocation fade-in directly over an off-heap [FloatBuffer] view.
     */
    fun applyFadeInFloatBuffer(
        samples: FloatBuffer,
        sampleCount: Int,
        fadePositionFrames: Int,
        fadeTotalFrames: Int,
    ): Int {
        if (fadeTotalFrames <= 0 || fadePositionFrames >= fadeTotalFrames) {
            return fadeTotalFrames
        }
        val frames = alignEvenSampleCount(sampleCount.coerceAtMost(samples.capacity())) / 2
        var pos = fadePositionFrames.coerceAtLeast(0)
        for (frame in 0 until frames) {
            if (pos >= fadeTotalFrames) break
            val gain = pos.toFloat() / fadeTotalFrames.toFloat()
            val idx = frame * 2
            samples.put(idx, samples.get(idx) * gain)
            samples.put(idx + 1, samples.get(idx + 1) * gain)
            pos++
        }
        return pos
    }

    /**
     * Applies a linear stereo fade-in to interleaved PCM16 samples.
     *
     * @return updated frame position after processing this block.
     */
    fun applyFadeInShort(
        samples: ShortArray,
        sampleCount: Int,
        fadePositionFrames: Int,
        fadeTotalFrames: Int,
    ): Int {
        if (fadeTotalFrames <= 0 || fadePositionFrames >= fadeTotalFrames) {
            return fadeTotalFrames
        }
        val frames = alignEvenSampleCount(sampleCount.coerceAtMost(samples.size)) / 2
        var pos = fadePositionFrames.coerceAtLeast(0)
        for (frame in 0 until frames) {
            if (pos >= fadeTotalFrames) break
            val gain = pos.toFloat() / fadeTotalFrames.toFloat()
            val idx = frame * 2
            samples[idx] = (samples[idx].toFloat() * gain).toInt().toShort()
            samples[idx + 1] = (samples[idx + 1].toFloat() * gain).toInt().toShort()
            pos++
        }
        return pos
    }
}
