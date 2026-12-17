/*
 * ParametricEqProcessor implementation.
 * Lock-free 4-slot RT PEQ with state preservation, 64-frame crossfade, and ARM64 NEON.
 */

#include "ParametricEqProcessor.h"
#include <algorithm>
#include <cmath>
#include <cstring>

#if defined(__aarch64__)
#include <arm_neon.h>
#endif

ParametricEqProcessor::ParametricEqProcessor()
{
    for (int i = 0; i < kNumSlots; ++i)
        slots[i].bands.reserve(64);
    stereoBuf.reserve(16384);
    stereoBuf.resize(4096);
}

ParametricEqProcessor::~ParametricEqProcessor() = default;

void ParametricEqProcessor::configure(double sr, const ParametricEqBandConfig* bands, size_t count, double preampDb)
{
    std::lock_guard<std::mutex> lock(configMutex);

    const int pub = publishedSlot.load(std::memory_order_seq_cst);
    const int act = audioActiveSlot.load(std::memory_order_seq_cst);
    const int prev = audioPrevSlot.load(std::memory_order_seq_cst);

    int freeIdx = -1;
    for (int i = 0; i < kNumSlots; ++i)
    {
        if (i != pub && i != act && i != prev)
        {
            freeIdx = i;
            break;
        }
    }
    if (freeIdx < 0)
        freeIdx = (pub + 1) % kNumSlots;

    ChainSlot& dst = slots[freeIdx];
    dst.bands.clear();

    if (!std::isfinite(sr) || sr <= 0.0)
    {
        dst.preampLinear = 1.0;
        publishedSlot.store(freeIdx, std::memory_order_seq_cst);
        return;
    }

    sampleRate = sr;
    double safePreampDb = std::isfinite(preampDb) ? std::clamp(preampDb, -60.0, 24.0) : 0.0;
    dst.preampLinear = std::pow(10.0, safePreampDb / 20.0);
    if (!std::isfinite(dst.preampLinear))
        dst.preampLinear = 1.0;

    if (bands == nullptr || count == 0)
    {
        publishedSlot.store(freeIdx, std::memory_order_seq_cst);
        return;
    }

    if (dst.bands.capacity() < count * 2)
        dst.bands.reserve(count * 2);

    const double nyquist = sampleRate * 0.5;
    constexpr double kPi = 3.14159265358979323846;

    for (size_t i = 0; i < count; ++i)
    {
        const auto& cfg = bands[i];
        if (!cfg.enabled)
            continue;

        if (cfg.filterType == PEQ_PREAMP)
        {
            if (!std::isfinite(cfg.gain))
                continue;
            double preampBandDb = std::clamp(cfg.gain, -60.0, 24.0);
            BandState state;
            state.filterType = PEQ_PREAMP;
            state.channelMode = cfg.channelMode;
            state.enabled = true;
            state.isPreamp = true;
            state.preampLinear = std::pow(10.0, preampBandDb / 20.0);
            if (!std::isfinite(state.preampLinear))
                continue;
            dst.bands.push_back(state);
            continue;
        }

        // Skip non-finite or out-of-domain bands so they remain inert (matching BiquadUtils.isFilterInputValid).
        if (!std::isfinite(cfg.frequency) || !std::isfinite(cfg.gain) || !std::isfinite(cfg.q) ||
            cfg.frequency <= 0.0 || cfg.q <= 0.0 || cfg.frequency >= nyquist * 0.999)
            continue;

        double freq = std::clamp(cfg.frequency, 1.0, nyquist * 0.98);
        double q = std::clamp(cfg.q, 0.1, 24.0);

        BiQuad::Type bqt = toBiQuadType(cfg.filterType);
        const bool isCutoff = cfg.filterType == PEQ_LOW_PASS || cfg.filterType == PEQ_HIGH_PASS;
        double bandGain = isCutoff ? 0.0 : std::clamp(cfg.gain, -40.0, 40.0);

        int sections = 1;
        if (isCutoff)
        {
            double slope = cfg.gain < 6.0 ? 48.0 : std::clamp(cfg.gain, 6.0, 96.0);
            int stages = static_cast<int>(slope / 12.0 + 0.5);
            if (stages < 1) stages = 1;
            if (stages > 8) stages = 8;
            sections = stages;
        }

        for (int k = 0; k < sections; k++)
        {
            double sectionQ = q;
            if (isCutoff)
            {
                sectionQ = 1.0 / (2.0 * std::cos((2.0 * k + 1.0) * kPi / (4.0 * sections)));
                if (k == sections - 1)
                    sectionQ *= q / 0.70710678;
                sectionQ = std::clamp(sectionQ, 0.1, 24.0);
            }

            BandState state;
            state.filterType = cfg.filterType;
            state.channelMode = cfg.channelMode;
            state.frequency = freq;
            state.enabled = true;
            state.isPreamp = false;
            state.preampLinear = 1.0;

            state.bqL = BiQuad(bqt, bandGain, freq, sampleRate, sectionQ, false);
            state.bqR = BiQuad(bqt, bandGain, freq, sampleRate, sectionQ, false);
            if (!state.bqL.hasFiniteCoefficients() || !state.bqR.hasFiniteCoefficients())
                continue;

            dst.bands.push_back(state);
        }
    }

    publishedSlot.store(freeIdx, std::memory_order_seq_cst);
}

void ParametricEqProcessor::setEnabled(bool en)
{
    if (en)
        fadeActive.store(true, std::memory_order_release);
    enabled.store(en, std::memory_order_release);
}

int ParametricEqProcessor::acquireAudioSlot()
{
    int slotIdx;
    while (true)
    {
        slotIdx = publishedSlot.load(std::memory_order_acquire);
        audioActiveSlot.store(slotIdx, std::memory_order_seq_cst);
        if (publishedSlot.load(std::memory_order_seq_cst) == slotIdx)
            break;
    }
    return slotIdx;
}

void ParametricEqProcessor::releaseAudioSlot(int slotIdx)
{
    audioPrevSlot.store(slotIdx, std::memory_order_seq_cst);
    audioActiveSlot.store(-1, std::memory_order_seq_cst);
}

void ParametricEqProcessor::copyMatchingStates(const ChainSlot& prevSlot, ChainSlot& currSlot)
{
    constexpr size_t kMaxTracked = 512;
    const size_t prevCount = std::min(prevSlot.bands.size(), kMaxTracked);
    std::array<uint8_t, kMaxTracked> used{};

    for (auto& newB : currSlot.bands)
    {
        if (newB.isPreamp || newB.frequency <= 0.0)
            continue;

        size_t bestIdx = prevCount;
        double bestRatio = 2.0; // Match within +/-1 octave
        for (size_t j = 0; j < prevCount; ++j)
        {
            if (used[j])
                continue;
            const BandState& oldB = prevSlot.bands[j];
            if (oldB.isPreamp || oldB.frequency <= 0.0)
                continue;
            if (oldB.filterType != newB.filterType || oldB.channelMode != newB.channelMode)
                continue;
            double ratio = newB.frequency >= oldB.frequency
                ? (newB.frequency / oldB.frequency)
                : (oldB.frequency / newB.frequency);
            if (ratio <= bestRatio)
            {
                bestRatio = ratio;
                bestIdx = j;
                if (ratio == 1.0)
                    break;
            }
        }

        if (bestIdx < prevCount)
        {
            used[bestIdx] = 1;
            const BandState& oldB = prevSlot.bands[bestIdx];
            if (oldB.bqL.isStateFinite())
            {
                double x1, x2, y1, y2;
                oldB.bqL.getState(x1, x2, y1, y2);
                newB.bqL.setState(x1, x2, y1, y2);
            }
            if (oldB.bqR.isStateFinite())
            {
                double x1, x2, y1, y2;
                oldB.bqR.getState(x1, x2, y1, y2);
                newB.bqR.setState(x1, x2, y1, y2);
            }
        }
    }
}

void ParametricEqProcessor::processSlotInterleaved(ChainSlot& slot, double* buf, size_t numFrames)
{
    if (slot.preampLinear != 1.0)
    {
        const double preamp = slot.preampLinear;
#if defined(__aarch64__)
        const float64x2_t vPreamp = vdupq_n_f64(preamp);
        for (size_t i = 0; i < numFrames; ++i)
        {
            float64x2_t v = vld1q_f64(&buf[i * 2]);
            v = vmulq_f64(v, vPreamp);
            vst1q_f64(&buf[i * 2], v);
        }
#else
        const size_t samples = numFrames * 2;
        for (size_t i = 0; i < samples; ++i)
            buf[i] *= preamp;
#endif
    }

    for (auto& band : slot.bands)
    {
        if (!band.enabled)
            continue;

        if (band.isPreamp)
        {
            const double g = band.preampLinear;
            if (band.channelMode == PEQ_CHAN_BOTH)
            {
#if defined(__aarch64__)
                const float64x2_t vg = vdupq_n_f64(g);
                for (size_t i = 0; i < numFrames; ++i)
                {
                    float64x2_t v = vld1q_f64(&buf[i * 2]);
                    vst1q_f64(&buf[i * 2], vmulq_f64(v, vg));
                }
#else
                for (size_t i = 0; i < numFrames * 2; ++i)
                    buf[i] *= g;
#endif
            }
            else if (band.channelMode == PEQ_CHAN_LEFT)
            {
                for (size_t i = 0; i < numFrames; ++i)
                    buf[i * 2] *= g;
            }
            else if (band.channelMode == PEQ_CHAN_RIGHT)
            {
                for (size_t i = 0; i < numFrames; ++i)
                    buf[i * 2 + 1] *= g;
            }
            continue;
        }

        if (band.channelMode == PEQ_CHAN_BOTH)
        {
#if defined(__aarch64__)
            const double* aCoeffs = band.bqL.getA();
            const float64x2_t va0 = vdupq_n_f64(band.bqL.getA0());
            const float64x2_t va1 = vdupq_n_f64(aCoeffs[0]);
            const float64x2_t va2 = vdupq_n_f64(aCoeffs[1]);
            const float64x2_t vna3 = vdupq_n_f64(-aCoeffs[2]);
            const float64x2_t vna4 = vdupq_n_f64(-aCoeffs[3]);

            double x1L, x2L, y1L, y2L;
            double x1R, x2R, y1R, y2R;
            band.bqL.getState(x1L, x2L, y1L, y2L);
            band.bqR.getState(x1R, x2R, y1R, y2R);

            double initX1[2] = { x1L, x1R };
            double initX2[2] = { x2L, x2R };
            double initY1[2] = { y1L, y1R };
            double initY2[2] = { y2L, y2R };
            float64x2_t vx1 = vld1q_f64(initX1);
            float64x2_t vx2 = vld1q_f64(initX2);
            float64x2_t vy1 = vld1q_f64(initY1);
            float64x2_t vy2 = vld1q_f64(initY2);

            for (size_t i = 0; i < numFrames; ++i)
            {
                float64x2_t vin = vld1q_f64(&buf[i * 2]);
                float64x2_t vacc = vmulq_f64(va0, vin);
                vacc = vfmaq_f64(vacc, va1, vx1);
                vacc = vfmaq_f64(vacc, va2, vx2);
                vacc = vfmaq_f64(vacc, vna3, vy1);
                vacc = vfmaq_f64(vacc, vna4, vy2);
                vx2 = vx1;
                vx1 = vin;
                vy2 = vy1;
                vy1 = vacc;
                vst1q_f64(&buf[i * 2], vacc);
            }

            vst1q_f64(initX1, vx1);
            vst1q_f64(initX2, vx2);
            vst1q_f64(initY1, vy1);
            vst1q_f64(initY2, vy2);
            band.bqL.setState(initX1[0], initX2[0], initY1[0], initY2[0]);
            band.bqR.setState(initX1[1], initX2[1], initY1[1], initY2[1]);
#else
            for (size_t i = 0; i < numFrames; ++i)
            {
                const size_t idx = i * 2;
                buf[idx]     = band.bqL.process(buf[idx]);
                buf[idx + 1] = band.bqR.process(buf[idx + 1]);
            }
#endif
            band.bqL.removeDenormals();
            band.bqR.removeDenormals();
        }
        else if (band.channelMode == PEQ_CHAN_LEFT)
        {
            for (size_t i = 0; i < numFrames; ++i)
                buf[i * 2] = band.bqL.process(buf[i * 2]);
            band.bqL.removeDenormals();
        }
        else if (band.channelMode == PEQ_CHAN_RIGHT)
        {
            for (size_t i = 0; i < numFrames; ++i)
                buf[i * 2 + 1] = band.bqR.process(buf[i * 2 + 1]);
            band.bqR.removeDenormals();
        }
    }
}

void ParametricEqProcessor::processInterleaved(float* data, size_t numFrames)
{
    if (numFrames == 0 || data == nullptr)
        return;

    const bool isEnabledNow = enabled.load(std::memory_order_acquire);
    if (!isEnabledNow)
    {
        if (wasEnabledAudio)
        {
            const int prevIdx = audioPrevSlot.load(std::memory_order_relaxed);
            if (prevIdx >= 0)
            {
                // prevIdx is still pinned by audioPrevSlot so config thread cannot overwrite it.
                const size_t xfadeFrames = std::min(numFrames, kCrossfadeFrames);
                for (size_t i = 0; i < xfadeFrames * 2; ++i)
                    xfadeBuf[i] = static_cast<double>(data[i]);
                processSlotInterleaved(slots[prevIdx], xfadeBuf.data(), xfadeFrames);

                const double inv = 1.0 / static_cast<double>(xfadeFrames + 1);
                for (size_t f = 0; f < xfadeFrames; ++f)
                {
                    const double alpha = static_cast<double>(f + 1) * inv;
                    const double oneMinus = 1.0 - alpha;
                    const size_t idx = f * 2;
                    data[idx]     = static_cast<float>(oneMinus * xfadeBuf[idx]     + alpha * static_cast<double>(data[idx]));
                    data[idx + 1] = static_cast<float>(oneMinus * xfadeBuf[idx + 1] + alpha * static_cast<double>(data[idx + 1]));
                }
            }
            wasEnabledAudio = false;
            audioPrevSlot.store(-1, std::memory_order_seq_cst);
        }
        fadeActive.store(false, std::memory_order_release);
        return;
    }

    const int slotIdx = acquireAudioSlot();
    const bool justEnabled = !wasEnabledAudio;
    wasEnabledAudio = true;
    fadeActive.store(true, std::memory_order_release);

    const int prevIdx = audioPrevSlot.load(std::memory_order_relaxed);
    const bool switched = (!justEnabled && prevIdx >= 0 && prevIdx != slotIdx);

    ChainSlot& curr = slots[slotIdx];
    if (!switched && curr.bands.empty() && curr.preampLinear == 1.0)
    {
        releaseAudioSlot(slotIdx);
        return;
    }

    const size_t totalSamples = numFrames * 2;
    if (stereoBuf.size() < totalSamples)
        stereoBuf.resize(totalSamples);

    for (size_t i = 0; i < totalSamples; ++i)
        stereoBuf[i] = static_cast<double>(data[i]);

    size_t xfadeFrames = 0;
    if (justEnabled)
    {
        xfadeFrames = std::min(numFrames, kCrossfadeFrames);
        std::memcpy(xfadeBuf.data(), stereoBuf.data(), xfadeFrames * 2 * sizeof(double));
    }
    else if (switched)
    {
        ChainSlot& prev = slots[prevIdx];
        copyMatchingStates(prev, curr);
        xfadeFrames = std::min(numFrames, kCrossfadeFrames);
        std::memcpy(xfadeBuf.data(), stereoBuf.data(), xfadeFrames * 2 * sizeof(double));
        processSlotInterleaved(prev, xfadeBuf.data(), xfadeFrames);
    }

    processSlotInterleaved(curr, stereoBuf.data(), numFrames);

    if ((justEnabled || switched) && xfadeFrames > 0)
    {
        const double inv = 1.0 / static_cast<double>(xfadeFrames + 1);
        for (size_t f = 0; f < xfadeFrames; ++f)
        {
            const double alpha = static_cast<double>(f + 1) * inv;
            const double oneMinus = 1.0 - alpha;
            const size_t idx = f * 2;
            stereoBuf[idx]     = oneMinus * xfadeBuf[idx]     + alpha * stereoBuf[idx];
            stereoBuf[idx + 1] = oneMinus * xfadeBuf[idx + 1] + alpha * stereoBuf[idx + 1];
        }
    }

    for (size_t i = 0; i < totalSamples; ++i)
        data[i] = static_cast<float>(stereoBuf[i]);

    releaseAudioSlot(slotIdx);
}

void ParametricEqProcessor::processDeinterleaved(float* left, float* right, size_t numFrames)
{
    if (numFrames == 0 || left == nullptr || right == nullptr)
        return;

    const bool isEnabledNow = enabled.load(std::memory_order_acquire);
    if (!isEnabledNow)
    {
        if (wasEnabledAudio)
        {
            const int prevIdx = audioPrevSlot.load(std::memory_order_relaxed);
            if (prevIdx >= 0)
            {
                const size_t xfadeFrames = std::min(numFrames, kCrossfadeFrames);
                for (size_t i = 0; i < xfadeFrames; ++i)
                {
                    xfadeBuf[i * 2]     = static_cast<double>(left[i]);
                    xfadeBuf[i * 2 + 1] = static_cast<double>(right[i]);
                }
                processSlotInterleaved(slots[prevIdx], xfadeBuf.data(), xfadeFrames);

                const double inv = 1.0 / static_cast<double>(xfadeFrames + 1);
                for (size_t f = 0; f < xfadeFrames; ++f)
                {
                    const double alpha = static_cast<double>(f + 1) * inv;
                    const double oneMinus = 1.0 - alpha;
                    left[f]  = static_cast<float>(oneMinus * xfadeBuf[f * 2]     + alpha * static_cast<double>(left[f]));
                    right[f] = static_cast<float>(oneMinus * xfadeBuf[f * 2 + 1] + alpha * static_cast<double>(right[f]));
                }
            }
            wasEnabledAudio = false;
            audioPrevSlot.store(-1, std::memory_order_seq_cst);
        }
        fadeActive.store(false, std::memory_order_release);
        return;
    }

    const int slotIdx = acquireAudioSlot();
    const bool justEnabled = !wasEnabledAudio;
    wasEnabledAudio = true;
    fadeActive.store(true, std::memory_order_release);

    const int prevIdx = audioPrevSlot.load(std::memory_order_relaxed);
    const bool switched = (!justEnabled && prevIdx >= 0 && prevIdx != slotIdx);

    ChainSlot& curr = slots[slotIdx];
    if (!switched && curr.bands.empty() && curr.preampLinear == 1.0)
    {
        releaseAudioSlot(slotIdx);
        return;
    }

    const size_t totalSamples = numFrames * 2;
    if (stereoBuf.size() < totalSamples)
        stereoBuf.resize(totalSamples);

    for (size_t i = 0; i < numFrames; ++i)
    {
        stereoBuf[i * 2]     = static_cast<double>(left[i]);
        stereoBuf[i * 2 + 1] = static_cast<double>(right[i]);
    }

    size_t xfadeFrames = 0;
    if (justEnabled)
    {
        xfadeFrames = std::min(numFrames, kCrossfadeFrames);
        std::memcpy(xfadeBuf.data(), stereoBuf.data(), xfadeFrames * 2 * sizeof(double));
    }
    else if (switched)
    {
        ChainSlot& prev = slots[prevIdx];
        copyMatchingStates(prev, curr);
        xfadeFrames = std::min(numFrames, kCrossfadeFrames);
        std::memcpy(xfadeBuf.data(), stereoBuf.data(), xfadeFrames * 2 * sizeof(double));
        processSlotInterleaved(prev, xfadeBuf.data(), xfadeFrames);
    }

    processSlotInterleaved(curr, stereoBuf.data(), numFrames);

    if ((justEnabled || switched) && xfadeFrames > 0)
    {
        const double inv = 1.0 / static_cast<double>(xfadeFrames + 1);
        for (size_t f = 0; f < xfadeFrames; ++f)
        {
            const double alpha = static_cast<double>(f + 1) * inv;
            const double oneMinus = 1.0 - alpha;
            const size_t idx = f * 2;
            stereoBuf[idx]     = oneMinus * xfadeBuf[idx]     + alpha * stereoBuf[idx];
            stereoBuf[idx + 1] = oneMinus * xfadeBuf[idx + 1] + alpha * stereoBuf[idx + 1];
        }
    }

    for (size_t i = 0; i < numFrames; ++i)
    {
        left[i]  = static_cast<float>(stereoBuf[i * 2]);
        right[i] = static_cast<float>(stereoBuf[i * 2 + 1]);
    }

    releaseAudioSlot(slotIdx);
}
