#ifndef DSPHOST_H
#define DSPHOST_H

#include <atomic>
#include <cstdint>
#include <jni.h>
#include <mutex>
#include <vector>

#include <Effects/dynamicEq.h>
#include <Effects/lufs_normalizer.h>
#include <Effects/fet_compressor.h>
#include <Effects/viper_clarity.h>
#include <Effects/field_surround.h>
#include <Effects/viper_agc.h>
#include <Effects/cure.h>
#include <Effects/tape.h>

// Forward declaration (opaque pointer for C interop)
class ParametricEqProcessor;
class LoudnessCorrectionProcessor;

typedef struct
{
    void* dsp;
    JavaVM* vm;
    jobject callbackInterface;
    jmethodID callbackOnLiveprogOutput;
    jmethodID callbackOnLiveprogExec;
    jmethodID callbackOnLiveprogResult;
    jmethodID callbackOnVdcParseError;
    ParametricEqProcessor* parametricEq;
    // Lazily allocated on first enable via lazyInitMutex + release/acquire atomics
    // so unused effects consume zero heap memory and zero audio-thread overhead.
    std::mutex lazyInitMutex;
    std::mutex convolverConfigMutex;
    std::atomic<LoudnessCorrectionProcessor*> loudnessCorrection{nullptr};
    std::atomic<dynamicEq_t*> dynamicEq{nullptr};
    std::atomic<lufs_normalizer_t*> lufsNormalizer{nullptr};
    std::atomic<fet_compressor_t*> fetCompressor{nullptr};
    std::atomic<viper_clarity_t*> viperClarity{nullptr};
    std::atomic<field_surround_t*> fieldSurround{nullptr};
    std::atomic<viper_agc_t*> viperAgc{nullptr};
    std::atomic<cure_t*> cure{nullptr};
    std::atomic<tape_t*> tape{nullptr};
    // Lock-free linear gains applied with a 64-frame click-free ramp on the
    // audio thread (unified preamp at the front of the float pipeline and
    // smooth volume at the end of the float chain before clamping).
    std::atomic<float> unifiedPreampLinear;
    float currentPreampLinear;
    std::atomic<float> smoothVolumeLinear;
    float currentSmoothVolumeLinear;
    uint32_t ditherState;
    // Audio-thread-only conversion scratch. Retained across blocks to avoid
    // allocator work and zero-initialisation in the PCM16 real-time path.
    std::vector<float> pcm16Scratch;
    int configuredBlockSize;
} JamesDspWrapper;

/* C interop function */
static void receiveLiveprogStdOut(const char* buffer, void* userData);

#endif // DSPHOST_H
