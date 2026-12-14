/*
 * ParametricEqProcessor implementation.
 * See ParametricEqProcessor.h for design overview.
 */

#include "ParametricEqProcessor.h"
#include <cmath>
#include <algorithm>
#include <cstring>

ParametricEqProcessor::ParametricEqProcessor()
    : enabled(false)
    , sampleRate(48000.0)
{
}

ParametricEqProcessor::~ParametricEqProcessor()
{
}

void ParametricEqProcessor::configure(double sr, const ParametricEqBandConfig* bands, size_t count, double preampDb)
{
    if (!std::isfinite(sr) || sr <= 0.0)
    {
        auto empty = std::make_shared<ChainConfig>();
        empty->preampLinear = 1.0;
        std::atomic_store(&publishedChain, std::shared_ptr<ChainConfig>(std::move(empty)));
        return;
    }

    sampleRate = sr;
    double safePreampDb = std::isfinite(preampDb) ? std::clamp(preampDb, -60.0, 24.0) : 0.0;

    // Build the new chain out-of-line, then publish it atomically. The audio
    // thread keeps a shared reference to the previous chain until its current
    // block finishes, so reconfiguring during playback is safe.
    auto next = std::make_shared<ChainConfig>();
    next->preampLinear = std::pow(10.0, safePreampDb / 20.0);
    if (!std::isfinite(next->preampLinear))
        next->preampLinear = 1.0;
    next->bands.reserve(count);

    double nyquist = sampleRate * 0.5;
    for (size_t i = 0; i < count; ++i)
    {
        const auto& cfg = bands[i];
        if (!cfg.enabled)
            continue;

        // Preamp bands are flat frequency-independent gain stages (ported
        // from EqualizerAPO's PreampFilter). They apply 10^(gain/20) to the
        // sample directly, without any biquad coloring.
        if (cfg.filterType == PEQ_PREAMP)
        {
            if (!std::isfinite(cfg.gain))
                continue;
            double preampBandDb = std::clamp(cfg.gain, -60.0, 24.0);
            BandState state;
            state.channelMode = cfg.channelMode;
            state.enabled = true;
            state.isPreamp = true;
            state.preampLinear = std::pow(10.0, preampBandDb / 20.0);
            if (!std::isfinite(state.preampLinear))
                continue;
            next->bands.push_back(std::move(state));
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

        // Cutoffs expand into a Butterworth cascade: one biquad per 12 dB/octave
        // of slope, because a single biquad rolls off at 12 dB/octave, which
        // across the audio band reads as a tilt rather than a corner. The
        // section Qs are the Butterworth values for the resulting order; the
        // band's own Q rides on the last section only, so it still adds
        // resonance at the corner (for a single section the formula returns
        // the user's Q unchanged). Clamp sectionQ to [0.1, 24.0] to avoid
        // pole blowup (~173 at 96 dB/oct + Q=24).
        int sections = 1;
        if (isCutoff)
        {
            double slope = cfg.gain < 6.0 ? 48.0 : std::clamp(cfg.gain, 6.0, 96.0);
            int stages = (int)(slope / 12.0 + 0.5);
            if (stages < 1) stages = 1;
            if (stages > 8) stages = 8;
            sections = stages;
        }
        constexpr double kPi = 3.14159265358979323846;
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
            state.channelMode = cfg.channelMode;
            state.enabled = true;
            state.isPreamp = false;
            state.preampLinear = 1.0;

            // Create biquads with Q mode (isBandwidthOrS = false); cutoffs run
            // at 0 dB because their slope lives in the number of sections.
            state.bqL = BiQuad(bqt, bandGain, freq, sampleRate, sectionQ, false);
            state.bqR = BiQuad(bqt, bandGain, freq, sampleRate, sectionQ, false);
            if (!state.bqL.hasFiniteCoefficients() || !state.bqR.hasFiniteCoefficients())
                continue;

            next->bands.push_back(std::move(state));
        }
    }

    std::atomic_store(&publishedChain, std::shared_ptr<ChainConfig>(std::move(next)));
}

void ParametricEqProcessor::setEnabled(bool en)
{
    enabled.store(en, std::memory_order_release);
}

void ParametricEqProcessor::processInterleaved(float* data, size_t numFrames)
{
    if (!enabled.load(std::memory_order_acquire) || numFrames == 0)
        return;

    std::shared_ptr<ChainConfig> chain = std::atomic_load(&publishedChain);
    if (!chain || chain->bands.empty())
        return;

    std::vector<BandState>& bandStates = chain->bands;
    const double preampLinear = chain->preampLinear;
    const bool applyPreamp = (preampLinear != 1.0);

    for (size_t i = 0; i < numFrames; ++i)
    {
        const size_t idx = i * 2;
        double sampleL = data[idx];
        double sampleR = data[idx + 1];

        if (applyPreamp)
        {
            sampleL *= preampLinear;
            sampleR *= preampLinear;
        }

        for (auto& band : bandStates)
        {
            if (!band.enabled)
                continue;

            if (band.isPreamp)
            {
                const double g = band.preampLinear;
                switch (band.channelMode)
                {
                case PEQ_CHAN_BOTH:
                    sampleL *= g;
                    sampleR *= g;
                    break;
                case PEQ_CHAN_LEFT:
                    sampleL *= g;
                    break;
                case PEQ_CHAN_RIGHT:
                    sampleR *= g;
                    break;
                }
                continue;
            }

            switch (band.channelMode)
            {
            case PEQ_CHAN_BOTH:
                sampleL = band.bqL.process(sampleL);
                sampleR = band.bqR.process(sampleR);
                break;
            case PEQ_CHAN_LEFT:
                sampleL = band.bqL.process(sampleL);
                break;
            case PEQ_CHAN_RIGHT:
                sampleR = band.bqR.process(sampleR);
                break;
            }
        }

        data[idx]     = (float)sampleL;
        data[idx + 1] = (float)sampleR;
    }

    for (auto& band : bandStates)
    {
        if (!band.enabled || band.isPreamp)
            continue;
        band.bqL.removeDenormals();
        band.bqR.removeDenormals();
    }
}

void ParametricEqProcessor::processDeinterleaved(float* left, float* right, size_t numFrames)
{
    if (!enabled.load(std::memory_order_acquire))
        return;

    // Shared reference to the published chain: a concurrent configure() may
    // swap publishedChain, but the chain held here stays alive (with its
    // biquad state) until this block ends
    std::shared_ptr<ChainConfig> chain = std::atomic_load(&publishedChain);
    if (!chain || chain->bands.empty())
        return;

    std::vector<BandState>& bandStates = chain->bands;

    // Apply preamp
    if (chain->preampLinear != 1.0)
    {
        const double preampLinear = chain->preampLinear;
        for (size_t i = 0; i < numFrames; ++i)
        {
            left[i]  = (float)(left[i]  * preampLinear);
            right[i] = (float)(right[i] * preampLinear);
        }
    }

    // Process through biquad cascade
    for (size_t i = 0; i < numFrames; ++i)
    {
        double sampleL = left[i];
        double sampleR = right[i];

        for (auto& band : bandStates)
        {
            if (!band.enabled)
                continue;

            // Preamp band: flat gain stage, no biquad processing.
            if (band.isPreamp)
            {
                const double g = band.preampLinear;
                switch (band.channelMode)
                {
                case PEQ_CHAN_BOTH:
                    sampleL *= g;
                    sampleR *= g;
                    break;
                case PEQ_CHAN_LEFT:
                    sampleL *= g;
                    break;
                case PEQ_CHAN_RIGHT:
                    sampleR *= g;
                    break;
                }
                continue;
            }

            switch (band.channelMode)
            {
            case PEQ_CHAN_BOTH:
                sampleL = band.bqL.process(sampleL);
                sampleR = band.bqR.process(sampleR);
                break;
            case PEQ_CHAN_LEFT:
                sampleL = band.bqL.process(sampleL);
                // Right channel passes through unfiltered
                break;
            case PEQ_CHAN_RIGHT:
                sampleR = band.bqR.process(sampleR);
                // Left channel passes through unfiltered
                break;
            }
        }

        left[i]  = (float)sampleL;
        right[i] = (float)sampleR;
    }

    // Denormal cleanup is block-level work. Doing it inside the sample loop
    // multiplied eight absolute-value checks by frames x bands and dominated
    // PEQ cost on power-saving cores.
    for (auto& band : bandStates)
    {
        if (!band.enabled || band.isPreamp)
            continue;
        band.bqL.removeDenormals();
        band.bqR.removeDenormals();
    }
}
