#ifndef _FFTCONVOLVER_KERNELS_H_
#define _FFTCONVOLVER_KERNELS_H_

#include <stddef.h>

#if defined(__aarch64__) || defined(__ARM_NEON)
#include <arm_neon.h>
#define JDSP_HAS_NEON 1
static inline float32x4_t jdsp_fmaq_f32(float32x4_t acc, float32x4_t a, float32x4_t b)
{
#if defined(__aarch64__)
    return vfmaq_f32(acc, a, b);
#else
    return vmlaq_f32(acc, a, b);
#endif
}
static inline float32x4_t jdsp_fmsq_f32(float32x4_t acc, float32x4_t a, float32x4_t b)
{
#if defined(__aarch64__)
    return vfmsq_f32(acc, a, b);
#else
    return vmlsq_f32(acc, a, b);
#endif
}
static inline float32x4_t jdsp_rev4q_f32(float32x4_t v)
{
    float32x4_t r = vrev64q_f32(v);
    return vextq_f32(r, r, 2);
}
#else
#define JDSP_HAS_NEON 0
#endif

/* Bit-reverse copy + upper-half zero-pad using parity identity:
 * for segSize = 2 * blockSize (power of 2), bit[j] is even for j < blockSize
 * and bit[j + blockSize] == bit[j] + 1. */
static inline void conv_bitrev_zeropad_1ch(
    float * __restrict fftBuf,
    const float * __restrict inBuf,
    const unsigned int * __restrict bit,
    unsigned int blockSize)
{
    for (unsigned int j = 0; j < blockSize; ++j)
    {
        unsigned int bi = bit[j];
        fftBuf[bi] = inBuf[j];
        fftBuf[bi + 1] = 0.0f;
    }
}

static inline void conv_bitrev_zeropad_ir_1ch(
    float * __restrict fftBuf,
    const float * __restrict src,
    const unsigned int * __restrict bit,
    unsigned int sizeCopy,
    unsigned int blockSize)
{
    for (unsigned int j = 0; j < sizeCopy; ++j)
    {
        unsigned int bi = bit[j];
        fftBuf[bi] = src[j];
        fftBuf[bi + 1] = 0.0f;
    }
    for (unsigned int j = sizeCopy; j < blockSize; ++j)
    {
        unsigned int bi = bit[j];
        fftBuf[bi] = 0.0f;
        fftBuf[bi + 1] = 0.0f;
    }
}

static inline void conv_bitrev_zeropad_2ch(
    float * __restrict fftBuf0,
    float * __restrict fftBuf1,
    const float * __restrict inBuf0,
    const float * __restrict inBuf1,
    const unsigned int * __restrict bit,
    unsigned int blockSize)
{
    for (unsigned int j = 0; j < blockSize; ++j)
    {
        unsigned int bi = bit[j];
        fftBuf0[bi] = inBuf0[j];
        fftBuf0[bi + 1] = 0.0f;
        fftBuf1[bi] = inBuf1[j];
        fftBuf1[bi + 1] = 0.0f;
    }
}

static inline void conv_hartley_to_cplx_1ch(
    float * __restrict re,
    float * __restrict im,
    const float * __restrict fftBuf,
    unsigned int segSize,
    unsigned int fftComplexSize)
{
    re[0] = fftBuf[0];
    unsigned int j = 1;
#if JDSP_HAS_NEON
    for (; j + 3 < fftComplexSize; j += 4)
    {
        float32x4_t a = vld1q_f32(fftBuf + j);
        float32x4_t b = jdsp_rev4q_f32(vld1q_f32(fftBuf + (segSize - j - 3)));
        vst1q_f32(re + j, vaddq_f32(a, b));
        vst1q_f32(im + j, vsubq_f32(a, b));
    }
#endif
    for (; j < fftComplexSize; ++j)
    {
        unsigned int symIdx = segSize - j;
        float a = fftBuf[j];
        float b = fftBuf[symIdx];
        re[j] = a + b;
        im[j] = a - b;
    }
}

static inline void conv_hartley_to_cplx_ir_1ch(
    float * __restrict re,
    float * __restrict im,
    const float * __restrict fftBuf,
    unsigned int segSize,
    unsigned int fftComplexSize)
{
    re[0] = fftBuf[0] * 2.0f;
    im[0] = 0.0f;
    unsigned int j = 1;
#if JDSP_HAS_NEON
    for (; j + 3 < fftComplexSize; j += 4)
    {
        float32x4_t a = vld1q_f32(fftBuf + j);
        float32x4_t b = jdsp_rev4q_f32(vld1q_f32(fftBuf + (segSize - j - 3)));
        vst1q_f32(re + j, vaddq_f32(a, b));
        vst1q_f32(im + j, vsubq_f32(a, b));
    }
#endif
    for (; j < fftComplexSize; ++j)
    {
        unsigned int symIdx = segSize - j;
        float a = fftBuf[j];
        float b = fftBuf[symIdx];
        re[j] = a + b;
        im[j] = a - b;
    }
}

static inline void conv_hartley_to_cplx_2ch(
    float * __restrict reL,
    float * __restrict imL,
    float * __restrict reR,
    float * __restrict imR,
    const float * __restrict fftBuf0,
    const float * __restrict fftBuf1,
    unsigned int segSize,
    unsigned int fftComplexSize)
{
    reL[0] = fftBuf0[0];
    reR[0] = fftBuf1[0];
    unsigned int j = 1;
#if JDSP_HAS_NEON
    for (; j + 3 < fftComplexSize; j += 4)
    {
        unsigned int symBase = segSize - j - 3;
        float32x4_t a0 = vld1q_f32(fftBuf0 + j);
        float32x4_t b0 = jdsp_rev4q_f32(vld1q_f32(fftBuf0 + symBase));
        float32x4_t a1 = vld1q_f32(fftBuf1 + j);
        float32x4_t b1 = jdsp_rev4q_f32(vld1q_f32(fftBuf1 + symBase));
        vst1q_f32(reL + j, vaddq_f32(a0, b0));
        vst1q_f32(imL + j, vsubq_f32(a0, b0));
        vst1q_f32(reR + j, vaddq_f32(a1, b1));
        vst1q_f32(imR + j, vsubq_f32(a1, b1));
    }
#endif
    for (; j < fftComplexSize; ++j)
    {
        unsigned int symIdx = segSize - j;
        float a0 = fftBuf0[j], b0 = fftBuf0[symIdx];
        float a1 = fftBuf1[j], b1 = fftBuf1[symIdx];
        reL[j] = a0 + b0;
        imL[j] = a0 - b0;
        reR[j] = a1 + b1;
        imR[j] = a1 - b1;
    }
}

static inline void conv_cmul_1x1_first(
    float * __restrict re,
    float * __restrict im,
    const float * __restrict reA,
    const float * __restrict imA,
    const float * __restrict reB,
    const float * __restrict imB,
    unsigned int len)
{
    unsigned int j = 0;
#if JDSP_HAS_NEON
    for (; j + 3 < len; j += 4)
    {
        float32x4_t ar = vld1q_f32(reA + j);
        float32x4_t ai = vld1q_f32(imA + j);
        float32x4_t br = vld1q_f32(reB + j);
        float32x4_t bi = vld1q_f32(imB + j);
        vst1q_f32(re + j, jdsp_fmsq_f32(vmulq_f32(ar, br), ai, bi));
        vst1q_f32(im + j, jdsp_fmaq_f32(vmulq_f32(ar, bi), ai, br));
    }
#endif
    for (; j < len; ++j)
    {
        re[j] = reA[j] * reB[j] - imA[j] * imB[j];
        im[j] = reA[j] * imB[j] + imA[j] * reB[j];
    }
}

static inline void conv_cmul_1x1_acc(
    float * __restrict re,
    float * __restrict im,
    const float * __restrict reA,
    const float * __restrict imA,
    const float * __restrict reB,
    const float * __restrict imB,
    unsigned int len)
{
    unsigned int j = 0;
#if JDSP_HAS_NEON
    for (; j + 3 < len; j += 4)
    {
        float32x4_t ar = vld1q_f32(reA + j);
        float32x4_t ai = vld1q_f32(imA + j);
        float32x4_t br = vld1q_f32(reB + j);
        float32x4_t bi = vld1q_f32(imB + j);
        float32x4_t accR = vld1q_f32(re + j);
        float32x4_t accI = vld1q_f32(im + j);
        accR = jdsp_fmaq_f32(accR, ar, br);
        accR = jdsp_fmsq_f32(accR, ai, bi);
        accI = jdsp_fmaq_f32(accI, ar, bi);
        accI = jdsp_fmaq_f32(accI, ai, br);
        vst1q_f32(re + j, accR);
        vst1q_f32(im + j, accI);
    }
#endif
    for (; j < len; ++j)
    {
        re[j] += reA[j] * reB[j] - imA[j] * imB[j];
        im[j] += reA[j] * imB[j] + imA[j] * reB[j];
    }
}

static inline void conv_cmul_1x2_first(
    float * __restrict reL,
    float * __restrict imL,
    float * __restrict reR,
    float * __restrict imR,
    const float * __restrict reALL,
    const float * __restrict imALL,
    const float * __restrict reARR,
    const float * __restrict imARR,
    const float * __restrict reB,
    const float * __restrict imB,
    unsigned int len)
{
    unsigned int j = 0;
#if JDSP_HAS_NEON
    for (; j + 3 < len; j += 4)
    {
        float32x4_t br = vld1q_f32(reB + j);
        float32x4_t bi = vld1q_f32(imB + j);
        float32x4_t aLLr = vld1q_f32(reALL + j);
        float32x4_t aLLi = vld1q_f32(imALL + j);
        float32x4_t aRRr = vld1q_f32(reARR + j);
        float32x4_t aRRi = vld1q_f32(imARR + j);
        vst1q_f32(reL + j, jdsp_fmsq_f32(vmulq_f32(aLLr, br), aLLi, bi));
        vst1q_f32(imL + j, jdsp_fmaq_f32(vmulq_f32(aLLr, bi), aLLi, br));
        vst1q_f32(reR + j, jdsp_fmsq_f32(vmulq_f32(aRRr, br), aRRi, bi));
        vst1q_f32(imR + j, jdsp_fmaq_f32(vmulq_f32(aRRr, bi), aRRi, br));
    }
#endif
    for (; j < len; ++j)
    {
        float br = reB[j], bi = imB[j];
        reL[j] = reALL[j] * br - imALL[j] * bi;
        imL[j] = reALL[j] * bi + imALL[j] * br;
        reR[j] = reARR[j] * br - imARR[j] * bi;
        imR[j] = reARR[j] * bi + imARR[j] * br;
    }
}

static inline void conv_cmul_1x2_acc(
    float * __restrict reL,
    float * __restrict imL,
    float * __restrict reR,
    float * __restrict imR,
    const float * __restrict reALL,
    const float * __restrict imALL,
    const float * __restrict reARR,
    const float * __restrict imARR,
    const float * __restrict reB,
    const float * __restrict imB,
    unsigned int len)
{
    unsigned int j = 0;
#if JDSP_HAS_NEON
    for (; j + 3 < len; j += 4)
    {
        float32x4_t br = vld1q_f32(reB + j);
        float32x4_t bi = vld1q_f32(imB + j);
        float32x4_t aLLr = vld1q_f32(reALL + j);
        float32x4_t aLLi = vld1q_f32(imALL + j);
        float32x4_t aRRr = vld1q_f32(reARR + j);
        float32x4_t aRRi = vld1q_f32(imARR + j);
        float32x4_t rL = vld1q_f32(reL + j);
        float32x4_t iL = vld1q_f32(imL + j);
        float32x4_t rR = vld1q_f32(reR + j);
        float32x4_t iR = vld1q_f32(imR + j);
        rL = jdsp_fmsq_f32(jdsp_fmaq_f32(rL, aLLr, br), aLLi, bi);
        iL = jdsp_fmaq_f32(jdsp_fmaq_f32(iL, aLLr, bi), aLLi, br);
        rR = jdsp_fmsq_f32(jdsp_fmaq_f32(rR, aRRr, br), aRRi, bi);
        iR = jdsp_fmaq_f32(jdsp_fmaq_f32(iR, aRRr, bi), aRRi, br);
        vst1q_f32(reL + j, rL);
        vst1q_f32(imL + j, iL);
        vst1q_f32(reR + j, rR);
        vst1q_f32(imR + j, iR);
    }
#endif
    for (; j < len; ++j)
    {
        float br = reB[j], bi = imB[j];
        reL[j] += reALL[j] * br - imALL[j] * bi;
        imL[j] += reALL[j] * bi + imALL[j] * br;
        reR[j] += reARR[j] * br - imARR[j] * bi;
        imR[j] += reARR[j] * bi + imARR[j] * br;
    }
}

static inline void conv_cmul_2x2_first(
    float * __restrict reL,
    float * __restrict imL,
    float * __restrict reR,
    float * __restrict imR,
    const float * __restrict reALL,
    const float * __restrict imALL,
    const float * __restrict reARR,
    const float * __restrict imARR,
    const float * __restrict reBL,
    const float * __restrict imBL,
    const float * __restrict reBR,
    const float * __restrict imBR,
    unsigned int len)
{
    unsigned int j = 0;
#if JDSP_HAS_NEON
    for (; j + 3 < len; j += 4)
    {
        float32x4_t aLLr = vld1q_f32(reALL + j);
        float32x4_t aLLi = vld1q_f32(imALL + j);
        float32x4_t bLr  = vld1q_f32(reBL + j);
        float32x4_t bLi  = vld1q_f32(imBL + j);
        float32x4_t aRRr = vld1q_f32(reARR + j);
        float32x4_t aRRi = vld1q_f32(imARR + j);
        float32x4_t bRr  = vld1q_f32(reBR + j);
        float32x4_t bRi  = vld1q_f32(imBR + j);
        vst1q_f32(reL + j, jdsp_fmsq_f32(vmulq_f32(aLLr, bLr), aLLi, bLi));
        vst1q_f32(imL + j, jdsp_fmaq_f32(vmulq_f32(aLLr, bLi), aLLi, bLr));
        vst1q_f32(reR + j, jdsp_fmsq_f32(vmulq_f32(aRRr, bRr), aRRi, bRi));
        vst1q_f32(imR + j, jdsp_fmaq_f32(vmulq_f32(aRRr, bRi), aRRi, bRr));
    }
#endif
    for (; j < len; ++j)
    {
        reL[j] = reALL[j] * reBL[j] - imALL[j] * imBL[j];
        imL[j] = reALL[j] * imBL[j] + imALL[j] * reBL[j];
        reR[j] = reARR[j] * reBR[j] - imARR[j] * imBR[j];
        imR[j] = reARR[j] * imBR[j] + imARR[j] * reBR[j];
    }
}

static inline void conv_cmul_2x2_acc(
    float * __restrict reL,
    float * __restrict imL,
    float * __restrict reR,
    float * __restrict imR,
    const float * __restrict reALL,
    const float * __restrict imALL,
    const float * __restrict reARR,
    const float * __restrict imARR,
    const float * __restrict reBL,
    const float * __restrict imBL,
    const float * __restrict reBR,
    const float * __restrict imBR,
    unsigned int len)
{
    unsigned int j = 0;
#if JDSP_HAS_NEON
    for (; j + 3 < len; j += 4)
    {
        float32x4_t aLLr = vld1q_f32(reALL + j);
        float32x4_t aLLi = vld1q_f32(imALL + j);
        float32x4_t bLr  = vld1q_f32(reBL + j);
        float32x4_t bLi  = vld1q_f32(imBL + j);
        float32x4_t aRRr = vld1q_f32(reARR + j);
        float32x4_t aRRi = vld1q_f32(imARR + j);
        float32x4_t bRr  = vld1q_f32(reBR + j);
        float32x4_t bRi  = vld1q_f32(imBR + j);
        float32x4_t rL = vld1q_f32(reL + j);
        float32x4_t iL = vld1q_f32(imL + j);
        float32x4_t rR = vld1q_f32(reR + j);
        float32x4_t iR = vld1q_f32(imR + j);
        rL = jdsp_fmsq_f32(jdsp_fmaq_f32(rL, aLLr, bLr), aLLi, bLi);
        iL = jdsp_fmaq_f32(jdsp_fmaq_f32(iL, aLLr, bLi), aLLi, bLr);
        rR = jdsp_fmsq_f32(jdsp_fmaq_f32(rR, aRRr, bRr), aRRi, bRi);
        iR = jdsp_fmaq_f32(jdsp_fmaq_f32(iR, aRRr, bRi), aRRi, bRr);
        vst1q_f32(reL + j, rL);
        vst1q_f32(imL + j, iL);
        vst1q_f32(reR + j, rR);
        vst1q_f32(imR + j, iR);
    }
#endif
    for (; j < len; ++j)
    {
        reL[j] += reALL[j] * reBL[j] - imALL[j] * imBL[j];
        imL[j] += reALL[j] * imBL[j] + imALL[j] * reBL[j];
        reR[j] += reARR[j] * reBR[j] - imARR[j] * imBR[j];
        imR[j] += reARR[j] * imBR[j] + imARR[j] * reBR[j];
    }
}

static inline void conv_cmul_2x4x2_first(
    float * __restrict reL,
    float * __restrict imL,
    float * __restrict reR,
    float * __restrict imR,
    const float * __restrict reALL,
    const float * __restrict imALL,
    const float * __restrict reALR,
    const float * __restrict imALR,
    const float * __restrict reARL,
    const float * __restrict imARL,
    const float * __restrict reARR,
    const float * __restrict imARR,
    const float * __restrict reBL,
    const float * __restrict imBL,
    const float * __restrict reBR,
    const float * __restrict imBR,
    unsigned int len)
{
    unsigned int j = 0;
#if JDSP_HAS_NEON
    for (; j + 3 < len; j += 4)
    {
        float32x4_t bLr  = vld1q_f32(reBL + j);
        float32x4_t bLi  = vld1q_f32(imBL + j);
        float32x4_t bRr  = vld1q_f32(reBR + j);
        float32x4_t bRi  = vld1q_f32(imBR + j);

        float32x4_t aLLr = vld1q_f32(reALL + j);
        float32x4_t aLLi = vld1q_f32(imALL + j);
        float32x4_t aRLr = vld1q_f32(reARL + j);
        float32x4_t aRLi = vld1q_f32(imARL + j);

        float32x4_t rL = jdsp_fmsq_f32(vmulq_f32(aRLr, bRr), aRLi, bRi);
        rL = jdsp_fmaq_f32(rL, aLLr, bLr);
        rL = jdsp_fmsq_f32(rL, aLLi, bLi);
        vst1q_f32(reL + j, rL);

        float32x4_t iL = jdsp_fmaq_f32(vmulq_f32(aRLi, bRr), aRLr, bRi);
        iL = jdsp_fmaq_f32(iL, aLLr, bLi);
        iL = jdsp_fmaq_f32(iL, aLLi, bLr);
        vst1q_f32(imL + j, iL);

        float32x4_t aLRr = vld1q_f32(reALR + j);
        float32x4_t aLRi = vld1q_f32(imALR + j);
        float32x4_t aRRr = vld1q_f32(reARR + j);
        float32x4_t aRRi = vld1q_f32(imARR + j);

        float32x4_t rR = jdsp_fmsq_f32(vmulq_f32(aLRr, bLr), aLRi, bLi);
        rR = jdsp_fmaq_f32(rR, aRRr, bRr);
        rR = jdsp_fmsq_f32(rR, aRRi, bRi);
        vst1q_f32(reR + j, rR);

        float32x4_t iR = jdsp_fmaq_f32(vmulq_f32(aLRi, bLr), aLRr, bLi);
        iR = jdsp_fmaq_f32(iR, aRRr, bRi);
        iR = jdsp_fmaq_f32(iR, aRRi, bRr);
        vst1q_f32(imR + j, iR);
    }
#endif
    for (; j < len; ++j)
    {
        float bLr = reBL[j], bLi = imBL[j], bRr = reBR[j], bRi = imBR[j];
        reL[j] = (reARL[j] * bRr - imARL[j] * bRi) + (reALL[j] * bLr - imALL[j] * bLi);
        imL[j] = (imARL[j] * bRr + reARL[j] * bRi) + (reALL[j] * bLi + imALL[j] * bLr);
        reR[j] = (reALR[j] * bLr - imALR[j] * bLi) + (reARR[j] * bRr - imARR[j] * bRi);
        imR[j] = (imALR[j] * bLr + reALR[j] * bLi) + (reARR[j] * bRi + imARR[j] * bRr);
    }
}

static inline void conv_cmul_2x4x2_acc(
    float * __restrict reL,
    float * __restrict imL,
    float * __restrict reR,
    float * __restrict imR,
    const float * __restrict reALL,
    const float * __restrict imALL,
    const float * __restrict reALR,
    const float * __restrict imALR,
    const float * __restrict reARL,
    const float * __restrict imARL,
    const float * __restrict reARR,
    const float * __restrict imARR,
    const float * __restrict reBL,
    const float * __restrict imBL,
    const float * __restrict reBR,
    const float * __restrict imBR,
    unsigned int len)
{
    unsigned int j = 0;
#if JDSP_HAS_NEON
    for (; j + 3 < len; j += 4)
    {
        float32x4_t bLr  = vld1q_f32(reBL + j);
        float32x4_t bLi  = vld1q_f32(imBL + j);
        float32x4_t bRr  = vld1q_f32(reBR + j);
        float32x4_t bRi  = vld1q_f32(imBR + j);

        float32x4_t aLLr = vld1q_f32(reALL + j);
        float32x4_t aLLi = vld1q_f32(imALL + j);
        float32x4_t aRLr = vld1q_f32(reARL + j);
        float32x4_t aRLi = vld1q_f32(imARL + j);

        float32x4_t rL = vld1q_f32(reL + j);
        rL = jdsp_fmaq_f32(rL, aRLr, bRr);
        rL = jdsp_fmsq_f32(rL, aRLi, bRi);
        rL = jdsp_fmaq_f32(rL, aLLr, bLr);
        rL = jdsp_fmsq_f32(rL, aLLi, bLi);
        vst1q_f32(reL + j, rL);

        float32x4_t iL = vld1q_f32(imL + j);
        iL = jdsp_fmaq_f32(iL, aRLi, bRr);
        iL = jdsp_fmaq_f32(iL, aRLr, bRi);
        iL = jdsp_fmaq_f32(iL, aLLr, bLi);
        iL = jdsp_fmaq_f32(iL, aLLi, bLr);
        vst1q_f32(imL + j, iL);

        float32x4_t aLRr = vld1q_f32(reALR + j);
        float32x4_t aLRi = vld1q_f32(imALR + j);
        float32x4_t aRRr = vld1q_f32(reARR + j);
        float32x4_t aRRi = vld1q_f32(imARR + j);

        float32x4_t rR = vld1q_f32(reR + j);
        rR = jdsp_fmaq_f32(rR, aLRr, bLr);
        rR = jdsp_fmsq_f32(rR, aLRi, bLi);
        rR = jdsp_fmaq_f32(rR, aRRr, bRr);
        rR = jdsp_fmsq_f32(rR, aRRi, bRi);
        vst1q_f32(reR + j, rR);

        float32x4_t iR = vld1q_f32(imR + j);
        iR = jdsp_fmaq_f32(iR, aLRi, bLr);
        iR = jdsp_fmaq_f32(iR, aLRr, bLi);
        iR = jdsp_fmaq_f32(iR, aRRr, bRi);
        iR = jdsp_fmaq_f32(iR, aRRi, bRr);
        vst1q_f32(imR + j, iR);
    }
#endif
    for (; j < len; ++j)
    {
        float bLr = reBL[j], bLi = imBL[j], bRr = reBR[j], bRi = imBR[j];
        reL[j] += (reARL[j] * bRr - imARL[j] * bRi) + (reALL[j] * bLr - imALL[j] * bLi);
        imL[j] += (imARL[j] * bRr + reARL[j] * bRi) + (reALL[j] * bLi + imALL[j] * bLr);
        reR[j] += (reALR[j] * bLr - imALR[j] * bLi) + (reARR[j] * bRr - imARR[j] * bRi);
        imR[j] += (imALR[j] * bLr + reALR[j] * bLi) + (reARR[j] * bRi + imARR[j] * bRr);
    }
}

static inline void conv_overlap_add_gain(
    float * __restrict dst,
    const float * __restrict a,
    const float * __restrict b,
    float gain,
    unsigned int len)
{
    unsigned int j = 0;
#if JDSP_HAS_NEON
    float32x4_t vg = vdupq_n_f32(gain);
    for (; j + 3 < len; j += 4)
    {
        float32x4_t va = vld1q_f32(a + j);
        float32x4_t vb = vld1q_f32(b + j);
        vst1q_f32(dst + j, vmulq_f32(vaddq_f32(va, vb), vg));
    }
#endif
    for (; j < len; ++j)
        dst[j] = (a[j] + b[j]) * gain;
}

static inline void conv_vec_add_inplace(
    float * __restrict dst,
    const float * __restrict src,
    unsigned int len)
{
    unsigned int j = 0;
#if JDSP_HAS_NEON
    for (; j + 3 < len; j += 4)
    {
        float32x4_t vd = vld1q_f32(dst + j);
        float32x4_t vs = vld1q_f32(src + j);
        vst1q_f32(dst + j, vaddq_f32(vd, vs));
    }
#endif
    for (; j < len; ++j)
        dst[j] += src[j];
}

#endif /* _FFTCONVOLVER_KERNELS_H_ */
