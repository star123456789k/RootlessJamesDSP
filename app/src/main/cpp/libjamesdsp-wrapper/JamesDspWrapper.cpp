#include <android/log.h>

#define TAG "JamesDspWrapper_JNI"
#include <Log.h>

#include <algorithm>
#include <cmath>
#include <cstring>
#include <string>
#include <jni.h>
#include <vector>
#if defined(__aarch64__) || defined(__ARM_NEON)
#include <arm_neon.h>
#endif

#include "JamesDspWrapper.h"
#include "JArrayList.h"
#include "EelVmVariable.h"
#include "biquad/ParametricEqProcessor.h"
#include "loudness/LoudnessCorrectionProcessor.h"

extern "C" {
#include "../EELStdOutExtension.h"
#include <jdsp_header.h>
extern char benchmarkEnable;
extern char benchmarkCompletionFlag;
extern double convbench_c0[MAX_BENCHMARK];
extern double convbench_c1[MAX_BENCHMARK];
}

static constexpr double kDefaultConvBenchC0[MAX_BENCHMARK] = {
    2.4999999e-05, 4.9999999e-05, 9.9999997e-05, 0.0002, 0.0005,
    0.001, 0.0021, 0.0057, 0.0126, 0.0293
};
static constexpr double kDefaultConvBenchC1[MAX_BENCHMARK] = {
    3.1249999e-06, 6.2499998e-06, 1.2500000e-05, 2.4999999e-05, 4.9999999e-05,
    9.9999997e-05, 0.0002, 0.0004, 0.0009, 0.0019
};

// C interop
inline JamesDSPLib* cast(void* raw){
    if(raw == nullptr)
    {
        LOGE("JamesDspWrapper::cast: JamesDSPLib pointer is NULL")
    }
    return static_cast<JamesDSPLib*>(raw);
}

inline JamesDspWrapper* castWrapper(jlong raw){
    if(raw == 0)
    {
        LOGE("JamesDspWrapper::castWrapper: JamesDspWrapper pointer is NULL")
    }
    return reinterpret_cast<JamesDspWrapper*>(raw);
}

#define RETURN_IF_NULL(name, retval) \
    if(name == nullptr)      \
        return retval;

#define DECLARE_WRAPPER(retval) \
     if(self == 0L) \
        return retval; \
     auto* wrapper = castWrapper(self); \
     RETURN_IF_NULL(wrapper, retval)

#define DECLARE_DSP(retval) \
    DECLARE_WRAPPER(retval) \
    auto* dsp = cast(wrapper->dsp); \
    RETURN_IF_NULL(dsp, retval)

#define DECLARE_WRAPPER_V DECLARE_WRAPPER()
#define DECLARE_DSP_V DECLARE_DSP()
#define DECLARE_WRAPPER_B DECLARE_WRAPPER(false)
#define DECLARE_DSP_B DECLARE_DSP(false)

inline int32_t arySearch(int32_t *array, int32_t N, int32_t x)
{
    for (int32_t i = 0; i < N; i++)
    {
        if (array[i] == x)
            return i;
    }
    return -1;
}

#define FLOIDX 20000
/*inline void* GetStringForIndex(eel_string_context_state *st, float val, int32_t write)
{
    auto castedValue = (int32_t)(val + 0.5f);
    if (castedValue < FLOIDX)
        return nullptr;
    int32_t idx = arySearch(st->map, st->slot, castedValue);
    if (idx < 0)
        return nullptr;
    if (!write)
    {
        s_str *tmp = &st->m_literal_strings[idx];
        const char *s = s_str_c_str(tmp);
        return (void*)s;
    }
    else
        return (void*)&st->m_literal_strings[idx];
}*/

extern "C" JNIEXPORT jlong JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_alloc(JNIEnv *env, jobject obj, jobject callback, jint initialBlockSize)
{
    auto* self = new JamesDspWrapper();
    self->callbackInterface = env->NewGlobalRef(callback);
    /* BUG-07: store the JavaVM, not this thread's JNIEnv*. The stdout
     * callback fires on whatever thread executes the EEL code (often the
     * audio thread), where no JNIEnv exists; it must attach on demand. */
    env->GetJavaVM(&self->vm);
    self->parametricEq = new ParametricEqProcessor();
    // Secondary post-chain processors remain nullptr until first enabled.

    jclass callbackClass = env->GetObjectClass(callback);
    if (callbackClass == nullptr)
    {
        LOGE("JamesDspWrapper::ctor: Cannot find callback class");
        delete self;
        return 0;
    }
    else
    {
        self->callbackOnLiveprogOutput = env->GetMethodID(callbackClass, "onLiveprogOutput",
                                                      "(Ljava/lang/String;)V");
        self->callbackOnLiveprogExec = env->GetMethodID(callbackClass, "onLiveprogExec",
                                                    "(Ljava/lang/String;)V");
        self->callbackOnLiveprogResult = env->GetMethodID(callbackClass, "onLiveprogResult",
                                                          "(ILjava/lang/String;Ljava/lang/String;)V");
        self->callbackOnVdcParseError = env->GetMethodID(callbackClass, "onVdcParseError",
                                                          "()V");
        if (self->callbackOnLiveprogOutput == nullptr || self->callbackOnLiveprogExec == nullptr ||
            self->callbackOnLiveprogResult == nullptr || self->callbackOnVdcParseError == nullptr)
        {
            LOGE("JamesDspWrapper::ctor: Cannot find callback method");
            delete self;
            return 0;
        }
    }


    auto* _dsp = (JamesDSPLib*)malloc(sizeof(JamesDSPLib));
    if(!_dsp)
    {
        LOGE("JamesDspWrapper::ctor: Failed to allocate memory for libjamesdsp class object");
        delete self;
        return 1;
    }
    memset(_dsp, 0, sizeof(JamesDSPLib));

    int safeBlockSize = std::clamp<int>(initialBlockSize, 128, 16384);
    JamesDSPEnsureGlobalMemoryAllocated();
    JamesDSPInit(_dsp, safeBlockSize, 48000);

    if(!JamesDSPGetMutexStatus(_dsp))
    {
        LOGE("JamesDspWrapper::ctor: JamesDSPGetMutexStatus returned false. "
                    "Cannot run safely in multi-threaded environment.");
        JamesDSPFree(_dsp);
        free(_dsp);
        delete self;
        return 2;
    }

    // JLimiter and core postGain/smoothVolumeGain are bypassed in the Rootless
    // pipeline: unified preamp and smooth volume run inside this wrapper's
    // float pipeline with lock-free atomic updates and headroom guarantees.
    JamesDSPSetOutputControlEnabled(_dsp, 0);
    JamesDSPSetPostGain(_dsp, 0.0);
    JamesDSPSetSmoothVolumeGain(_dsp, 0.0);

    self->unifiedPreampLinear.store(1.0f, std::memory_order_relaxed);
    self->currentPreampLinear = 1.0f;
    self->smoothVolumeLinear.store(1.0f, std::memory_order_relaxed);
    self->currentSmoothVolumeLinear = 1.0f;
    self->ditherState = 0x12345678u;
    self->pcm16Scratch.reserve(16384);
    self->configuredBlockSize = safeBlockSize;
    self->dsp = _dsp;

    LOGD("JamesDspWrapper::ctor: memory allocated at %lx", (long)self);
    return (long)self;
}

extern "C" JNIEXPORT void JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_free(JNIEnv *env, jobject obj, jlong self)
{
    DECLARE_DSP_V

    LOGD("JamesDspWrapper::dtor: freeing memory allocated at %lx", (long)self);

    clearStdOutHandlerIfOwner(wrapper);

    JamesDSPFree(dsp);
    free(dsp);
    wrapper->dsp = nullptr;

    delete wrapper->parametricEq;
    wrapper->parametricEq = nullptr;

    if (auto* loudness = wrapper->loudnessCorrection.exchange(nullptr, std::memory_order_acq_rel))
        delete loudness;

    if (auto* dynEq = wrapper->dynamicEq.exchange(nullptr, std::memory_order_acq_rel))
    {
        dynamicEq_destroy(dynEq);
        delete dynEq;
    }

    if (auto* lufs = wrapper->lufsNormalizer.exchange(nullptr, std::memory_order_acq_rel))
        delete lufs;

    if (auto* fet = wrapper->fetCompressor.exchange(nullptr, std::memory_order_acq_rel))
        delete fet;

    if (auto* clarity = wrapper->viperClarity.exchange(nullptr, std::memory_order_acq_rel))
        delete clarity;

    if (auto* field = wrapper->fieldSurround.exchange(nullptr, std::memory_order_acq_rel))
        delete field;

    if (auto* agc = wrapper->viperAgc.exchange(nullptr, std::memory_order_acq_rel))
        delete agc;

    if (auto* cure = wrapper->cure.exchange(nullptr, std::memory_order_acq_rel))
        delete cure;

    if (auto* tape = wrapper->tape.exchange(nullptr, std::memory_order_acq_rel))
        delete tape;

    // Global lookup tables (including libsamplerate gbl_coeff) are initialized once
    // per process via JamesDSPEnsureGlobalMemoryAllocated() so handle swaps in
    // resetForPipelineStart() and offline JdspImpResToolbox resampling never see NULL tables.

    env->DeleteGlobalRef(wrapper->callbackInterface);
    delete wrapper;

    LOGD("JamesDspWrapper::dtor: memory freed");
}

extern "C" JNIEXPORT jint JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_getBenchmarkSize(JNIEnv *env, jobject obj) {
    return MAX_BENCHMARK;
}

extern "C" JNIEXPORT void JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_runBenchmark(JNIEnv *env, jobject obj, jdoubleArray jc0, jdoubleArray jc1)
{
    LOGD("JamesDspWrapper::runBenchmark: started");
    if (jc0 == nullptr || jc1 == nullptr ||
        env->GetArrayLength(jc0) < MAX_BENCHMARK || env->GetArrayLength(jc1) < MAX_BENCHMARK)
    {
        LOGE("JamesDspWrapper::runBenchmark: invalid output arrays");
        return;
    }

    auto c0 = env->GetDoubleArrayElements(jc0, nullptr);
    auto c1 = env->GetDoubleArrayElements(jc1, nullptr);
    if (c0 == nullptr || c1 == nullptr)
    {
        if (c0 != nullptr) env->ReleaseDoubleArrayElements(jc0, c0, JNI_ABORT);
        if (c1 != nullptr) env->ReleaseDoubleArrayElements(jc1, c1, JNI_ABORT);
        return;
    }

    double prevC1[MAX_BENCHMARK];
    std::memcpy(prevC1, convbench_c1, sizeof(prevC1));

    JamesDSP_Start_benchmark();
    JamesDSP_Save_benchmark(c0, c1);

    // Fix upstream jdspController.c bug where _c0[s] = tau_1 - old_convbench_c1[s]
    // instead of the newly measured _c1[s], which produces negative _c0 on fast CPUs.
    for (int s = 0; s < MAX_BENCHMARK; ++s)
    {
        double measuredC1 = (std::isfinite(c1[s]) && c1[s] > 0.0) ? c1[s] : kDefaultConvBenchC1[s];
        double tau1 = c0[s] + prevC1[s];
        double fixedC0 = tau1 - measuredC1;
        c1[s] = measuredC1;
        c0[s] = (std::isfinite(fixedC0) && fixedC0 > 0.0) ? fixedC0 : kDefaultConvBenchC0[s];
    }
    std::memcpy(convbench_c0, c0, sizeof(convbench_c0));
    std::memcpy(convbench_c1, c1, sizeof(convbench_c1));
    // Keep mid-stream audio-thread JamesDSPRefreshConvolutions disabled;
    // selectConvPartitions() reads convbench_c0/c1 directly when loading convolvers.
    benchmarkCompletionFlag = 0;
    benchmarkEnable = 0;

    env->ReleaseDoubleArrayElements(jc0, c0, 0);
    env->ReleaseDoubleArrayElements(jc1, c1, 0);
}

extern "C" JNIEXPORT void JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_loadBenchmark(JNIEnv *env, jobject obj, jdoubleArray jc0, jdoubleArray jc1)
{
    LOGD("JamesDspWrapper::loadBenchmark: loading data");
    if (jc0 == nullptr || jc1 == nullptr ||
        env->GetArrayLength(jc0) < MAX_BENCHMARK || env->GetArrayLength(jc1) < MAX_BENCHMARK)
    {
        LOGE("JamesDspWrapper::loadBenchmark: invalid benchmark arrays");
        return;
    }

    auto c0 = env->GetDoubleArrayElements(jc0, nullptr);
    auto c1 = env->GetDoubleArrayElements(jc1, nullptr);
    if (c0 == nullptr || c1 == nullptr)
    {
        if (c0 != nullptr) env->ReleaseDoubleArrayElements(jc0, c0, JNI_ABORT);
        if (c1 != nullptr) env->ReleaseDoubleArrayElements(jc1, c1, JNI_ABORT);
        return;
    }

    double sanitizedC0[MAX_BENCHMARK];
    double sanitizedC1[MAX_BENCHMARK];
    for (int s = 0; s < MAX_BENCHMARK; ++s)
    {
        sanitizedC0[s] = (std::isfinite(c0[s]) && c0[s] > 0.0) ? c0[s] : kDefaultConvBenchC0[s];
        sanitizedC1[s] = (std::isfinite(c1[s]) && c1[s] > 0.0) ? c1[s] : kDefaultConvBenchC1[s];
    }
    std::memcpy(convbench_c0, sanitizedC0, sizeof(convbench_c0));
    std::memcpy(convbench_c1, sanitizedC1, sizeof(convbench_c1));
    benchmarkCompletionFlag = 0;
    benchmarkEnable = 0;

    env->ReleaseDoubleArrayElements(jc0, c0, JNI_ABORT);
    env->ReleaseDoubleArrayElements(jc1, c1, JNI_ABORT);
}

extern "C" JNIEXPORT void JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_clearBenchmark(JNIEnv *env, jobject obj)
{
    LOGD("JamesDspWrapper::clearBenchmark: restoring default partition timing model");
    std::memcpy(convbench_c0, kDefaultConvBenchC0, sizeof(convbench_c0));
    std::memcpy(convbench_c1, kDefaultConvBenchC1, sizeof(convbench_c1));
    benchmarkCompletionFlag = 0;
    benchmarkEnable = 0;
}

extern "C"
JNIEXPORT void JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setSamplingRate(JNIEnv *env,
                                                                                 jobject obj,
                                                                                 jlong self,
                                                                                 jfloat sample_rate,
                                                                                 jboolean force_refresh)
{
    DECLARE_DSP_V
    JamesDSPSetSampleRate(dsp, sample_rate, force_refresh);
}


extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_isHandleValid(JNIEnv *env, jobject obj, jlong self)
{
    DECLARE_DSP_B // This macro returns false if the DSP object can't be accessed
    return true;
}

template <typename T, typename InitFn>
static T* getOrInitProcessor(std::mutex& mu, std::atomic<T*>& slot, InitFn&& initFn)
{
    T* ptr = slot.load(std::memory_order_acquire);
    if (ptr != nullptr)
        return ptr;
    std::lock_guard<std::mutex> lock(mu);
    ptr = slot.load(std::memory_order_relaxed);
    if (ptr == nullptr)
    {
        ptr = new T();
        initFn(ptr);
        slot.store(ptr, std::memory_order_release);
    }
    return ptr;
}

/* ViPER extras post-chain in the ViPER4Android relative order (FET comp ->
 * Cure -> Field Surround -> Clarity -> AGC), before loudness/LUFS. Each
 * stage bypasses itself when disabled or lazily unallocated. */
static bool extrasActive(const JamesDspWrapper* wrapper)
{
    auto* fet = wrapper->fetCompressor.load(std::memory_order_acquire);
    auto* cure = wrapper->cure.load(std::memory_order_acquire);
    auto* field = wrapper->fieldSurround.load(std::memory_order_acquire);
    auto* clarity = wrapper->viperClarity.load(std::memory_order_acquire);
    auto* agc = wrapper->viperAgc.load(std::memory_order_acquire);
    return (fet && fet->enabled) ||
           (cure && cure->enabled) ||
           (field && field->enabled) ||
           (clarity && clarity->enabled) ||
           (agc && agc->enabled);
}

static void extrasProcess(const JamesDspWrapper* wrapper, float* data, size_t frames)
{
    if (auto* fet = wrapper->fetCompressor.load(std::memory_order_acquire); fet && fet->enabled)
        fet_compressor_process_interleaved(fet, data, frames);
    if (auto* cure = wrapper->cure.load(std::memory_order_acquire); cure && cure->enabled)
        cure_process_interleaved(cure, data, frames);
    if (auto* field = wrapper->fieldSurround.load(std::memory_order_acquire); field && field->enabled)
        field_surround_process_interleaved(field, data, frames);
    if (auto* clarity = wrapper->viperClarity.load(std::memory_order_acquire); clarity && clarity->enabled)
        viper_clarity_process_interleaved(clarity, data, frames);
    if (auto* agc = wrapper->viperAgc.load(std::memory_order_acquire); agc && agc->enabled)
        viper_agc_process_interleaved(agc, data, frames);
}

static inline void scaleFloatArrayInplace(float* data, size_t start, size_t total, float gain)
{
    size_t i = start;
#if defined(__aarch64__) || defined(__ARM_NEON)
    const float32x4_t vg = vdupq_n_f32(gain);
    for (; i + 8 <= total; i += 8)
    {
        float32x4_t v0 = vld1q_f32(data + i);
        float32x4_t v1 = vld1q_f32(data + i + 4);
        vst1q_f32(data + i, vmulq_f32(v0, vg));
        vst1q_f32(data + i + 4, vmulq_f32(v1, vg));
    }
    for (; i + 4 <= total; i += 4)
        vst1q_f32(data + i, vmulq_f32(vld1q_f32(data + i), vg));
#endif
    for (; i < total; ++i)
        data[i] *= gain;
}

static void applyRampedGainInterleaved(float* data, size_t frames, float targetGain, float& currentGain)
{
    if (frames == 0)
        return;

    if (std::fabs(targetGain - currentGain) <= 1e-6f)
    {
        currentGain = targetGain;
        if (std::fabs(targetGain - 1.0f) <= 1e-6f)
            return;
        scaleFloatArrayInplace(data, 0, frames * 2, targetGain);
        return;
    }

    const size_t rampFrames = std::min<size_t>(frames, 64);
    const float startGain = currentGain;
    const float invRamp = 1.0f / static_cast<float>(rampFrames);
    for (size_t f = 0; f < rampFrames; ++f)
    {
        const float t = static_cast<float>(f + 1) * invRamp;
        const float g = startGain + (targetGain - startGain) * t;
        const size_t idx = f * 2;
        data[idx] *= g;
        data[idx + 1] *= g;
    }
    currentGain = targetGain;

    if (rampFrames < frames && std::fabs(targetGain - 1.0f) > 1e-6f)
        scaleFloatArrayInplace(data, rampFrames * 2, frames * 2, targetGain);
}

static void processPostChain(JamesDspWrapper* wrapper, float* data, size_t frames)
{
    if (wrapper->parametricEq && wrapper->parametricEq->isActive())
        wrapper->parametricEq->processInterleaved(data, frames);

    if (auto* dynEq = wrapper->dynamicEq.load(std::memory_order_acquire);
        dynEq && dynamicEq_is_active(dynEq))
        dynamicEq_process_interleaved(dynEq, data, frames);

    if (extrasActive(wrapper))
        extrasProcess(wrapper, data, frames);

    /* Tape is called while enabled and while draining its fade-out. */
    if (auto* tape = wrapper->tape.load(std::memory_order_acquire);
        tape && tape_is_active(tape))
        tape_process_interleaved(tape, data, frames);

    if (auto* loudness = wrapper->loudnessCorrection.load(std::memory_order_acquire);
        loudness && loudness->isEnabled())
        loudness->processInterleaved(data, frames);

    if (auto* lufs = wrapper->lufsNormalizer.load(std::memory_order_acquire);
        lufs && lufs->enabled)
        lufs_normalizer_process_interleaved(lufs, data, frames);
}

// Note: Float sanitization & non-finite blowup detection happen once on the Kotlin
// capture loop right after processFloat() via AudioOutputGuard.sanitizeFloatBlock(),
// and inside processInt16() returning nonFiniteCount for PcmShort.

extern "C"
JNIEXPORT jint JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_processInt16(JNIEnv *env, jobject obj, jlong self, jshortArray inputObj, jshortArray outputObj, jint offset, jint size)
{
    DECLARE_DSP(0)

    if(inputObj == nullptr || outputObj == nullptr)
        return 0;
    if(offset < 0)
        offset = 0;
    const jsize inputArrayLength = env->GetArrayLength(inputObj);
    const jsize outputArrayLength = env->GetArrayLength(outputObj);
    const jsize inputLength = size < 0 ? inputArrayLength - offset : size;
    if(offset > inputArrayLength || inputLength < 2 || (inputLength & 1) != 0 ||
       inputLength > inputArrayLength - offset || outputArrayLength < inputLength)
        return 0;

    const size_t frames = static_cast<size_t>(inputLength) / 2;
    const size_t samples = frames * 2;
    if (wrapper->pcm16Scratch.size() < samples)
        wrapper->pcm16Scratch.resize(samples);
    float* tmp = wrapper->pcm16Scratch.data();

    const bool sameObj = env->IsSameObject(inputObj, outputObj);
    jshort* input = env->GetShortArrayElements(inputObj, nullptr);
    if (input == nullptr)
        return 0;
    jshort* output = sameObj ? input : env->GetShortArrayElements(outputObj, nullptr);
    if (!sameObj && output == nullptr)
    {
        env->ReleaseShortArrayElements(inputObj, input, JNI_ABORT);
        return 0;
    }

    const jshort* inPtr = input + offset;
    jshort* outPtr = sameObj ? (input + offset) : output;

    for (size_t i = 0; i < samples; ++i)
        tmp[i] = static_cast<float>(inPtr[i]) / 32768.0f;

    // Unified single float pipeline: front-end preamp -> core DSP -> post-chain -> smooth volume -> clamp/quantize.
    applyRampedGainInterleaved(
        tmp, frames,
        wrapper->unifiedPreampLinear.load(std::memory_order_acquire),
        wrapper->currentPreampLinear
    );
    dsp->processFloatMultiplexd(dsp, tmp, tmp, frames);
    processPostChain(wrapper, tmp, frames);
    applyRampedGainInterleaved(
        tmp, frames,
        wrapper->smoothVolumeLinear.load(std::memory_order_acquire),
        wrapper->currentSmoothVolumeLinear
    );

    bool blockSilent = true;
    for (size_t i = 0; i < samples; ++i)
    {
        float s = tmp[i];
        if (!std::isfinite(s) || std::fabs(s) > 1e-7f)
        {
            blockSilent = false;
            break;
        }
    }

    uint32_t ditherSeed = wrapper->ditherState ? wrapper->ditherState : 0x12345678u;
    auto nextUniformHalf = [&ditherSeed]() -> float {
        ditherSeed ^= ditherSeed << 13;
        ditherSeed ^= ditherSeed >> 17;
        ditherSeed ^= ditherSeed << 5;
        return static_cast<float>(ditherSeed) * (1.0f / 4294967296.0f) - 0.5f;
    };

    jint nonFiniteCount = 0;
    for (size_t i = 0; i < samples; ++i)
    {
        float s = tmp[i];
        if (!std::isfinite(s))
        {
            nonFiniteCount++;
            outPtr[i] = 0;
            continue;
        }
        if (blockSilent)
        {
            outPtr[i] = 0;
            continue;
        }
        // 1-LSB triangular PDF (TPDF) dither before PCM16 rounding (skipped on digital silence)
        float dither = nextUniformHalf() + nextUniformHalf();
        float clamped = std::clamp(s, -1.0f, 1.0f);
        long rounded = std::lrintf(clamped * 32768.0f + dither);
        if (rounded > 32767L) rounded = 32767L;
        if (rounded < -32768L) rounded = -32768L;
        outPtr[i] = static_cast<jshort>(rounded);
    }
    wrapper->ditherState = ditherSeed;

    if (sameObj)
    {
        env->ReleaseShortArrayElements(inputObj, input, 0);
    }
    else
    {
        env->ReleaseShortArrayElements(inputObj, input, JNI_ABORT);
        env->ReleaseShortArrayElements(outputObj, output, 0);
    }
    return nonFiniteCount;
}

extern "C"
JNIEXPORT void JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_processInt32(JNIEnv *env, jobject obj, jlong self, jintArray inputObj, jintArray outputObj, jint offset, jint size)
{
    DECLARE_DSP_V

    if(inputObj == nullptr || outputObj == nullptr)
        return;
    if(offset < 0)
        offset = 0;
    const jsize inputArrayLength = env->GetArrayLength(inputObj);
    const jsize outputArrayLength = env->GetArrayLength(outputObj);
    const jsize inputLength = size < 0 ? inputArrayLength - offset : size;
    if(offset > inputArrayLength || inputLength < 2 || (inputLength & 1) != 0 ||
       inputLength > inputArrayLength - offset || outputArrayLength < inputLength)
        return;

    if (env->IsSameObject(inputObj, outputObj))
    {
        auto input = env->GetIntArrayElements(inputObj, nullptr);
        if(input == nullptr)
            return;
        dsp->processInt32Multiplexd(dsp, input + offset, input + offset, inputLength / 2);
        env->ReleaseIntArrayElements(inputObj, input, 0);
        return;
    }

    auto input = env->GetIntArrayElements(inputObj, nullptr);
    auto output = env->GetIntArrayElements(outputObj, nullptr);
    if(input == nullptr || output == nullptr)
    {
        if(input != nullptr) env->ReleaseIntArrayElements(inputObj, input, JNI_ABORT);
        if(output != nullptr) env->ReleaseIntArrayElements(outputObj, output, JNI_ABORT);
        return;
    }
    dsp->processInt32Multiplexd(dsp, input + offset, output, inputLength / 2);
    env->ReleaseIntArrayElements(inputObj, input, JNI_ABORT);
    env->ReleaseIntArrayElements(outputObj, output, 0);
}

extern "C"
JNIEXPORT jbooleanArray JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_processInt24Packed(JNIEnv *env, jobject obj, jlong self, jbooleanArray inputObj)
{
    /* We need to use jbooleanArray (= unsigned 8-bit) instead of jbyteArray (= signed 8-bit) here! */

    // Return inputObj if DECLARE failed
    DECLARE_DSP(inputObj)

    auto inputLength = env->GetArrayLength(inputObj);
    /* BUG-12: the multiplexed PCM24 entry point takes a FRAME count.
     * Interleaved stereo packed PCM24 = 3 bytes per sample x 2 channels
     * = 6 bytes per frame; the previous inputLength/2 tripled it. */
    if (inputLength < 6 || (inputLength % 6) != 0)
    {
        LOGE("JamesDspWrapper::processInt24Packed: length %d is not a whole number of stereo frames", (int)inputLength);
        return inputObj;
    }
    auto outputObj = env->NewBooleanArray(inputLength);
    if (outputObj == nullptr)
        return nullptr;

    auto input = env->GetBooleanArrayElements(inputObj, nullptr);
    if (input == nullptr)
        return outputObj;
    auto output = env->GetBooleanArrayElements(outputObj, nullptr);
    if (output == nullptr)
    {
        env->ReleaseBooleanArrayElements(inputObj, input, JNI_ABORT);
        return outputObj;
    }
    dsp->processInt24PackedMultiplexd(dsp, input, output, inputLength / 6);
    env->ReleaseBooleanArrayElements(inputObj, input, JNI_ABORT);
    env->ReleaseBooleanArrayElements(outputObj, output, 0);
    return outputObj;
}

extern "C"
JNIEXPORT jintArray JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_processInt8U24(JNIEnv *env, jobject obj, jlong self, jintArray inputObj)
{
    // Return inputObj if DECLARE failed
    DECLARE_DSP(inputObj)

    auto inputLength = env->GetArrayLength(inputObj);
    auto outputObj = env->NewIntArray(inputLength);

    auto input = env->GetIntArrayElements(inputObj, nullptr);
    auto output = env->GetIntArrayElements(outputObj, nullptr);
    dsp->processInt8_24Multiplexd(dsp, input, output, inputLength / 2);
    env->ReleaseIntArrayElements(inputObj, input, JNI_ABORT);
    env->ReleaseIntArrayElements(outputObj, output, 0);
    return outputObj;
}

extern "C"
JNIEXPORT void JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_processFloat(JNIEnv *env, jobject obj, jlong self, jfloatArray inputObj, jfloatArray outputObj, jint offset, jint size)
{
    DECLARE_DSP_V

    if(inputObj == nullptr || outputObj == nullptr)
        return;
    if(offset < 0)
        offset = 0;
    const jsize inputArrayLength = env->GetArrayLength(inputObj);
    const jsize outputArrayLength = env->GetArrayLength(outputObj);
    const jsize inputLength = size < 0 ? inputArrayLength - offset : size;
    if(offset > inputArrayLength || inputLength < 2 || (inputLength & 1) != 0 ||
       inputLength > inputArrayLength - offset || outputArrayLength < inputLength)
        return;

    const size_t frames = static_cast<size_t>(inputLength) / 2;

    if (env->IsSameObject(inputObj, outputObj))
    {
        auto input = env->GetFloatArrayElements(inputObj, nullptr);
        if(input == nullptr)
            return;

        float* buf = input + offset;
        applyRampedGainInterleaved(
            buf, frames,
            wrapper->unifiedPreampLinear.load(std::memory_order_acquire),
            wrapper->currentPreampLinear
        );
        dsp->processFloatMultiplexd(dsp, buf, buf, frames);
        processPostChain(wrapper, buf, frames);
        applyRampedGainInterleaved(
            buf, frames,
            wrapper->smoothVolumeLinear.load(std::memory_order_acquire),
            wrapper->currentSmoothVolumeLinear
        );

        env->ReleaseFloatArrayElements(inputObj, input, 0);
        return;
    }

    auto input = env->GetFloatArrayElements(inputObj, nullptr);
    auto output = env->GetFloatArrayElements(outputObj, nullptr);
    if(input == nullptr || output == nullptr)
    {
        if(input != nullptr) env->ReleaseFloatArrayElements(inputObj, input, JNI_ABORT);
        if(output != nullptr) env->ReleaseFloatArrayElements(outputObj, output, JNI_ABORT);
        return;
    }

    std::memcpy(output, input + offset, frames * 2 * sizeof(float));
    applyRampedGainInterleaved(
        output, frames,
        wrapper->unifiedPreampLinear.load(std::memory_order_acquire),
        wrapper->currentPreampLinear
    );
    dsp->processFloatMultiplexd(dsp, output, output, frames);
    processPostChain(wrapper, output, frames);
    applyRampedGainInterleaved(
        output, frames,
        wrapper->smoothVolumeLinear.load(std::memory_order_acquire),
        wrapper->currentSmoothVolumeLinear
    );

    env->ReleaseFloatArrayElements(inputObj, input, JNI_ABORT);
    env->ReleaseFloatArrayElements(outputObj, output, 0);
}

extern "C"
JNIEXPORT jint JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_processFloatDirect(
    JNIEnv *env, jobject obj, jlong self, jobject directBuffer, jint byteOffset, jint frameCount)
{
    DECLARE_DSP(0)
    if (directBuffer == nullptr || byteOffset < 0 || frameCount <= 0)
        return 0;

    auto* base = static_cast<uint8_t*>(env->GetDirectBufferAddress(directBuffer));
    const jlong capacity = env->GetDirectBufferCapacity(directBuffer);
    const size_t frames = static_cast<size_t>(frameCount);
    const size_t samples = frames * 2;
    const size_t bytesNeeded = samples * sizeof(float);
    if (base == nullptr || capacity <= 0 ||
        static_cast<size_t>(byteOffset) > static_cast<size_t>(capacity) ||
        bytesNeeded > static_cast<size_t>(capacity) - static_cast<size_t>(byteOffset) ||
        (static_cast<size_t>(byteOffset) % alignof(float)) != 0)
    {
        return 0;
    }

    float* buf = reinterpret_cast<float*>(base + byteOffset);

    applyRampedGainInterleaved(
        buf, frames,
        wrapper->unifiedPreampLinear.load(std::memory_order_acquire),
        wrapper->currentPreampLinear
    );
    dsp->processFloatMultiplexd(dsp, buf, buf, frames);
    processPostChain(wrapper, buf, frames);
    applyRampedGainInterleaved(
        buf, frames,
        wrapper->smoothVolumeLinear.load(std::memory_order_acquire),
        wrapper->currentSmoothVolumeLinear
    );

    jint nonFiniteCount = 0;
    size_t i = 0;
#if defined(__aarch64__) || defined(__ARM_NEON)
    const uint32x4_t vExpMask = vdupq_n_u32(0x7F800000u);
    const float32x4_t vOne = vdupq_n_f32(1.0f);
    const float32x4_t vNegOne = vdupq_n_f32(-1.0f);
    for (; i + 4 <= samples; i += 4)
    {
        float32x4_t v = vld1q_f32(buf + i);
        uint32x4_t bad = vceqq_u32(vandq_u32(vreinterpretq_u32_f32(v), vExpMask), vExpMask);
        uint32x2_t badOr = vorr_u32(vget_low_u32(bad), vget_high_u32(bad));
        if ((vget_lane_u32(badOr, 0) | vget_lane_u32(badOr, 1)) == 0u)
        {
            vst1q_f32(buf + i, vmaxq_f32(vminq_f32(v, vOne), vNegOne));
        }
        else
        {
            for (size_t k = 0; k < 4; ++k)
            {
                float s = buf[i + k];
                if (!std::isfinite(s))
                {
                    buf[i + k] = 0.0f;
                    nonFiniteCount++;
                }
                else if (s > 1.0f)
                {
                    buf[i + k] = 1.0f;
                }
                else if (s < -1.0f)
                {
                    buf[i + k] = -1.0f;
                }
            }
        }
    }
#endif
    for (; i < samples; ++i)
    {
        float s = buf[i];
        if (!std::isfinite(s))
        {
            buf[i] = 0.0f;
            nonFiniteCount++;
        }
        else if (s > 1.0f)
        {
            buf[i] = 1.0f;
        }
        else if (s < -1.0f)
        {
            buf[i] = -1.0f;
        }
    }
    return nonFiniteCount;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setSmoothVolumeGain(JNIEnv *env, jobject obj, jlong self, jdouble gainDb)
{
    DECLARE_WRAPPER_B
    double safeDb = std::isfinite(gainDb) ? std::clamp(gainDb, -120.0, 20.0) : 0.0;
    float linear = (safeDb <= -119.5) ? 0.0f : powf(10.0f, static_cast<float>(safeDb) / 20.0f);
    if (!std::isfinite(linear))
        linear = 1.0f;
    wrapper->smoothVolumeLinear.store(linear, std::memory_order_release);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setPostGain(JNIEnv *env, jobject obj, jlong self, jfloat gain)
{
    DECLARE_WRAPPER_B
    float safeGain = std::isfinite(gain) ? std::clamp(gain, -30.0f, 15.0f) : 0.0f;
    float linear = powf(10.0f, safeGain / 20.0f);
    if (!std::isfinite(linear))
        linear = 1.0f;
    wrapper->unifiedPreampLinear.store(linear, std::memory_order_release);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setMultiEqualizer(JNIEnv *env, jobject obj, jlong self,
                                                                                   jboolean enable, jint filterType, jint interpolationMode,
                                                                                   jdoubleArray bands)
{
    DECLARE_DSP_B

    if(env->GetArrayLength(bands) != 30)
    {
        LOGE("JamesDspWrapper::setMultiEqualizer: Invalid EQ data. 30 semicolon-separated fields expected, "
                      "found %d fields instead.", env->GetArrayLength(bands));
        return false;
    }

    if(bands == nullptr)
    {
        LOGW("JamesDspWrapper::setMultiEqualizer: EQ band pointer is NULL. Disabling EQ");
        MultimodalEqualizerDisable(dsp);
        return true;
    }

    if(enable)
    {
        auto* nativeBands = (env->GetDoubleArrayElements(bands, nullptr));
        MultimodalEqualizerAxisInterpolation(dsp, interpolationMode, filterType, nativeBands, nativeBands + 15);
        env->ReleaseDoubleArrayElements(bands, nativeBands, JNI_ABORT);
        MultimodalEqualizerEnable(dsp, 1);
    }
    else
    {
        MultimodalEqualizerDisable(dsp);
    }
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setVdc(JNIEnv *env, jobject obj, jlong self,
                                                                       jboolean enable, jstring vdcContents)
{
    DECLARE_DSP_B
    if(enable)
    {
        const char *nativeString = env->GetStringUTFChars(vdcContents, nullptr);
        DDCStringParser(dsp, (char*)nativeString);
        env->ReleaseStringUTFChars(vdcContents, nativeString);

        int ret = DDCEnable(dsp, 1);
        if (ret <= 0)
        {
            LOGE("JamesDspWrapper::setVdc: Call to DDCEnable(wrapper->dsp) failed. Invalid DDC parameter?");
            LOGE("JamesDspWrapper::setVdc: Disabling DDC engine");
            env->CallVoidMethod(wrapper->callbackInterface, wrapper->callbackOnVdcParseError);

            DDCDisable(dsp);
            return false;
        }
    }
    else
    {
        DDCDisable(dsp);
    }
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setCompander(JNIEnv *env, jobject obj, jlong self,
                                                                              jboolean enable, jfloat timeConstant, jint granularity, jint tfresolution, jdoubleArray bands)
{
    DECLARE_DSP_B

    if(bands == nullptr)
    {
        LOGW("JamesDspWrapper::setCompander: Compander band pointer is NULL. Disabling compander");
        CompressorDisable(dsp);
        return true;
    }

    if(env->GetArrayLength(bands) != 14)
    {
        LOGE("JamesDspWrapper::setCompander: Invalid compander data. 14 semicolon-separated fields expected, "
             "found %d fields instead.", env->GetArrayLength(bands));
        return false;
    }

    if(enable)
    {
        // Disable before re-configuring so the realtime thread never touches a
        // half-updated state (fixes stuck/garbled compander state on preset switch)
        CompressorDisable(dsp);
        CompressorSetParam(dsp, timeConstant, granularity, tfresolution, 0);
        auto* nativeBands = (env->GetDoubleArrayElements(bands, nullptr));
        CompressorSetGain(dsp, nativeBands, nativeBands + 7, 1);
        env->ReleaseDoubleArrayElements(bands, nativeBands, JNI_ABORT);
        CompressorEnable(dsp, 1);
    }
    else
    {
        CompressorDisable(dsp);
    }
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setReverb(JNIEnv *env, jobject obj, jlong self,
                                                                          jboolean enable, jint preset)
{
    DECLARE_DSP_B
    if(enable)
    {
        // Disable before re-configuring: Reverb_SetParam rewrites the reverb
        // state that the realtime thread is reading (stuck/garbled reverb)
        ReverbDisable(dsp);
        Reverb_SetParam(dsp, preset);
        ReverbEnable(dsp);
    }
    else
    {
        ReverbDisable(dsp);
    }
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setConvolver(JNIEnv *env, jobject obj, jlong self,
                                                                             jboolean enable, jfloatArray impulseResponse,
                                                                             jint irChannels, jint irFrames)
{
    DECLARE_DSP_B
    std::lock_guard<std::mutex> cfgLock(wrapper->convolverConfigMutex);

    int success = 1;
    if (impulseResponse == nullptr || env->GetArrayLength(impulseResponse) <= 0 ||
        irFrames <= 0 || (irChannels != 1 && irChannels != 2 && irChannels != 4 && irChannels != 8))
    {
        if (enable)
            LOGW("JamesDspWrapper::setConvolver: Invalid or empty impulse response (ch=%d, frames=%d). Disabling convolver", irChannels, irFrames);
        enable = false;
    }
    else if (env->GetArrayLength(impulseResponse) < (jlong)irChannels * (jlong)irFrames)
    {
        LOGE("JamesDspWrapper::setConvolver: array shorter than channels*frames (%d < %d*%d)",
             env->GetArrayLength(impulseResponse), irChannels, irFrames);
        enable = false;
        success = 0;
    }

    if (enable)
    {
        LOGD("JamesDspWrapper::setConvolver: Impulse response loaded: channels=%d, frames=%d", irChannels, irFrames);

        auto* nativeImpulse = env->GetFloatArrayElements(impulseResponse, nullptr);
        if (nativeImpulse == nullptr)
        {
            success = 0;
        }
        else
        {
            // JamesDSPInit already initializes dsp->blockSize to safeBlockSize; avoid
            // mutating it from a config thread concurrently with pfloat32Multiplexed.
            // Build new convolver off-lock; Convolver1DLoadImpulseResponse swaps
            // pointers under a brief jdsp_lock and frees the old convolver off-lock.
            success = Convolver1DLoadImpulseResponse(dsp, nativeImpulse, irChannels, irFrames, 1);
            env->ReleaseFloatArrayElements(impulseResponse, nativeImpulse, JNI_ABORT);
        }
    }

    if (enable && success > 0)
        Convolver1DEnable(dsp);
    else
        Convolver1DDisable(dsp);

    if (success <= 0)
    {
        LOGE("JamesDspWrapper::setConvolver: Failed to update convolver. Convolver1DLoadImpulseResponse returned %d", success);
        return false;
    }

    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setEqPhaseMode(JNIEnv *env, jobject obj, jlong self, jboolean linearPhase)
{
    DECLARE_DSP_B
    ArbitraryResponseEqualizerSetPhaseMode(dsp, linearPhase ? 1 : 0);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setGraphicEq(JNIEnv *env, jobject obj, jlong self,
                                                                             jboolean enable, jstring graphicEq)
{
    DECLARE_DSP_B
    if(graphicEq == nullptr || env->GetStringUTFLength(graphicEq) <= 0)
    {
        LOGE("JamesDspWrapper::setGraphicEq: graphicEq is empty or NULL. Disabling graphic eq.");
        enable = false;
    }

    if(enable)
    {
        const char *nativeString = env->GetStringUTFChars(graphicEq, nullptr);
        ArbitraryResponseEqualizerStringParser(dsp, (char*)nativeString);
        env->ReleaseStringUTFChars(graphicEq, nativeString);

        ArbitraryResponseEqualizerEnable(dsp, 1);
    }
    else
        ArbitraryResponseEqualizerDisable(dsp);

    return true;
}

/* The same, with a curve per ear. Sent only when the parametric EQ has a band
   assigned to one channel, which most people will never do, so the ordinary
   single-curve call above is left exactly as it was. */
extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setGraphicEqStereo(JNIEnv *env, jobject obj, jlong self,
                                                                             jboolean enable, jstring eqLeft, jstring eqRight)
{
    DECLARE_DSP_B
    if(eqLeft == nullptr || eqRight == nullptr ||
       env->GetStringUTFLength(eqLeft) <= 0 || env->GetStringUTFLength(eqRight) <= 0)
    {
        LOGE("JamesDspWrapper::setGraphicEqStereo: a curve is empty or NULL. Disabling graphic eq.");
        enable = false;
    }

    if(enable)
    {
        const char *nativeLeft = env->GetStringUTFChars(eqLeft, nullptr);
        const char *nativeRight = env->GetStringUTFChars(eqRight, nullptr);
        ArbitraryResponseEqualizerStringParserStereo(dsp, (char*)nativeLeft, (char*)nativeRight);
        env->ReleaseStringUTFChars(eqLeft, nativeLeft);
        env->ReleaseStringUTFChars(eqRight, nativeRight);
        ArbitraryResponseEqualizerEnable(dsp, 1);
    }
    else
        ArbitraryResponseEqualizerDisable(dsp);

    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setCrossfeed(JNIEnv *env, jobject obj, jlong self,
                                                                             jboolean enable, jint mode, jint customFcut, jint customFeed)
{
    DECLARE_DSP_B
    // Disable before re-configuring: CrossfeedChangeMode/BS2BInit rewrite state
    // that the realtime thread is reading (stuck crossfeed on mode switch)
    CrossfeedDisable(dsp);
    if(mode == 99)
    {
        memset(&dsp->advXF.bs2b, 0, sizeof(dsp->advXF.bs2b));
        BS2BInit(&dsp->advXF.bs2b[1], (unsigned int)dsp->fs, ((unsigned int)customFcut | ((unsigned int)customFeed << 16)));
        dsp->advXF.mode = 1;
    }
    else
    {
       CrossfeedChangeMode(dsp, mode);
    }

    if(enable)
        CrossfeedEnable(dsp, 1);
    else
        CrossfeedDisable(dsp);

    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setBassBoost(JNIEnv *env, jobject obj, jlong self,
                                                                             jboolean enable, jfloat maxGain)
{
    DECLARE_DSP_B
    if(enable)
    {
        BassBoostSetParam(dsp, maxGain);
        BassBoostEnable(dsp);
    }
    else
    {
        BassBoostDisable(dsp);
    }
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setStereoEnhancement(JNIEnv *env, jobject obj, jlong self,
                                                                                     jboolean enable, jfloat level)
{
    DECLARE_DSP_B
    StereoEnhancementDisable(dsp);
    StereoEnhancementSetParam(dsp, level / 100.0f);
    if(enable)
    {
        StereoEnhancementEnable(dsp);
    }
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setVacuumTube(JNIEnv *env, jobject obj, jlong self,
                                                                              jboolean enable, jfloat level)
{
    DECLARE_DSP_B
    if(enable)
    {
        VacuumTubeSetGain(dsp, level / 100.0f);
        VacuumTubeEnable(dsp);
    }
    else
    {
        VacuumTubeDisable(dsp);
    }
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setHarmonicExpander(JNIEnv *env, jobject obj, jlong self,
    jboolean enable, jfloatArray harmonicGains, jfloat crossoverFreq, jfloat mix)
{
    DECLARE_DSP_B
    jfloat gains[9] = {0};
    if (harmonicGains != nullptr)
    {
        jsize len = env->GetArrayLength(harmonicGains);
        if (len > 9) len = 9;
        env->GetFloatArrayRegion(harmonicGains, 0, len, gains);
    }
    if (enable)
    {
        HarmonicExpanderSetParam(dsp, gains, crossoverFreq, mix / 100.0f);
        HarmonicExpanderEnable(dsp);
    }
    else
    {
        HarmonicExpanderDisable(dsp);
    }
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setSubHarmonicExpander(JNIEnv *env, jobject obj, jlong self,
    jboolean enable, jfloatArray subHarmonicGains, jfloat crossoverFreq, jfloat mix)
{
    DECLARE_DSP_B
    jfloat gains[9] = {0};
    if (subHarmonicGains != nullptr)
    {
        jsize len = env->GetArrayLength(subHarmonicGains);
        if (len > 9) len = 9;
        env->GetFloatArrayRegion(subHarmonicGains, 0, len, gains);
    }
    if (enable)
    {
        SubHarmonicExpanderSetParam(dsp, gains, crossoverFreq, mix / 100.0f);
        SubHarmonicExpanderEnable(dsp);
    }
    else
    {
        SubHarmonicExpanderDisable(dsp);
    }
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setNosR2R(JNIEnv *env, jobject obj, jlong self,
                                                                            jboolean enable, jdouble targetRate, jint bitDepth,
                                                                            jdouble resistorTolerance, jint deviationGrowth,
                                                                            jint harmony, jlong serialNumber,
                                                                            jdouble jitterAmount, jdouble harmonicsAmount, jboolean invertPhase)
{
    DECLARE_DSP_B
    if(enable)
    {
        NosR2RSetParam(dsp, targetRate, bitDepth, resistorTolerance, deviationGrowth,
                       harmony, (long)serialNumber, jitterAmount, harmonicsAmount, invertPhase ? 1 : 0);
        NosR2REnable(dsp);
    }
    else
    {
        NosR2RDisable(dsp);
    }
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setLiveprog(JNIEnv *env, jobject obj, jlong self,
                                                                            jboolean enable, jstring id, jstring liveprogContent)
{
    DECLARE_DSP_B

    // Attach log listener
    setStdOutHandler(receiveLiveprogStdOut, wrapper);

    LiveProgDisable(dsp);

    const char *nativeString = env->GetStringUTFChars(liveprogContent, nullptr);
    if(nativeString == nullptr)
        return false;
    if(strlen(nativeString) < 1) {
        LOGD("JamesDspWrapper::setLiveprog: empty file")
        env->ReleaseStringUTFChars(liveprogContent, nativeString);
        return true;
    }

    env->CallVoidMethod(wrapper->callbackInterface, wrapper->callbackOnLiveprogExec, id);

    int ret = LiveProgStringParser(dsp, (char*)nativeString); // Ignore constness, libjamesdsp does not modify it
    env->ReleaseStringUTFChars(liveprogContent, nativeString);

    // NSEEL_code_getcodeerror may return NULL; route it through std::string so
    // NewStringUTF never receives a dangling or null pointer
    const char *compileError = NSEEL_code_getcodeerror(dsp->eel.vm);
    const std::string errorString = compileError != nullptr ? compileError : "";
    if(!errorString.empty())
    {
        LOGW("JamesDspWrapper::setLiveprog: NSEEL_code_getcodeerror: Syntax error in script file, cannot load. Reason: %s", errorString.c_str());
    }
    if(ret <= 0)
    {
        LOGW("JamesDspWrapper::setLiveprog: %s", checkErrorCode(ret));
    }

    jstring errorStringJni = env->NewStringUTF(errorString.c_str());
    env->CallVoidMethod(wrapper->callbackInterface, wrapper->callbackOnLiveprogResult, ret, id, errorStringJni);
    env->DeleteLocalRef(errorStringJni);

    // Only enable the engine when the script actually compiled; a broken
    // script must never enter the audio path
    if(enable && ret > 0)
        LiveProgEnable(dsp);
    else
        LiveProgDisable(dsp);
    return ret > 0;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setLiveprogBeforeConvolver(
    JNIEnv *env, jobject obj, jlong self, jboolean enable)
{
    DECLARE_DSP_B
    jdsp_lock(dsp);
    dsp->liveprogBeforeConvolver = enable ? 1 : 0;
    jdsp_unlock(dsp);
    return true;
}


extern "C" JNIEXPORT jobject JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_enumerateEelVariables(JNIEnv *env, jobject obj, jlong self)
{
    auto array = JArrayList(env);

    // Return empty array if DECLARE failed
    DECLARE_DSP(array.getJavaReference())

    // The VM table is rebuilt by LiveProgStringParser (under jdsp_lock) when a
    // script is (re)loaded; enumerate under the same lock and bail out when no
    // VM exists, otherwise this races with the parser and can read freed memory
    jdsp_lock(dsp);
    if(dsp->eel.vm == nullptr)
    {
        jdsp_unlock(dsp);
        return array.getJavaReference();
    }

    auto *ctx = (compileContext*)dsp->eel.vm;
    for (int i = 0; i < ctx->varTable_numBlocks; i++)
    {
        for (int j = 0; j < NSEEL_VARS_PER_BLOCK; j++)
        {
            // TODO fix string handling (broke after last libjamesdsp update)
            const char *valid = nullptr;//(char*)GetStringForIndex(ctx->region_context, ctx->varTable_Values[i][j], 1);
            bool isString = valid;

            if (ctx->varTable_Names[i][j])
            {
                const char* name = ctx->varTable_Names[i][j];
                // Keep the string in a named local: std::to_string(...).c_str()
                // returns a pointer into a temporary that dies at the end of
                // the full expression (dangling pointer / use-after-free)
                const std::string numericValue = isString
                    ? std::string()
                    : std::to_string(ctx->varTable_Values[i][j]);
                const char* value = isString ? valid : numericValue.c_str();

                auto var = EelVmVariable(env, name, value, isString);
                array.add(var.getJavaReference());
            }
        }
    }

    jdsp_unlock(dsp);
    return array.getJavaReference();
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_manipulateEelVariable(JNIEnv *env, jobject obj, jlong self,
                                                                                      jstring name, jfloat value)
{
    DECLARE_DSP_B
    const char *nativeName = env->GetStringUTFChars(name, nullptr);
    if(nativeName == nullptr)
        return false;

    // Writing varTable_Values races with script execution on the audio thread;
    // do it under jdsp_lock, and bail out when no VM is loaded
    jdsp_lock(dsp);
    if(dsp->eel.vm == nullptr)
    {
        jdsp_unlock(dsp);
        env->ReleaseStringUTFChars(name, nativeName);
        return false;
    }

    auto* ctx = (compileContext*)dsp->eel.vm;
    for (int i = 0; i < ctx->varTable_numBlocks; i++)
    {
        for (int j = 0; j < NSEEL_VARS_PER_BLOCK; j++)
        {
            if(!ctx->varTable_Names[i][j] || std::strcmp(ctx->varTable_Names[i][j], nativeName) != 0)
                continue;

            const char *valid = nullptr;//(char*)GetStringForIndex(ctx->region_context, ctx->varTable_Values[i][j], 1);
            if(valid)
            {
                LOGE("JamesDspWrapper::manipulateEelVariable: variable '%s' is a string; currently only numerical variables can be manipulated", nativeName);
                jdsp_unlock(dsp);
                env->ReleaseStringUTFChars(name, nativeName);
                return false;
            }

            ctx->varTable_Values[i][j] = value;

            jdsp_unlock(dsp);
            env->ReleaseStringUTFChars(name, nativeName);
            return true;
        }
    }

    LOGE("JamesDspWrapper::manipulateEelVariable: variable '%s' not found", nativeName);
    jdsp_unlock(dsp);
    env->ReleaseStringUTFChars(name, nativeName);
    return false;
}

extern "C" JNIEXPORT void JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_freezeLiveprogExecution(JNIEnv *env, jobject obj, jlong self,
                                                                                        jboolean freeze)
{
    DECLARE_DSP_V
    jdsp_lock(dsp);
    if(dsp->eel.vm != nullptr)
        dsp->eel.active = !freeze;
    jdsp_unlock(dsp);
}

extern "C" JNIEXPORT jstring JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_eelErrorCodeToString(JNIEnv *env,
                                                                                     jobject obj,
                                                                                     jint error_code)
{
    return env->NewStringUTF(checkErrorCode(error_code));
}

void receiveLiveprogStdOut(const char *buffer, void* userData)
{
    // Логирование в logcat (аналог fwrite(stdout) в Linux-версии)
    __android_log_print(ANDROID_LOG_INFO, "LiveProg", "%s", buffer);

    auto* self = static_cast<JamesDspWrapper*>(userData);
    if(self == nullptr || self->vm == nullptr || self->callbackInterface == nullptr)
    {
        LOGE("JamesDspWrapper::receiveLiveprogStdOut: Self reference is NULL");
        return;
    }

    /* BUG-07: obtain a JNIEnv for the CURRENT thread. The callback can fire
     * on the audio thread, which is not attached to the VM; using a JNIEnv
     * captured at alloc() time is a JNI error and crashed or leaked on some
     * devices. */
    JNIEnv* env = nullptr;
    bool attached = false;
    jint res = self->vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6);
    if (res == JNI_EDETACHED)
    {
        if (self->vm->AttachCurrentThread(&env, nullptr) != JNI_OK)
        {
            LOGE("JamesDspWrapper::receiveLiveprogStdOut: AttachCurrentThread failed");
            return;
        }
        attached = true;
    }
    else if (res != JNI_OK || env == nullptr)
    {
        LOGE("JamesDspWrapper::receiveLiveprogStdOut: GetEnv failed (%d)", res);
        return;
    }

    jstring msg = env->NewStringUTF(buffer);
    if (msg != nullptr)
    {
        env->CallVoidMethod(self->callbackInterface, self->callbackOnLiveprogOutput, msg);
        env->DeleteLocalRef(msg);
        if (env->ExceptionCheck())
        {
            LOGE("JamesDspWrapper::receiveLiveprogStdOut: exception in onLiveprogOutput");
            env->ExceptionDescribe();
            env->ExceptionClear();
        }
    }

    if (attached)
        self->vm->DetachCurrentThread();
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setParametricEq(JNIEnv *env, jobject obj,
    jlong self, jboolean enable, jdouble sampleRate, jdouble preampDb,
    jdoubleArray freqArr, jdoubleArray gainArr, jdoubleArray qArr,
    jintArray typeArr, jintArray chanArr)
{
    DECLARE_WRAPPER_B
    if (wrapper->parametricEq == nullptr)
        return false;

    if (!enable)
    {
        wrapper->parametricEq->setEnabled(false);
        return true;
    }

    if (!std::isfinite(sampleRate) || sampleRate <= 0.0 ||
        freqArr == nullptr || gainArr == nullptr || qArr == nullptr ||
        typeArr == nullptr || chanArr == nullptr)
    {
        LOGE("JamesDspWrapper::setParametricEq: invalid sampleRate=%.1f or null arrays", sampleRate);
        wrapper->parametricEq->setEnabled(false);
        return false;
    }

    jsize count = env->GetArrayLength(freqArr);
    if (count <= 0 || count != env->GetArrayLength(gainArr) ||
        count != env->GetArrayLength(qArr) ||
        count != env->GetArrayLength(typeArr) ||
        count != env->GetArrayLength(chanArr))
    {
        LOGE("JamesDspWrapper::setParametricEq: array length mismatch or empty. count=%d", count);
        wrapper->parametricEq->setEnabled(false);
        return false;
    }

    auto* freqs  = env->GetDoubleArrayElements(freqArr, nullptr);
    auto* gains  = env->GetDoubleArrayElements(gainArr, nullptr);
    auto* qs     = env->GetDoubleArrayElements(qArr, nullptr);
    auto* types  = env->GetIntArrayElements(typeArr, nullptr);
    auto* chans  = env->GetIntArrayElements(chanArr, nullptr);

    if (!freqs || !gains || !qs || !types || !chans)
    {
        if (freqs) env->ReleaseDoubleArrayElements(freqArr, freqs, JNI_ABORT);
        if (gains) env->ReleaseDoubleArrayElements(gainArr, gains, JNI_ABORT);
        if (qs) env->ReleaseDoubleArrayElements(qArr, qs, JNI_ABORT);
        if (types) env->ReleaseIntArrayElements(typeArr, types, JNI_ABORT);
        if (chans) env->ReleaseIntArrayElements(chanArr, chans, JNI_ABORT);
        wrapper->parametricEq->setEnabled(false);
        return false;
    }

    std::vector<ParametricEqBandConfig> bands(count);
    for (jsize i = 0; i < count; ++i)
    {
        bands[i].filterType   = types[i];
        bands[i].frequency    = freqs[i];
        bands[i].gain         = gains[i];
        bands[i].q            = qs[i];
        bands[i].channelMode  = chans[i];
        bands[i].enabled      = true;
    }

    env->ReleaseDoubleArrayElements(freqArr, freqs, JNI_ABORT);
    env->ReleaseDoubleArrayElements(gainArr, gains, JNI_ABORT);
    env->ReleaseDoubleArrayElements(qArr, qs, JNI_ABORT);
    env->ReleaseIntArrayElements(typeArr, types, JNI_ABORT);
    env->ReleaseIntArrayElements(chanArr, chans, JNI_ABORT);

    wrapper->parametricEq->configure(sampleRate, bands.data(), bands.size(), preampDb);
    wrapper->parametricEq->setEnabled(true);

    LOGD("JamesDspWrapper::setParametricEq: configured %d bands, preamp=%.1f dB, sr=%.0f",
         count, preampDb, sampleRate);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setDynamicEq(JNIEnv *env, jobject obj,
    jlong self, jboolean enable, jdouble sampleRate, jfloatArray configArr,
    jfloat mix, jint msMode)
{
    DECLARE_WRAPPER_B

    jsize length = configArr != nullptr ? env->GetArrayLength(configArr) : 0;
    if (length % DYNEQ_VALUES_PER_BAND != 0)
    {
        LOGE("JamesDspWrapper::setDynamicEq: config length %d is not a multiple of %d",
             length, DYNEQ_VALUES_PER_BAND);
        return false;
    }

    jsize count = length / DYNEQ_VALUES_PER_BAND;
    if (count > DYNEQ_MAX_BANDS)
        count = DYNEQ_MAX_BANDS;

    if (!enable || count == 0 || sampleRate <= 0.0)
    {
        if (auto* dynEq = wrapper->dynamicEq.load(std::memory_order_acquire))
            dynamicEq_set_enabled(dynEq, false);
        return true;
    }

    auto* config = env->GetFloatArrayElements(configArr, nullptr);
    if (config == nullptr)
        return false;

    auto* dynEq = getOrInitProcessor(wrapper->lazyInitMutex, wrapper->dynamicEq, dynamicEq_init);
    dynamicEq_configure(dynEq, sampleRate, config, (int)count);
    dynamicEq_set_mix_ms(dynEq, (double)mix, (int)msMode);
    dynamicEq_set_enabled(dynEq, true);

    env->ReleaseFloatArrayElements(configArr, config, JNI_ABORT);

    LOGD("JamesDspWrapper::setDynamicEq: configured %d bands, mix=%.0f%%, ms=%d, sr=%.0f",
         count, mix, msMode, sampleRate);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setLoudnessCorrection(JNIEnv *env, jobject obj,
    jlong self, jboolean enable, jdouble sampleRate, jdouble referenceLevel,
    jdouble referenceOffset, jdouble attenuation, jdouble currentVolumeDb,
    jint mode)
{
    DECLARE_WRAPPER_B

    if (!enable)
    {
        if (auto* loudness = wrapper->loudnessCorrection.load(std::memory_order_acquire))
            loudness->setEnabled(false);
        return true;
    }

    // Biquad coefficients depend on sample rate; applying with sr=0 produces
    // invalid coefficients (division by zero). Skip until valid.
    if (sampleRate <= 0.0)
    {
        LOGW("JamesDspWrapper::setLoudnessCorrection: skipping, sample rate not yet known (%.0f)", sampleRate);
        return false;
    }

    auto* loudness = getOrInitProcessor(
        wrapper->lazyInitMutex, wrapper->loudnessCorrection, [](LoudnessCorrectionProcessor*) {});
    loudness->configure(sampleRate, referenceLevel, referenceOffset, attenuation, (int)mode);
    loudness->setVolume(currentVolumeDb);
    loudness->setEnabled(true);

    LOGD("JamesDspWrapper::setLoudnessCorrection: refLevel=%.1f dB, refOffset=%.1f dB, att=%.2f, vol=%.1f dB, sr=%.0f, mode=%d",
         referenceLevel, referenceOffset, attenuation, currentVolumeDb, sampleRate, (int)mode);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setLoudnessTuning(
    JNIEnv *env, jobject obj,
    jlong self,
    jdouble lsFreq, jdouble lsSlope, jdouble lsRatio,
    jdouble hsFreq, jdouble hsSlope, jdouble hsRatio,
    jdouble isoBasePhon, jdouble isoQ)
{
    DECLARE_WRAPPER_B

    auto* loudness = getOrInitProcessor(
        wrapper->lazyInitMutex, wrapper->loudnessCorrection, [](LoudnessCorrectionProcessor*) {});
    loudness->setTuningParams(
        lsFreq, lsSlope, lsRatio,
        hsFreq, hsSlope, hsRatio,
        isoBasePhon, isoQ);

    LOGD("JamesDspWrapper::setLoudnessTuning: lsFreq=%.0f, lsSlope=%.2f, lsRatio=%.2f, "
         "hsFreq=%.0f, hsSlope=%.2f, hsRatio=%.3f, isoBasePhon=%.0f, isoQ=%.2f",
         lsFreq, lsSlope, lsRatio, hsFreq, hsSlope, hsRatio, isoBasePhon, isoQ);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setLoudnessSubsonic(
    JNIEnv *env, jobject obj,
    jlong self, jboolean enable, jdouble freq, jint order, jdouble qFactor)
{
    DECLARE_WRAPPER_B

    auto* loudness = getOrInitProcessor(
        wrapper->lazyInitMutex, wrapper->loudnessCorrection, [](LoudnessCorrectionProcessor*) {});
    loudness->setSubsonicFilter(enable, freq, (int)order, qFactor);

    LOGD("JamesDspWrapper::setLoudnessSubsonic: enable=%d, freq=%.1f Hz, order=%d, Q=%.3f",
         enable, freq, (int)order, qFactor);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setLoudnessCorrectionVolume(JNIEnv *env, jobject obj,
    jlong self, jdouble currentVolumeDb)
{
    DECLARE_WRAPPER_B
    if (auto* loudness = wrapper->loudnessCorrection.load(std::memory_order_acquire))
        loudness->setVolume(currentVolumeDb);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setLufsNormalizer(JNIEnv *env, jobject obj,
    jlong self, jboolean enable, jdouble sampleRate, jdouble targetLufs,
    jdouble maxGainDb, jint mode)
{
    DECLARE_WRAPPER_B

    if (!enable)
    {
        if (auto* lufs = wrapper->lufsNormalizer.load(std::memory_order_acquire))
            lufs_normalizer_set_enabled(lufs, false);
        return true;
    }

    // K-weighting coefficients and window sizes depend on the sample rate;
    // applying with sr=0 would produce invalid filters. Re-applied when the
    // rate becomes known.
    if (sampleRate <= 0.0)
    {
        LOGW("JamesDspWrapper::setLufsNormalizer: skipping, sample rate not yet known (%.0f)", sampleRate);
        return false;
    }

    auto* lufs = getOrInitProcessor(wrapper->lazyInitMutex, wrapper->lufsNormalizer, lufs_normalizer_init);
    lufs_normalizer_configure(lufs, sampleRate, targetLufs, maxGainDb, (int)mode);
    lufs_normalizer_set_enabled(lufs, true);

    LOGD("JamesDspWrapper::setLufsNormalizer: target=%.1f LUFS, maxGain=%.1f dB, mode=%d, sr=%.0f",
         targetLufs, maxGainDb, (int)mode, sampleRate);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setFetCompressor(JNIEnv *env, jobject obj,
    jlong self, jboolean enable, jdouble sampleRate, jdouble thresholdDb,
    jdouble ratio, jdouble attackMs, jdouble releaseMs, jdouble makeupDb)
{
    DECLARE_WRAPPER_B

    if (!enable)
    {
        if (auto* fet = wrapper->fetCompressor.load(std::memory_order_acquire))
            fet_compressor_set_enabled(fet, false);
        return true;
    }

    // Attack/release coefficients depend on the sample rate; re-applied when
    // the rate becomes known.
    if (sampleRate <= 0.0)
    {
        LOGW("JamesDspWrapper::setFetCompressor: skipping, sample rate not yet known (%.0f)", sampleRate);
        return false;
    }

    auto* fet = getOrInitProcessor(wrapper->lazyInitMutex, wrapper->fetCompressor, fet_compressor_init);
    fet_compressor_configure(fet, sampleRate, thresholdDb, ratio, attackMs, releaseMs, makeupDb);
    fet_compressor_set_enabled(fet, true);

    LOGD("JamesDspWrapper::setFetCompressor: thr=%.1f dB, ratio=%.1f, att=%.1f ms, rel=%.1f ms, makeup=%.1f dB, sr=%.0f",
         thresholdDb, ratio, attackMs, releaseMs, makeupDb, sampleRate);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setViperClarity(JNIEnv *env, jobject obj,
    jlong self, jboolean enable, jdouble sampleRate, jint mode, jdouble gainDb)
{
    DECLARE_WRAPPER_B

    if (!enable)
    {
        if (auto* clarity = wrapper->viperClarity.load(std::memory_order_acquire))
            viper_clarity_set_enabled(clarity, false);
        return true;
    }

    if (sampleRate <= 0.0)
    {
        LOGW("JamesDspWrapper::setViperClarity: skipping, sample rate not yet known (%.0f)", sampleRate);
        return false;
    }

    auto* clarity = getOrInitProcessor(wrapper->lazyInitMutex, wrapper->viperClarity, viper_clarity_init);
    viper_clarity_configure(clarity, sampleRate, mode, gainDb);
    viper_clarity_set_enabled(clarity, true);

    LOGD("JamesDspWrapper::setViperClarity: mode=%d, gain=%.1f dB, sr=%.0f",
         (int)mode, gainDb, sampleRate);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setFieldSurround(JNIEnv *env, jobject obj,
    jlong self, jboolean enable, jdouble strengthPct, jdouble midImagePct)
{
    DECLARE_WRAPPER_B

    if (!enable)
    {
        if (auto* field = wrapper->fieldSurround.load(std::memory_order_acquire))
            field_surround_set_enabled(field, false);
        return true;
    }

    // No sample-rate-dependent state: configure always applies.
    auto* field = getOrInitProcessor(wrapper->lazyInitMutex, wrapper->fieldSurround, field_surround_init);
    field_surround_configure(field, strengthPct, midImagePct);
    field_surround_set_enabled(field, true);

    LOGD("JamesDspWrapper::setFieldSurround: strength=%.0f%%, mid=%.0f%%",
         strengthPct, midImagePct);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setViperAgc(JNIEnv *env, jobject obj,
    jlong self, jboolean enable, jdouble sampleRate, jdouble targetPct,
    jdouble maxBoostDb)
{
    DECLARE_WRAPPER_B

    if (!enable)
    {
        if (auto* agc = wrapper->viperAgc.load(std::memory_order_acquire))
            viper_agc_set_enabled(agc, false);
        return true;
    }

    if (sampleRate <= 0.0)
    {
        LOGW("JamesDspWrapper::setViperAgc: skipping, sample rate not yet known (%.0f)", sampleRate);
        return false;
    }

    auto* agc = getOrInitProcessor(wrapper->lazyInitMutex, wrapper->viperAgc, viper_agc_init);
    viper_agc_configure(agc, sampleRate, targetPct, maxBoostDb);
    viper_agc_set_enabled(agc, true);

    LOGD("JamesDspWrapper::setViperAgc: target=%.0f%%, maxBoost=%.1f dB, sr=%.0f",
         targetPct, maxBoostDb, sampleRate);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setCure(JNIEnv *env, jobject obj,
    jlong self, jboolean enable, jdouble sampleRate, jint level)
{
    DECLARE_WRAPPER_B

    if (!enable)
    {
        if (auto* cure = wrapper->cure.load(std::memory_order_acquire))
            cure_set_enabled(cure, false);
        return true;
    }

    if (sampleRate <= 0.0)
    {
        LOGW("JamesDspWrapper::setCure: skipping, sample rate not yet known (%.0f)", sampleRate);
        return false;
    }

    auto* cure = getOrInitProcessor(wrapper->lazyInitMutex, wrapper->cure, cure_init);
    cure_configure(cure, sampleRate, level);
    cure_set_enabled(cure, true);

    LOGD("JamesDspWrapper::setCure: level=%d, sr=%.0f", (int)level, sampleRate);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setTape(JNIEnv *env, jobject obj,
    jlong self, jboolean enable, jdouble sampleRate, jdouble wowPct, jdouble flutterPct,
    jdouble saturationPct, jdouble biasPct, jdouble headBumpDb, jdouble mixPct)
{
    DECLARE_WRAPPER_B

    if (!enable)
    {
        // The fade-out is drained by processInt16/processFloat: the module
        // stays active until the wet signal has faded to nothing.
        if (auto* tape = wrapper->tape.load(std::memory_order_acquire))
            tape_set_enabled(tape, false);
        return true;
    }

    // Depths, base offset and fade length depend on the sample rate;
    // re-applied when the rate becomes known.
    if (sampleRate <= 0.0)
    {
        LOGW("JamesDspWrapper::setTape: skipping, sample rate not yet known (%.0f)", sampleRate);
        return false;
    }

    auto* tape = getOrInitProcessor(wrapper->lazyInitMutex, wrapper->tape, tape_init);
    tape_configure(tape, sampleRate,
                   (float)wowPct, (float)flutterPct, (float)saturationPct,
                   (float)biasPct, (float)headBumpDb, (float)mixPct);
    tape_set_enabled(tape, true);

    LOGD("JamesDspWrapper::setTape: wow=%.0f%%, flutter=%.0f%%, sat=%.0f%%, bias=%.0f, bump=%.1f dB, mix=%.0f%%, sr=%.0f",
         wowPct, flutterPct, saturationPct, biasPct, headBumpDb, mixPct, sampleRate);
    return true;
}

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *, void *)
{
#ifndef NO_CRASHLYTICS
    firebase::crashlytics::Initialize();
#endif
    LOGD("JNI_OnLoad called")
    return JNI_VERSION_1_6;
}
