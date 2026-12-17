/*
 * ParametricEqProcessor — time-domain biquad cascade for RootlessJamesDSP.
 *
 * Uses the ported BiQuad math from EqualizerAPO with:
 *  - Lock-free 4-slot hazard buffer swap (zero allocations/free/mutex on audio thread)
 *  - Matching delay-line state preservation + 64-frame click-free crossfade on updates
 *  - Band-first ARM64 NEON float64x2_t vectorization for stereo L+R bands
 */

#pragma once

#include "BiQuad.h"
#include <array>
#include <atomic>
#include <cstddef>
#include <cstdint>
#include <mutex>
#include <vector>

// Filter type codes (match Kotlin ParametricEqFilterType enum codes)
enum ParametricEqFilterType : int
{
    PEQ_PEAKING     = 0,
    PEQ_LOW_SHELF   = 1,
    PEQ_HIGH_SHELF  = 2,
    PEQ_LOW_PASS    = 3,
    PEQ_HIGH_PASS   = 4,
    PEQ_BAND_PASS   = 5,
    PEQ_NOTCH       = 6,
    PEQ_ALL_PASS    = 7,
    PEQ_PREAMP      = 8, // Flat frequency-independent gain stage (ported PreampFilter)
};

// Channel routing modes
enum ParametricEqChannelMode : int
{
    PEQ_CHAN_BOTH  = 0, // L+R
    PEQ_CHAN_LEFT  = 1, // L only
    PEQ_CHAN_RIGHT = 2, // R only
};

// Configuration for a single band
struct ParametricEqBandConfig
{
    int filterType;       // ParametricEqFilterType
    double frequency;     // Hz
    double gain;          // dB
    double q;             // Q factor (or bandwidth/S for shelves)
    int channelMode;      // ParametricEqChannelMode
    bool enabled;
};

// Map our filter type codes to BiQuad::Type
inline BiQuad::Type toBiQuadType(int ft)
{
    switch (ft)
    {
    case PEQ_PEAKING:    return BiQuad::PEAKING;
    case PEQ_LOW_SHELF:  return BiQuad::LOW_SHELF;
    case PEQ_HIGH_SHELF: return BiQuad::HIGH_SHELF;
    case PEQ_LOW_PASS:   return BiQuad::LOW_PASS;
    case PEQ_HIGH_PASS:  return BiQuad::HIGH_PASS;
    case PEQ_BAND_PASS:  return BiQuad::BAND_PASS;
    case PEQ_NOTCH:      return BiQuad::NOTCH;
    case PEQ_ALL_PASS:   return BiQuad::ALL_PASS;
    default:             return BiQuad::PEAKING;
    }
}

class ParametricEqProcessor
{
public:
    ParametricEqProcessor();
    ~ParametricEqProcessor();

    // Reconfigure the entire band chain. Call from config thread only.
    void configure(double sampleRate, const ParametricEqBandConfig* bands, size_t count, double preampDb);

    void setEnabled(bool enabled);
    bool isEnabled() const { return enabled.load(std::memory_order_acquire); }
    bool isActive() const
    {
        return enabled.load(std::memory_order_acquire) ||
               fadeActive.load(std::memory_order_acquire);
    }

    // Process interleaved stereo float audio in-place (numFrames = stereo frames).
    void processInterleaved(float* data, size_t numFrames);

    // Process deinterleaved stereo float audio in-place.
    void processDeinterleaved(float* left, float* right, size_t numFrames);

private:
    static constexpr int kNumSlots = 4;
    static constexpr size_t kCrossfadeFrames = 64;

    struct BandState
    {
        BiQuad bqL;
        BiQuad bqR;
        int filterType = PEQ_PEAKING;
        int channelMode = PEQ_CHAN_BOTH;
        double frequency = 0.0;
        bool enabled = true;
        bool isPreamp = false;
        double preampLinear = 1.0;
    };

    struct ChainSlot
    {
        std::vector<BandState> bands;
        double preampLinear = 1.0;
    };

    // 4-slot lock-free triple/hazard buffer: at most 3 slots are ever pinned
    // (publishedSlot, audioActiveSlot, audioPrevSlot), so configMutex writers
    // always find a disjoint 4th slot without touching RT-thread state or freeing memory.
    ChainSlot slots[kNumSlots];
    std::atomic<int> publishedSlot{0};
    std::atomic<int> audioActiveSlot{-1};
    std::atomic<int> audioPrevSlot{-1};
    std::mutex configMutex;

    std::atomic<bool> enabled{false};
    std::atomic<bool> fadeActive{false};
    bool wasEnabledAudio{false}; // audio thread only
    double sampleRate{48000.0}; // config thread only

    // Audio-thread-only scratch buffers (pre-allocated in constructor)
    std::vector<double> stereoBuf;
    std::array<double, kCrossfadeFrames * 2> xfadeBuf{};

    void copyMatchingStates(const ChainSlot& prevSlot, ChainSlot& currSlot);
    void processSlotInterleaved(ChainSlot& slot, double* buf, size_t numFrames);
    int acquireAudioSlot();
    void releaseAudioSlot(int slotIdx);
};
