#include "FFTConvolver.h"
#include "FFTConvolverKernels.h"
#include <stdlib.h>
#include <string.h>
#include <float.h>
#include <math.h>
#include "../ns-eel.h"
#include "codelet.h"

extern void fhtbitReversalTbl(unsigned *dst, unsigned int n);
extern void fhtsinHalfTblFloat(float *dst, unsigned int n);

unsigned int upper_power_of_two(unsigned int v)
{
	v--;
	v |= v >> 1;
	v |= v >> 2;
	v |= v >> 4;
	v |= v >> 8;
	v |= v >> 16;
	return ++v;
}

static inline unsigned int conv_align4(unsigned int n)
{
	return (n + 3u) & ~3u;
}

static int select_fht_fn(unsigned int segSize, void (**out_fft)(float*, const float*))
{
	switch (segSize)
	{
	case 2: *out_fft = DFT2; return 1;
	case 4: *out_fft = DFT4; return 1;
	case 8: *out_fft = DFT8; return 1;
	case 16: *out_fft = DFT16; return 1;
	case 32: *out_fft = DFT32; return 1;
	case 64: *out_fft = DFT64; return 1;
	case 128: *out_fft = DFT128; return 1;
	case 256: *out_fft = DFT256; return 1;
	case 512: *out_fft = DFT512; return 1;
	case 1024: *out_fft = DFT1024; return 1;
	case 2048: *out_fft = DFT2048; return 1;
	case 4096: *out_fft = DFT4096; return 1;
	case 8192: *out_fft = DFT8192; return 1;
	case 16384: *out_fft = DFT16384; return 1;
	case 32768: *out_fft = DFT32768; return 1;
	case 65536: *out_fft = DFT65536; return 1;
	case 131072: *out_fft = DFT131072; return 1;
	case 262144: *out_fft = DFT262144; return 1;
	case 524288: *out_fft = DFT524288; return 1;
	case 1048576: *out_fft = DFT1048576; return 1;
	default: *out_fft = NULL; return 0;
	}
}

void FFTConvolver1x1Init(FFTConvolver1x1 *conv)
{
	memset(conv, 0, sizeof(*conv));
}
void FFTConvolver2x4x2Init(FFTConvolver2x4x2 *conv)
{
	memset(conv, 0, sizeof(*conv));
}
void FFTConvolver2x2Init(FFTConvolver2x2 *conv)
{
	memset(conv, 0, sizeof(*conv));
}
void FFTConvolver1x2Init(FFTConvolver1x2 *conv)
{
	memset(conv, 0, sizeof(*conv));
}

void FFTConvolver1x1Free(FFTConvolver1x1 *conv)
{
	free(conv->_slab);
	conv->_slab = 0;
	free(conv->_segmentsRe);
	free(conv->_segmentsIm);
	free(conv->_segmentsIRRe);
	free(conv->_segmentsIRIm);
	conv->_segmentsRe = 0;
	conv->_segmentsIm = 0;
	conv->_segmentsIRRe = 0;
	conv->_segmentsIRIm = 0;
	free(conv->_preMultiplied[0]);
	free(conv->_preMultiplied[1]);
	conv->_preMultiplied[0] = 0;
	conv->_preMultiplied[1] = 0;
	free(conv->bit);
	free(conv->sine);
	conv->bit = 0;
	conv->sine = 0;
	free(conv->_fftBuffer);
	conv->_fftBuffer = 0;
	free(conv->_overlap);
	conv->_overlap = 0;
	free(conv->_inputBuffer);
	conv->_inputBuffer = 0;
	conv->_blockSize = 0;
	conv->_segSize = 0;
	conv->_segCount = 0;
	conv->_segCountMinus1 = 0;
	conv->_fftComplexSize = 0;
	conv->_current = 0;
	conv->_inputBufferFill = 0;
	conv->fft = 0;
}

void FFTConvolver2x4x2Free(FFTConvolver2x4x2 *conv)
{
	free(conv->_slab);
	conv->_slab = 0;
	free(conv->_segmentsReLeft);
	free(conv->_segmentsImLeft);
	free(conv->_segmentsReRight);
	free(conv->_segmentsImRight);
	free(conv->_segmentsLLIRRe);
	free(conv->_segmentsLLIRIm);
	free(conv->_segmentsLRIRRe);
	free(conv->_segmentsLRIRIm);
	free(conv->_segmentsRLIRRe);
	free(conv->_segmentsRLIRIm);
	free(conv->_segmentsRRIRRe);
	free(conv->_segmentsRRIRIm);
	conv->_segmentsReLeft = 0;
	conv->_segmentsImLeft = 0;
	conv->_segmentsReRight = 0;
	conv->_segmentsImRight = 0;
	conv->_segmentsLLIRRe = 0;
	conv->_segmentsLLIRIm = 0;
	conv->_segmentsLRIRRe = 0;
	conv->_segmentsLRIRIm = 0;
	conv->_segmentsRLIRRe = 0;
	conv->_segmentsRLIRIm = 0;
	conv->_segmentsRRIRRe = 0;
	conv->_segmentsRRIRIm = 0;
	free(conv->_preMultiplied[0][0]);
	free(conv->_preMultiplied[0][1]);
	free(conv->_preMultiplied[1][0]);
	free(conv->_preMultiplied[1][1]);
	conv->_preMultiplied[0][0] = 0;
	conv->_preMultiplied[0][1] = 0;
	conv->_preMultiplied[1][0] = 0;
	conv->_preMultiplied[1][1] = 0;
	free(conv->bit);
	free(conv->sine);
	conv->bit = 0;
	conv->sine = 0;
	free(conv->_fftBuffer[0]);
	free(conv->_fftBuffer[1]);
	conv->_fftBuffer[0] = 0;
	conv->_fftBuffer[1] = 0;
	free(conv->_overlap[0]);
	free(conv->_overlap[1]);
	conv->_overlap[0] = 0;
	conv->_overlap[1] = 0;
	free(conv->_inputBuffer[0]);
	free(conv->_inputBuffer[1]);
	conv->_inputBuffer[0] = 0;
	conv->_inputBuffer[1] = 0;
	conv->_blockSize = 0;
	conv->_segSize = 0;
	conv->_segCount = 0;
	conv->_segCountMinus1 = 0;
	conv->_fftComplexSize = 0;
	conv->_current = 0;
	conv->_inputBufferFill = 0;
	conv->fft = 0;
}

void FFTConvolver2x2Free(FFTConvolver2x2 *conv)
{
	free(conv->_slab);
	conv->_slab = 0;
	free(conv->_segmentsReLeft);
	free(conv->_segmentsImLeft);
	free(conv->_segmentsReRight);
	free(conv->_segmentsImRight);
	free(conv->_segmentsLLIRRe);
	free(conv->_segmentsLLIRIm);
	free(conv->_segmentsRRIRRe);
	free(conv->_segmentsRRIRIm);
	conv->_segmentsReLeft = 0;
	conv->_segmentsImLeft = 0;
	conv->_segmentsReRight = 0;
	conv->_segmentsImRight = 0;
	conv->_segmentsLLIRRe = 0;
	conv->_segmentsLLIRIm = 0;
	conv->_segmentsRRIRRe = 0;
	conv->_segmentsRRIRIm = 0;
	free(conv->_preMultiplied[0][0]);
	free(conv->_preMultiplied[0][1]);
	free(conv->_preMultiplied[1][0]);
	free(conv->_preMultiplied[1][1]);
	conv->_preMultiplied[0][0] = 0;
	conv->_preMultiplied[0][1] = 0;
	conv->_preMultiplied[1][0] = 0;
	conv->_preMultiplied[1][1] = 0;
	free(conv->bit);
	free(conv->sine);
	conv->bit = 0;
	conv->sine = 0;
	free(conv->_fftBuffer[0]);
	free(conv->_fftBuffer[1]);
	conv->_fftBuffer[0] = 0;
	conv->_fftBuffer[1] = 0;
	free(conv->_overlap[0]);
	free(conv->_overlap[1]);
	conv->_overlap[0] = 0;
	conv->_overlap[1] = 0;
	free(conv->_inputBuffer[0]);
	free(conv->_inputBuffer[1]);
	conv->_inputBuffer[0] = 0;
	conv->_inputBuffer[1] = 0;
	conv->_blockSize = 0;
	conv->_segSize = 0;
	conv->_segCount = 0;
	conv->_segCountMinus1 = 0;
	conv->_fftComplexSize = 0;
	conv->_current = 0;
	conv->_inputBufferFill = 0;
	conv->fft = 0;
}

void FFTConvolver1x2Free(FFTConvolver1x2 *conv)
{
	free(conv->_slab);
	conv->_slab = 0;
	free(conv->_segmentsRe);
	free(conv->_segmentsIm);
	free(conv->_segmentsLLIRRe);
	free(conv->_segmentsLLIRIm);
	free(conv->_segmentsRRIRRe);
	free(conv->_segmentsRRIRIm);
	conv->_segmentsRe = 0;
	conv->_segmentsIm = 0;
	conv->_segmentsLLIRRe = 0;
	conv->_segmentsLLIRIm = 0;
	conv->_segmentsRRIRRe = 0;
	conv->_segmentsRRIRIm = 0;
	free(conv->_preMultiplied[0][0]);
	free(conv->_preMultiplied[0][1]);
	free(conv->_preMultiplied[1][0]);
	free(conv->_preMultiplied[1][1]);
	conv->_preMultiplied[0][0] = 0;
	conv->_preMultiplied[0][1] = 0;
	conv->_preMultiplied[1][0] = 0;
	conv->_preMultiplied[1][1] = 0;
	free(conv->bit);
	free(conv->sine);
	conv->bit = 0;
	conv->sine = 0;
	free(conv->_fftBuffer[0]);
	free(conv->_fftBuffer[1]);
	conv->_fftBuffer[0] = 0;
	conv->_fftBuffer[1] = 0;
	free(conv->_overlap[0]);
	free(conv->_overlap[1]);
	conv->_overlap[0] = 0;
	conv->_overlap[1] = 0;
	free(conv->_inputBuffer);
	conv->_inputBuffer = 0;
	conv->_blockSize = 0;
	conv->_segSize = 0;
	conv->_segCount = 0;
	conv->_segCountMinus1 = 0;
	conv->_fftComplexSize = 0;
	conv->_current = 0;
	conv->_inputBufferFill = 0;
	conv->fft = 0;
}

static void conv_encode_ir_segment(
	float * __restrict fftBuf,
	const unsigned int * __restrict bit,
	const float * __restrict sine,
	void (*fft)(float*, const float*),
	unsigned int blockSize,
	unsigned int segSize,
	unsigned int fftComplexSize,
	const float * __restrict ir,
	unsigned int irLen,
	unsigned int segIndex,
	float * __restrict dstRe,
	float * __restrict dstIm)
{
	const unsigned int start = segIndex * blockSize;
	const unsigned int remaining = start >= irLen ? 0 : irLen - start;
	const unsigned int sizeCopy = (remaining >= blockSize) ? blockSize : remaining;
	conv_bitrev_zeropad_ir_1ch(fftBuf, ir + start, bit, sizeCopy, blockSize);
	fft(fftBuf, sine);
	conv_hartley_to_cplx_ir_1ch(dstRe, dstIm, fftBuf, segSize, fftComplexSize);
}

int FFTConvolver1x1LoadImpulseResponse(FFTConvolver1x1 *conv, unsigned int blockSize, const float* ir, unsigned int irLen)
{
	if (blockSize == 0 || irLen == 0 || !ir)
		return 0;

	if (conv->bit)
		FFTConvolver1x1Free(conv);

	conv->_blockSize = upper_power_of_two(blockSize);
	if (conv->_blockSize == 0 || conv->_blockSize > 524288u)
	{
		FFTConvolver1x1Free(conv);
		return 0;
	}
	conv->_segSize = 2u * conv->_blockSize;
	if (!select_fht_fn(conv->_segSize, &conv->fft))
	{
		FFTConvolver1x1Free(conv);
		return 0;
	}
	conv->_segCount = (unsigned int)ceil((double)irLen / (double)conv->_blockSize);
	conv->_segCountMinus1 = conv->_segCount - 1;
	conv->_fftComplexSize = (conv->_segSize >> 1) + 1;

	conv->bit = (unsigned int*)malloc(conv->_segSize * sizeof(unsigned int));
	conv->sine = (float*)malloc(conv->_segSize * sizeof(float));
	conv->_fftBuffer = (float*)malloc(conv->_segSize * sizeof(float));
	conv->_segmentsRe = (float**)malloc(conv->_segCount * sizeof(float*));
	conv->_segmentsIm = (float**)malloc(conv->_segCount * sizeof(float*));
	conv->_segmentsIRRe = (float**)malloc(conv->_segCount * sizeof(float*));
	conv->_segmentsIRIm = (float**)malloc(conv->_segCount * sizeof(float*));
	const size_t stride = conv_align4(conv->_fftComplexSize);
	conv->_slab = (float*)calloc((size_t)4 * conv->_segCount * stride, sizeof(float));
	conv->_preMultiplied[0] = (float*)calloc(conv->_fftComplexSize, sizeof(float));
	conv->_preMultiplied[1] = (float*)calloc(conv->_fftComplexSize, sizeof(float));
	conv->_overlap = (float*)calloc(conv->_blockSize, sizeof(float));
	conv->_inputBuffer = (float*)calloc(conv->_blockSize, sizeof(float));
	if (!conv->bit || !conv->sine || !conv->_fftBuffer ||
		!conv->_segmentsRe || !conv->_segmentsIm || !conv->_segmentsIRRe || !conv->_segmentsIRIm ||
		!conv->_slab || !conv->_preMultiplied[0] || !conv->_preMultiplied[1] ||
		!conv->_overlap || !conv->_inputBuffer)
	{
		FFTConvolver1x1Free(conv);
		return 0;
	}

	fhtbitReversalTbl(conv->bit, conv->_segSize);
	fhtsinHalfTblFloat(conv->sine, conv->_segSize);

	float *p = conv->_slab;
	for (unsigned int i = 0; i < conv->_segCount; ++i)
	{
		conv->_segmentsRe[i] = p; p += stride;
		conv->_segmentsIm[i] = p; p += stride;
		conv->_segmentsIRRe[i] = p; p += stride;
		conv->_segmentsIRIm[i] = p; p += stride;
		conv_encode_ir_segment(conv->_fftBuffer, conv->bit, conv->sine, conv->fft,
			conv->_blockSize, conv->_segSize, conv->_fftComplexSize,
			ir, irLen, i, conv->_segmentsIRRe[i], conv->_segmentsIRIm[i]);
	}

	conv->_inputBufferFill = 0;
	conv->_current = 0;
	conv->gain = 1.0f / ((float)conv->_segSize * 2.0f);
	return 1;
}

int FFTConvolver1x1RefreshImpulseResponse(FFTConvolver1x1 *conv, unsigned int blockSize, const float* ir, unsigned int irLen)
{
	if (blockSize == 0 || irLen == 0 || !ir || !conv->fft)
		return 0;
	for (unsigned int i = 0; i < conv->_segCount; ++i)
	{
		conv_encode_ir_segment(conv->_fftBuffer, conv->bit, conv->sine, conv->fft,
			conv->_blockSize, conv->_segSize, conv->_fftComplexSize,
			ir, irLen, i, conv->_segmentsIRRe[i], conv->_segmentsIRIm[i]);
	}
	return 1;
}

int FFTConvolver2x4x2LoadImpulseResponse(FFTConvolver2x4x2 *conv, unsigned int blockSize, const float* irLL, const float* irLR, const float* irRL, const float* irRR, unsigned int irLen)
{
	if (blockSize == 0 || irLen == 0 || !irLL || !irLR || !irRL || !irRR)
		return 0;

	if (conv->bit)
		FFTConvolver2x4x2Free(conv);

	conv->_blockSize = upper_power_of_two(blockSize);
	if (conv->_blockSize == 0 || conv->_blockSize > 524288u)
	{
		FFTConvolver2x4x2Free(conv);
		return 0;
	}
	conv->_segSize = 2u * conv->_blockSize;
	if (!select_fht_fn(conv->_segSize, &conv->fft))
	{
		FFTConvolver2x4x2Free(conv);
		return 0;
	}
	conv->_segCount = (unsigned int)ceil((double)irLen / (double)conv->_blockSize);
	conv->_segCountMinus1 = conv->_segCount - 1;
	conv->_fftComplexSize = (conv->_segSize >> 1) + 1;

	conv->bit = (unsigned int*)malloc(conv->_segSize * sizeof(unsigned int));
	conv->sine = (float*)malloc(conv->_segSize * sizeof(float));
	conv->_fftBuffer[0] = (float*)malloc(conv->_segSize * sizeof(float));
	conv->_fftBuffer[1] = (float*)malloc(conv->_segSize * sizeof(float));
	conv->_segmentsReLeft = (float**)malloc(conv->_segCount * sizeof(float*));
	conv->_segmentsImLeft = (float**)malloc(conv->_segCount * sizeof(float*));
	conv->_segmentsReRight = (float**)malloc(conv->_segCount * sizeof(float*));
	conv->_segmentsImRight = (float**)malloc(conv->_segCount * sizeof(float*));
	conv->_segmentsLLIRRe = (float**)malloc(conv->_segCount * sizeof(float*));
	conv->_segmentsLLIRIm = (float**)malloc(conv->_segCount * sizeof(float*));
	conv->_segmentsLRIRRe = (float**)malloc(conv->_segCount * sizeof(float*));
	conv->_segmentsLRIRIm = (float**)malloc(conv->_segCount * sizeof(float*));
	conv->_segmentsRLIRRe = (float**)malloc(conv->_segCount * sizeof(float*));
	conv->_segmentsRLIRIm = (float**)malloc(conv->_segCount * sizeof(float*));
	conv->_segmentsRRIRRe = (float**)malloc(conv->_segCount * sizeof(float*));
	conv->_segmentsRRIRIm = (float**)malloc(conv->_segCount * sizeof(float*));
	const size_t stride = conv_align4(conv->_fftComplexSize);
	conv->_slab = (float*)calloc((size_t)12 * conv->_segCount * stride, sizeof(float));
	conv->_preMultiplied[0][0] = (float*)calloc(conv->_fftComplexSize, sizeof(float));
	conv->_preMultiplied[0][1] = (float*)calloc(conv->_fftComplexSize, sizeof(float));
	conv->_preMultiplied[1][0] = (float*)calloc(conv->_fftComplexSize, sizeof(float));
	conv->_preMultiplied[1][1] = (float*)calloc(conv->_fftComplexSize, sizeof(float));
	conv->_overlap[0] = (float*)calloc(conv->_blockSize, sizeof(float));
	conv->_overlap[1] = (float*)calloc(conv->_blockSize, sizeof(float));
	conv->_inputBuffer[0] = (float*)calloc(conv->_blockSize, sizeof(float));
	conv->_inputBuffer[1] = (float*)calloc(conv->_blockSize, sizeof(float));
	if (!conv->bit || !conv->sine || !conv->_fftBuffer[0] || !conv->_fftBuffer[1] ||
		!conv->_segmentsReLeft || !conv->_segmentsImLeft || !conv->_segmentsReRight || !conv->_segmentsImRight ||
		!conv->_segmentsLLIRRe || !conv->_segmentsLLIRIm || !conv->_segmentsLRIRRe || !conv->_segmentsLRIRIm ||
		!conv->_segmentsRLIRRe || !conv->_segmentsRLIRIm || !conv->_segmentsRRIRRe || !conv->_segmentsRRIRIm ||
		!conv->_slab || !conv->_preMultiplied[0][0] || !conv->_preMultiplied[0][1] ||
		!conv->_preMultiplied[1][0] || !conv->_preMultiplied[1][1] ||
		!conv->_overlap[0] || !conv->_overlap[1] || !conv->_inputBuffer[0] || !conv->_inputBuffer[1])
	{
		FFTConvolver2x4x2Free(conv);
		return 0;
	}

	fhtbitReversalTbl(conv->bit, conv->_segSize);
	fhtsinHalfTblFloat(conv->sine, conv->_segSize);

	float *p = conv->_slab;
	for (unsigned int i = 0; i < conv->_segCount; ++i)
	{
		conv->_segmentsReLeft[i] = p; p += stride;
		conv->_segmentsImLeft[i] = p; p += stride;
		conv->_segmentsReRight[i] = p; p += stride;
		conv->_segmentsImRight[i] = p; p += stride;
		conv->_segmentsLLIRRe[i] = p; p += stride;
		conv->_segmentsLLIRIm[i] = p; p += stride;
		conv->_segmentsLRIRRe[i] = p; p += stride;
		conv->_segmentsLRIRIm[i] = p; p += stride;
		conv->_segmentsRLIRRe[i] = p; p += stride;
		conv->_segmentsRLIRIm[i] = p; p += stride;
		conv->_segmentsRRIRRe[i] = p; p += stride;
		conv->_segmentsRRIRIm[i] = p; p += stride;

		conv_encode_ir_segment(conv->_fftBuffer[0], conv->bit, conv->sine, conv->fft,
			conv->_blockSize, conv->_segSize, conv->_fftComplexSize,
			irLL, irLen, i, conv->_segmentsLLIRRe[i], conv->_segmentsLLIRIm[i]);
		conv_encode_ir_segment(conv->_fftBuffer[0], conv->bit, conv->sine, conv->fft,
			conv->_blockSize, conv->_segSize, conv->_fftComplexSize,
			irLR, irLen, i, conv->_segmentsLRIRRe[i], conv->_segmentsLRIRIm[i]);
		conv_encode_ir_segment(conv->_fftBuffer[0], conv->bit, conv->sine, conv->fft,
			conv->_blockSize, conv->_segSize, conv->_fftComplexSize,
			irRL, irLen, i, conv->_segmentsRLIRRe[i], conv->_segmentsRLIRIm[i]);
		conv_encode_ir_segment(conv->_fftBuffer[0], conv->bit, conv->sine, conv->fft,
			conv->_blockSize, conv->_segSize, conv->_fftComplexSize,
			irRR, irLen, i, conv->_segmentsRRIRRe[i], conv->_segmentsRRIRIm[i]);
	}

	conv->_inputBufferFill = 0;
	conv->_current = 0;
	conv->gain = 1.0f / ((float)conv->_segSize * 2.0f);
	return 1;
}

int FFTConvolver2x2LoadImpulseResponse(FFTConvolver2x2 *conv, unsigned int blockSize, const float* irL, const float* irR, unsigned int irLen)
{
	if (blockSize == 0 || irLen == 0 || !irL || !irR)
		return 0;

	if (conv->bit)
		FFTConvolver2x2Free(conv);

	conv->_blockSize = upper_power_of_two(blockSize);
	if (conv->_blockSize == 0 || conv->_blockSize > 524288u)
	{
		FFTConvolver2x2Free(conv);
		return 0;
	}
	conv->_segSize = 2u * conv->_blockSize;
	if (!select_fht_fn(conv->_segSize, &conv->fft))
	{
		FFTConvolver2x2Free(conv);
		return 0;
	}
	conv->_segCount = (unsigned int)ceil((double)irLen / (double)conv->_blockSize);
	conv->_segCountMinus1 = conv->_segCount - 1;
	conv->_fftComplexSize = (conv->_segSize >> 1) + 1;

	conv->bit = (unsigned int*)malloc(conv->_segSize * sizeof(unsigned int));
	conv->sine = (float*)malloc(conv->_segSize * sizeof(float));
	conv->_fftBuffer[0] = (float*)malloc(conv->_segSize * sizeof(float));
	conv->_fftBuffer[1] = (float*)malloc(conv->_segSize * sizeof(float));
	conv->_segmentsReLeft = (float**)malloc(conv->_segCount * sizeof(float*));
	conv->_segmentsImLeft = (float**)malloc(conv->_segCount * sizeof(float*));
	conv->_segmentsReRight = (float**)malloc(conv->_segCount * sizeof(float*));
	conv->_segmentsImRight = (float**)malloc(conv->_segCount * sizeof(float*));
	conv->_segmentsLLIRRe = (float**)malloc(conv->_segCount * sizeof(float*));
	conv->_segmentsLLIRIm = (float**)malloc(conv->_segCount * sizeof(float*));
	conv->_segmentsRRIRRe = (float**)malloc(conv->_segCount * sizeof(float*));
	conv->_segmentsRRIRIm = (float**)malloc(conv->_segCount * sizeof(float*));
	const size_t stride = conv_align4(conv->_fftComplexSize);
	conv->_slab = (float*)calloc((size_t)8 * conv->_segCount * stride, sizeof(float));
	conv->_preMultiplied[0][0] = (float*)calloc(conv->_fftComplexSize, sizeof(float));
	conv->_preMultiplied[0][1] = (float*)calloc(conv->_fftComplexSize, sizeof(float));
	conv->_preMultiplied[1][0] = (float*)calloc(conv->_fftComplexSize, sizeof(float));
	conv->_preMultiplied[1][1] = (float*)calloc(conv->_fftComplexSize, sizeof(float));
	conv->_overlap[0] = (float*)calloc(conv->_blockSize, sizeof(float));
	conv->_overlap[1] = (float*)calloc(conv->_blockSize, sizeof(float));
	conv->_inputBuffer[0] = (float*)calloc(conv->_blockSize, sizeof(float));
	conv->_inputBuffer[1] = (float*)calloc(conv->_blockSize, sizeof(float));
	if (!conv->bit || !conv->sine || !conv->_fftBuffer[0] || !conv->_fftBuffer[1] ||
		!conv->_segmentsReLeft || !conv->_segmentsImLeft || !conv->_segmentsReRight || !conv->_segmentsImRight ||
		!conv->_segmentsLLIRRe || !conv->_segmentsLLIRIm || !conv->_segmentsRRIRRe || !conv->_segmentsRRIRIm ||
		!conv->_slab || !conv->_preMultiplied[0][0] || !conv->_preMultiplied[0][1] ||
		!conv->_preMultiplied[1][0] || !conv->_preMultiplied[1][1] ||
		!conv->_overlap[0] || !conv->_overlap[1] || !conv->_inputBuffer[0] || !conv->_inputBuffer[1])
	{
		FFTConvolver2x2Free(conv);
		return 0;
	}

	fhtbitReversalTbl(conv->bit, conv->_segSize);
	fhtsinHalfTblFloat(conv->sine, conv->_segSize);

	float *p = conv->_slab;
	for (unsigned int i = 0; i < conv->_segCount; ++i)
	{
		conv->_segmentsReLeft[i] = p; p += stride;
		conv->_segmentsImLeft[i] = p; p += stride;
		conv->_segmentsReRight[i] = p; p += stride;
		conv->_segmentsImRight[i] = p; p += stride;
		conv->_segmentsLLIRRe[i] = p; p += stride;
		conv->_segmentsLLIRIm[i] = p; p += stride;
		conv->_segmentsRRIRRe[i] = p; p += stride;
		conv->_segmentsRRIRIm[i] = p; p += stride;

		conv_encode_ir_segment(conv->_fftBuffer[0], conv->bit, conv->sine, conv->fft,
			conv->_blockSize, conv->_segSize, conv->_fftComplexSize,
			irL, irLen, i, conv->_segmentsLLIRRe[i], conv->_segmentsLLIRIm[i]);
		conv_encode_ir_segment(conv->_fftBuffer[0], conv->bit, conv->sine, conv->fft,
			conv->_blockSize, conv->_segSize, conv->_fftComplexSize,
			irR, irLen, i, conv->_segmentsRRIRRe[i], conv->_segmentsRRIRIm[i]);
	}

	conv->_inputBufferFill = 0;
	conv->_current = 0;
	conv->gain = 1.0f / ((float)conv->_segSize * 2.0f);
	return 1;
}

void FFTConvolver2x2RefreshImpulseResponse(FFTConvolver2x2 *conv1, FFTConvolver2x2 *conv2, const float* irL, const float* irR, unsigned int irLen)
{
	if (!conv1 || !conv2 || !conv1->fft || !irL || !irR)
		return;
	for (unsigned int i = 0; i < conv1->_segCount; ++i)
	{
		conv_encode_ir_segment(conv1->_fftBuffer[0], conv1->bit, conv1->sine, conv1->fft,
			conv1->_blockSize, conv1->_segSize, conv1->_fftComplexSize,
			irL, irLen, i, conv2->_segmentsLLIRRe[i], conv2->_segmentsLLIRIm[i]);
		conv_encode_ir_segment(conv1->_fftBuffer[0], conv1->bit, conv1->sine, conv1->fft,
			conv1->_blockSize, conv1->_segSize, conv1->_fftComplexSize,
			irR, irLen, i, conv2->_segmentsRRIRRe[i], conv2->_segmentsRRIRIm[i]);
	}
}

int FFTConvolver1x2LoadImpulseResponse(FFTConvolver1x2 *conv, unsigned int blockSize, const float* irL, const float* irR, unsigned int irLen)
{
	if (blockSize == 0 || irLen == 0 || !irL || !irR)
		return 0;

	if (conv->bit)
		FFTConvolver1x2Free(conv);

	conv->_blockSize = upper_power_of_two(blockSize);
	if (conv->_blockSize == 0 || conv->_blockSize > 524288u)
	{
		FFTConvolver1x2Free(conv);
		return 0;
	}
	conv->_segSize = 2u * conv->_blockSize;
	if (!select_fht_fn(conv->_segSize, &conv->fft))
	{
		FFTConvolver1x2Free(conv);
		return 0;
	}
	conv->_segCount = (unsigned int)ceil((double)irLen / (double)conv->_blockSize);
	conv->_segCountMinus1 = conv->_segCount - 1;
	conv->_fftComplexSize = (conv->_segSize >> 1) + 1;

	conv->bit = (unsigned int*)malloc(conv->_segSize * sizeof(unsigned int));
	conv->sine = (float*)malloc(conv->_segSize * sizeof(float));
	conv->_fftBuffer[0] = (float*)malloc(conv->_segSize * sizeof(float));
	conv->_fftBuffer[1] = (float*)malloc(conv->_segSize * sizeof(float));
	conv->_segmentsRe = (float**)malloc(conv->_segCount * sizeof(float*));
	conv->_segmentsIm = (float**)malloc(conv->_segCount * sizeof(float*));
	conv->_segmentsLLIRRe = (float**)malloc(conv->_segCount * sizeof(float*));
	conv->_segmentsLLIRIm = (float**)malloc(conv->_segCount * sizeof(float*));
	conv->_segmentsRRIRRe = (float**)malloc(conv->_segCount * sizeof(float*));
	conv->_segmentsRRIRIm = (float**)malloc(conv->_segCount * sizeof(float*));
	const size_t stride = conv_align4(conv->_fftComplexSize);
	conv->_slab = (float*)calloc((size_t)6 * conv->_segCount * stride, sizeof(float));
	conv->_preMultiplied[0][0] = (float*)calloc(conv->_fftComplexSize, sizeof(float));
	conv->_preMultiplied[0][1] = (float*)calloc(conv->_fftComplexSize, sizeof(float));
	conv->_preMultiplied[1][0] = (float*)calloc(conv->_fftComplexSize, sizeof(float));
	conv->_preMultiplied[1][1] = (float*)calloc(conv->_fftComplexSize, sizeof(float));
	conv->_overlap[0] = (float*)calloc(conv->_blockSize, sizeof(float));
	conv->_overlap[1] = (float*)calloc(conv->_blockSize, sizeof(float));
	conv->_inputBuffer = (float*)calloc(conv->_blockSize, sizeof(float));
	if (!conv->bit || !conv->sine || !conv->_fftBuffer[0] || !conv->_fftBuffer[1] ||
		!conv->_segmentsRe || !conv->_segmentsIm ||
		!conv->_segmentsLLIRRe || !conv->_segmentsLLIRIm || !conv->_segmentsRRIRRe || !conv->_segmentsRRIRIm ||
		!conv->_slab || !conv->_preMultiplied[0][0] || !conv->_preMultiplied[0][1] ||
		!conv->_preMultiplied[1][0] || !conv->_preMultiplied[1][1] ||
		!conv->_overlap[0] || !conv->_overlap[1] || !conv->_inputBuffer)
	{
		FFTConvolver1x2Free(conv);
		return 0;
	}

	fhtbitReversalTbl(conv->bit, conv->_segSize);
	fhtsinHalfTblFloat(conv->sine, conv->_segSize);

	float *p = conv->_slab;
	for (unsigned int i = 0; i < conv->_segCount; ++i)
	{
		conv->_segmentsRe[i] = p; p += stride;
		conv->_segmentsIm[i] = p; p += stride;
		conv->_segmentsLLIRRe[i] = p; p += stride;
		conv->_segmentsLLIRIm[i] = p; p += stride;
		conv->_segmentsRRIRRe[i] = p; p += stride;
		conv->_segmentsRRIRIm[i] = p; p += stride;

		conv_encode_ir_segment(conv->_fftBuffer[0], conv->bit, conv->sine, conv->fft,
			conv->_blockSize, conv->_segSize, conv->_fftComplexSize,
			irL, irLen, i, conv->_segmentsLLIRRe[i], conv->_segmentsLLIRIm[i]);
		conv_encode_ir_segment(conv->_fftBuffer[0], conv->bit, conv->sine, conv->fft,
			conv->_blockSize, conv->_segSize, conv->_fftComplexSize,
			irR, irLen, i, conv->_segmentsRRIRRe[i], conv->_segmentsRRIRIm[i]);
	}

	conv->_inputBufferFill = 0;
	conv->_current = 0;
	conv->gain = 1.0f / ((float)conv->_segSize * 2.0f);
	return 1;
}

void FFTConvolver1x1Process(FFTConvolver1x1 *conv, const float* input, float* output, unsigned int len)
{
	unsigned int j, symIdx;
	unsigned int processed = 0;
	while (processed < len)
	{
		const int inputBufferWasEmpty = (conv->_inputBufferFill == 0);
		const unsigned int processing = min(len - processed, conv->_blockSize - conv->_inputBufferFill);
		const unsigned int inputBufferPos = conv->_inputBufferFill;
		memcpy(conv->_inputBuffer + inputBufferPos, input + processed, processing * sizeof(float));

		// Forward FFT
		conv_bitrev_zeropad_1ch(conv->_fftBuffer, conv->_inputBuffer, conv->bit, conv->_blockSize);
		conv->fft(conv->_fftBuffer, conv->sine);
		conv_hartley_to_cplx_1ch(conv->_segmentsRe[conv->_current], conv->_segmentsIm[conv->_current],
			conv->_fftBuffer, conv->_segSize, conv->_fftComplexSize);

		// Complex multiplication
		const float *reA, *imA, *reB, *imB;
		if (inputBufferWasEmpty && conv->_segCount > 1)
		{
			unsigned int segFrameIndex = (conv->_current + 1) % conv->_segCount;
			conv_cmul_1x1_first(conv->_preMultiplied[0], conv->_preMultiplied[1],
				conv->_segmentsIRRe[1], conv->_segmentsIRIm[1],
				conv->_segmentsRe[segFrameIndex], conv->_segmentsIm[segFrameIndex],
				conv->_fftComplexSize);
			for (unsigned int i = 2; i < conv->_segCount; ++i)
			{
				segFrameIndex = (conv->_current + i) % conv->_segCount;
				conv_cmul_1x1_acc(conv->_preMultiplied[0], conv->_preMultiplied[1],
					conv->_segmentsIRRe[i], conv->_segmentsIRIm[i],
					conv->_segmentsRe[segFrameIndex], conv->_segmentsIm[segFrameIndex],
					conv->_fftComplexSize);
			}
		}
		reA = conv->_segmentsIRRe[0];
		imA = conv->_segmentsIRIm[0];
		reB = conv->_segmentsRe[conv->_current];
		imB = conv->_segmentsIm[conv->_current];
		const float *srcRe = conv->_preMultiplied[0];
		const float *srcIm = conv->_preMultiplied[1];
		conv->_fftBuffer[0] = reB[0] * reA[0] + srcRe[0];
		for (j = 1; j < conv->_fftComplexSize; ++j)
		{
			symIdx = conv->_segSize - j;
			float real = reB[j] * reA[j] - imB[j] * imA[j] + srcRe[j];
			float imag = reB[j] * imA[j] + imB[j] * reA[j] + srcIm[j];
			conv->_fftBuffer[conv->bit[j]] = (real + imag) * 0.5f;
			conv->_fftBuffer[conv->bit[symIdx]] = (real - imag) * 0.5f;
		}
		// Backward FFT
		conv->fft(conv->_fftBuffer, conv->sine);

		// Add overlap
		conv_overlap_add_gain(output + processed, conv->_fftBuffer + inputBufferPos, conv->_overlap + inputBufferPos, conv->gain, processing);

		// Input buffer full => Next block
		conv->_inputBufferFill += processing;
		if (conv->_inputBufferFill == conv->_blockSize)
		{
			memset(conv->_inputBuffer, 0, conv->_blockSize * sizeof(float));
			conv->_inputBufferFill = 0;
			memcpy(conv->_overlap, conv->_fftBuffer + conv->_blockSize, conv->_blockSize * sizeof(float));
			conv->_current = (conv->_current > 0) ? (conv->_current - 1) : conv->_segCountMinus1;
		}
		processed += processing;
	}
}

void FFTConvolver2x4x2Process(FFTConvolver2x4x2 *conv, const float* x1, const float* x2, float* y1, float* y2, unsigned int len)
{
	unsigned int j, symIdx;
	unsigned int processed = 0;
	while (processed < len)
	{
		const int inputBufferWasEmpty = (conv->_inputBufferFill == 0);
		const unsigned int processing = min(len - processed, conv->_blockSize - conv->_inputBufferFill);
		const unsigned int inputBufferPos = conv->_inputBufferFill;
		memcpy(conv->_inputBuffer[0] + inputBufferPos, x1 + processed, processing * sizeof(float));
		memcpy(conv->_inputBuffer[1] + inputBufferPos, x2 + processed, processing * sizeof(float));

		// Forward FFT
		conv_bitrev_zeropad_2ch(conv->_fftBuffer[0], conv->_fftBuffer[1],
			conv->_inputBuffer[0], conv->_inputBuffer[1], conv->bit, conv->_blockSize);
		conv->fft(conv->_fftBuffer[0], conv->sine);
		conv->fft(conv->_fftBuffer[1], conv->sine);
		conv_hartley_to_cplx_2ch(
			conv->_segmentsReLeft[conv->_current], conv->_segmentsImLeft[conv->_current],
			conv->_segmentsReRight[conv->_current], conv->_segmentsImRight[conv->_current],
			conv->_fftBuffer[0], conv->_fftBuffer[1], conv->_segSize, conv->_fftComplexSize);

		// Complex multiplication
		if (inputBufferWasEmpty && conv->_segCount > 1)
		{
			unsigned int segFrameIndex = (conv->_current + 1) % conv->_segCount;
			conv_cmul_2x4x2_first(
				conv->_preMultiplied[0][0], conv->_preMultiplied[0][1],
				conv->_preMultiplied[1][0], conv->_preMultiplied[1][1],
				conv->_segmentsLLIRRe[1], conv->_segmentsLLIRIm[1],
				conv->_segmentsLRIRRe[1], conv->_segmentsLRIRIm[1],
				conv->_segmentsRLIRRe[1], conv->_segmentsRLIRIm[1],
				conv->_segmentsRRIRRe[1], conv->_segmentsRRIRIm[1],
				conv->_segmentsReLeft[segFrameIndex], conv->_segmentsImLeft[segFrameIndex],
				conv->_segmentsReRight[segFrameIndex], conv->_segmentsImRight[segFrameIndex],
				conv->_fftComplexSize);
			for (unsigned int i = 2; i < conv->_segCount; ++i)
			{
				segFrameIndex = (conv->_current + i) % conv->_segCount;
				conv_cmul_2x4x2_acc(
					conv->_preMultiplied[0][0], conv->_preMultiplied[0][1],
					conv->_preMultiplied[1][0], conv->_preMultiplied[1][1],
					conv->_segmentsLLIRRe[i], conv->_segmentsLLIRIm[i],
					conv->_segmentsLRIRRe[i], conv->_segmentsLRIRIm[i],
					conv->_segmentsRLIRRe[i], conv->_segmentsRLIRIm[i],
					conv->_segmentsRRIRRe[i], conv->_segmentsRRIRIm[i],
					conv->_segmentsReLeft[segFrameIndex], conv->_segmentsImLeft[segFrameIndex],
					conv->_segmentsReRight[segFrameIndex], conv->_segmentsImRight[segFrameIndex],
					conv->_fftComplexSize);
			}
		}
		const float *reALL = conv->_segmentsLLIRRe[0];
		const float *imALL = conv->_segmentsLLIRIm[0];
		const float *reALR = conv->_segmentsLRIRRe[0];
		const float *imALR = conv->_segmentsLRIRIm[0];
		const float *reARL = conv->_segmentsRLIRRe[0];
		const float *imARL = conv->_segmentsRLIRIm[0];
		const float *reARR = conv->_segmentsRRIRRe[0];
		const float *imARR = conv->_segmentsRRIRIm[0];
		const float *reBLeft = conv->_segmentsReLeft[conv->_current];
		const float *imBLeft = conv->_segmentsImLeft[conv->_current];
		const float *reBRight = conv->_segmentsReRight[conv->_current];
		const float *imBRight = conv->_segmentsImRight[conv->_current];
		const float *src1Re = conv->_preMultiplied[0][0];
		const float *src1Im = conv->_preMultiplied[0][1];
		const float *src2Re = conv->_preMultiplied[1][0];
		const float *src2Im = conv->_preMultiplied[1][1];
		conv->_fftBuffer[0][0] = (reARL[0] * reBRight[0]) + (reALL[0] * reBLeft[0]) + src1Re[0];
		conv->_fftBuffer[1][0] = (reALR[0] * reBLeft[0]) + (reARR[0] * reBRight[0]) + src2Re[0];
		for (j = 1; j < conv->_fftComplexSize; ++j)
		{
			symIdx = conv->_segSize - j;
			float realL = (reARL[j] * reBRight[j] - imARL[j] * imBRight[j]) + (reALL[j] * reBLeft[j] - imALL[j] * imBLeft[j]) + src1Re[j];
			float imagL = (imARL[j] * reBRight[j] + reARL[j] * imBRight[j]) + (reALL[j] * imBLeft[j] + imALL[j] * reBLeft[j]) + src1Im[j];
			float realR = (reALR[j] * reBLeft[j] - imALR[j] * imBLeft[j]) + (reARR[j] * reBRight[j] - imARR[j] * imBRight[j]) + src2Re[j];
			float imagR = (imALR[j] * reBLeft[j] + reALR[j] * imBLeft[j]) + (reARR[j] * imBRight[j] + imARR[j] * reBRight[j]) + src2Im[j];
			conv->_fftBuffer[0][conv->bit[j]] = (realL + imagL) * 0.5f;
			conv->_fftBuffer[0][conv->bit[symIdx]] = (realL - imagL) * 0.5f;
			conv->_fftBuffer[1][conv->bit[j]] = (realR + imagR) * 0.5f;
			conv->_fftBuffer[1][conv->bit[symIdx]] = (realR - imagR) * 0.5f;
		}
		// Backward FFT
		conv->fft(conv->_fftBuffer[0], conv->sine);
		conv->fft(conv->_fftBuffer[1], conv->sine);

		// Add overlap
		conv_overlap_add_gain(y1 + processed, conv->_fftBuffer[0] + inputBufferPos, conv->_overlap[0] + inputBufferPos, conv->gain, processing);
		conv_overlap_add_gain(y2 + processed, conv->_fftBuffer[1] + inputBufferPos, conv->_overlap[1] + inputBufferPos, conv->gain, processing);

		// Input buffer full => Next block
		conv->_inputBufferFill += processing;
		if (conv->_inputBufferFill == conv->_blockSize)
		{
			memset(conv->_inputBuffer[0], 0, conv->_blockSize * sizeof(float));
			memset(conv->_inputBuffer[1], 0, conv->_blockSize * sizeof(float));
			conv->_inputBufferFill = 0;
			memcpy(conv->_overlap[0], conv->_fftBuffer[0] + conv->_blockSize, conv->_blockSize * sizeof(float));
			memcpy(conv->_overlap[1], conv->_fftBuffer[1] + conv->_blockSize, conv->_blockSize * sizeof(float));
			conv->_current = (conv->_current > 0) ? (conv->_current - 1) : conv->_segCountMinus1;
		}
		processed += processing;
	}
}

void FFTConvolver2x2Process(FFTConvolver2x2 *conv, const float* x1, const float* x2, float* y1, float* y2, unsigned int len)
{
	unsigned int j, symIdx;
	unsigned int processed = 0;
	while (processed < len)
	{
		const int inputBufferWasEmpty = (conv->_inputBufferFill == 0);
		const unsigned int processing = min(len - processed, conv->_blockSize - conv->_inputBufferFill);
		const unsigned int inputBufferPos = conv->_inputBufferFill;
		memcpy(conv->_inputBuffer[0] + inputBufferPos, x1 + processed, processing * sizeof(float));
		memcpy(conv->_inputBuffer[1] + inputBufferPos, x2 + processed, processing * sizeof(float));

		// Forward FFT
		conv_bitrev_zeropad_2ch(conv->_fftBuffer[0], conv->_fftBuffer[1],
			conv->_inputBuffer[0], conv->_inputBuffer[1], conv->bit, conv->_blockSize);
		conv->fft(conv->_fftBuffer[0], conv->sine);
		conv->fft(conv->_fftBuffer[1], conv->sine);
		conv_hartley_to_cplx_2ch(
			conv->_segmentsReLeft[conv->_current], conv->_segmentsImLeft[conv->_current],
			conv->_segmentsReRight[conv->_current], conv->_segmentsImRight[conv->_current],
			conv->_fftBuffer[0], conv->_fftBuffer[1], conv->_segSize, conv->_fftComplexSize);

		// Complex multiplication
		if (inputBufferWasEmpty && conv->_segCount > 1)
		{
			unsigned int segFrameIndex = (conv->_current + 1) % conv->_segCount;
			conv_cmul_2x2_first(
				conv->_preMultiplied[0][0], conv->_preMultiplied[0][1],
				conv->_preMultiplied[1][0], conv->_preMultiplied[1][1],
				conv->_segmentsLLIRRe[1], conv->_segmentsLLIRIm[1],
				conv->_segmentsRRIRRe[1], conv->_segmentsRRIRIm[1],
				conv->_segmentsReLeft[segFrameIndex], conv->_segmentsImLeft[segFrameIndex],
				conv->_segmentsReRight[segFrameIndex], conv->_segmentsImRight[segFrameIndex],
				conv->_fftComplexSize);
			for (unsigned int i = 2; i < conv->_segCount; ++i)
			{
				segFrameIndex = (conv->_current + i) % conv->_segCount;
				conv_cmul_2x2_acc(
					conv->_preMultiplied[0][0], conv->_preMultiplied[0][1],
					conv->_preMultiplied[1][0], conv->_preMultiplied[1][1],
					conv->_segmentsLLIRRe[i], conv->_segmentsLLIRIm[i],
					conv->_segmentsRRIRRe[i], conv->_segmentsRRIRIm[i],
					conv->_segmentsReLeft[segFrameIndex], conv->_segmentsImLeft[segFrameIndex],
					conv->_segmentsReRight[segFrameIndex], conv->_segmentsImRight[segFrameIndex],
					conv->_fftComplexSize);
			}
		}
		const float *reALL = conv->_segmentsLLIRRe[0];
		const float *imALL = conv->_segmentsLLIRIm[0];
		const float *reARR = conv->_segmentsRRIRRe[0];
		const float *imARR = conv->_segmentsRRIRIm[0];
		const float *reBLeft = conv->_segmentsReLeft[conv->_current];
		const float *imBLeft = conv->_segmentsImLeft[conv->_current];
		const float *reBRight = conv->_segmentsReRight[conv->_current];
		const float *imBRight = conv->_segmentsImRight[conv->_current];
		const float *src1Re = conv->_preMultiplied[0][0];
		const float *src1Im = conv->_preMultiplied[0][1];
		const float *src2Re = conv->_preMultiplied[1][0];
		const float *src2Im = conv->_preMultiplied[1][1];
		conv->_fftBuffer[0][0] = (reALL[0] * reBLeft[0]) + src1Re[0];
		conv->_fftBuffer[1][0] = (reARR[0] * reBRight[0]) + src2Re[0];
		for (j = 1; j < conv->_fftComplexSize; ++j)
		{
			symIdx = conv->_segSize - j;
			float realL = (reALL[j] * reBLeft[j] - imALL[j] * imBLeft[j]) + src1Re[j];
			float imagL = (reALL[j] * imBLeft[j] + imALL[j] * reBLeft[j]) + src1Im[j];
			float realR = (reARR[j] * reBRight[j] - imARR[j] * imBRight[j]) + src2Re[j];
			float imagR = (reARR[j] * imBRight[j] + imARR[j] * reBRight[j]) + src2Im[j];
			conv->_fftBuffer[0][conv->bit[j]] = (realL + imagL) * 0.5f;
			conv->_fftBuffer[0][conv->bit[symIdx]] = (realL - imagL) * 0.5f;
			conv->_fftBuffer[1][conv->bit[j]] = (realR + imagR) * 0.5f;
			conv->_fftBuffer[1][conv->bit[symIdx]] = (realR - imagR) * 0.5f;
		}
		// Backward FFT
		conv->fft(conv->_fftBuffer[0], conv->sine);
		conv->fft(conv->_fftBuffer[1], conv->sine);

		// Add overlap
		conv_overlap_add_gain(y1 + processed, conv->_fftBuffer[0] + inputBufferPos, conv->_overlap[0] + inputBufferPos, conv->gain, processing);
		conv_overlap_add_gain(y2 + processed, conv->_fftBuffer[1] + inputBufferPos, conv->_overlap[1] + inputBufferPos, conv->gain, processing);

		// Input buffer full => Next block
		conv->_inputBufferFill += processing;
		if (conv->_inputBufferFill == conv->_blockSize)
		{
			memset(conv->_inputBuffer[0], 0, conv->_blockSize * sizeof(float));
			memset(conv->_inputBuffer[1], 0, conv->_blockSize * sizeof(float));
			conv->_inputBufferFill = 0;
			memcpy(conv->_overlap[0], conv->_fftBuffer[0] + conv->_blockSize, conv->_blockSize * sizeof(float));
			memcpy(conv->_overlap[1], conv->_fftBuffer[1] + conv->_blockSize, conv->_blockSize * sizeof(float));
			conv->_current = (conv->_current > 0) ? (conv->_current - 1) : conv->_segCountMinus1;
		}
		processed += processing;
	}
}

void FFTConvolver1x2Process(FFTConvolver1x2 *conv, const float* x, float* y1, float* y2, unsigned int len)
{
	unsigned int j, symIdx;
	unsigned int processed = 0;
	while (processed < len)
	{
		const int inputBufferWasEmpty = (conv->_inputBufferFill == 0);
		const unsigned int processing = min(len - processed, conv->_blockSize - conv->_inputBufferFill);
		const unsigned int inputBufferPos = conv->_inputBufferFill;
		memcpy(conv->_inputBuffer + inputBufferPos, x + processed, processing * sizeof(float));

		// Forward FFT
		conv_bitrev_zeropad_1ch(conv->_fftBuffer[0], conv->_inputBuffer, conv->bit, conv->_blockSize);
		conv->fft(conv->_fftBuffer[0], conv->sine);
		conv_hartley_to_cplx_1ch(conv->_segmentsRe[conv->_current], conv->_segmentsIm[conv->_current],
			conv->_fftBuffer[0], conv->_segSize, conv->_fftComplexSize);

		// Complex multiplication
		if (inputBufferWasEmpty && conv->_segCount > 1)
		{
			unsigned int segFrameIndex = (conv->_current + 1) % conv->_segCount;
			conv_cmul_1x2_first(
				conv->_preMultiplied[0][0], conv->_preMultiplied[0][1],
				conv->_preMultiplied[1][0], conv->_preMultiplied[1][1],
				conv->_segmentsLLIRRe[1], conv->_segmentsLLIRIm[1],
				conv->_segmentsRRIRRe[1], conv->_segmentsRRIRIm[1],
				conv->_segmentsRe[segFrameIndex], conv->_segmentsIm[segFrameIndex],
				conv->_fftComplexSize);
			for (unsigned int i = 2; i < conv->_segCount; ++i)
			{
				segFrameIndex = (conv->_current + i) % conv->_segCount;
				conv_cmul_1x2_acc(
					conv->_preMultiplied[0][0], conv->_preMultiplied[0][1],
					conv->_preMultiplied[1][0], conv->_preMultiplied[1][1],
					conv->_segmentsLLIRRe[i], conv->_segmentsLLIRIm[i],
					conv->_segmentsRRIRRe[i], conv->_segmentsRRIRIm[i],
					conv->_segmentsRe[segFrameIndex], conv->_segmentsIm[segFrameIndex],
					conv->_fftComplexSize);
			}
		}
		const float *reALL = conv->_segmentsLLIRRe[0];
		const float *imALL = conv->_segmentsLLIRIm[0];
		const float *reARR = conv->_segmentsRRIRRe[0];
		const float *imARR = conv->_segmentsRRIRIm[0];
		const float *reB = conv->_segmentsRe[conv->_current];
		const float *imB = conv->_segmentsIm[conv->_current];
		const float *src1Re = conv->_preMultiplied[0][0];
		const float *src1Im = conv->_preMultiplied[0][1];
		const float *src2Re = conv->_preMultiplied[1][0];
		const float *src2Im = conv->_preMultiplied[1][1];
		conv->_fftBuffer[0][0] = (reALL[0] * reB[0]) + src1Re[0];
		conv->_fftBuffer[1][0] = (reARR[0] * reB[0]) + src2Re[0];
		for (j = 1; j < conv->_fftComplexSize; ++j)
		{
			symIdx = conv->_segSize - j;
			float realL = (reALL[j] * reB[j] - imALL[j] * imB[j]) + src1Re[j];
			float imagL = (reALL[j] * imB[j] + imALL[j] * reB[j]) + src1Im[j];
			float realR = (reARR[j] * reB[j] - imARR[j] * imB[j]) + src2Re[j];
			float imagR = (reARR[j] * imB[j] + imARR[j] * reB[j]) + src2Im[j];
			conv->_fftBuffer[0][conv->bit[j]] = (realL + imagL) * 0.5f;
			conv->_fftBuffer[0][conv->bit[symIdx]] = (realL - imagL) * 0.5f;
			conv->_fftBuffer[1][conv->bit[j]] = (realR + imagR) * 0.5f;
			conv->_fftBuffer[1][conv->bit[symIdx]] = (realR - imagR) * 0.5f;
		}
		// Backward FFT
		conv->fft(conv->_fftBuffer[0], conv->sine);
		conv->fft(conv->_fftBuffer[1], conv->sine);

		// Add overlap
		conv_overlap_add_gain(y1 + processed, conv->_fftBuffer[0] + inputBufferPos, conv->_overlap[0] + inputBufferPos, conv->gain, processing);
		conv_overlap_add_gain(y2 + processed, conv->_fftBuffer[1] + inputBufferPos, conv->_overlap[1] + inputBufferPos, conv->gain, processing);

		// Input buffer full => Next block
		conv->_inputBufferFill += processing;
		if (conv->_inputBufferFill == conv->_blockSize)
		{
			memset(conv->_inputBuffer, 0, conv->_blockSize * sizeof(float));
			conv->_inputBufferFill = 0;
			memcpy(conv->_overlap[0], conv->_fftBuffer[0] + conv->_blockSize, conv->_blockSize * sizeof(float));
			memcpy(conv->_overlap[1], conv->_fftBuffer[1] + conv->_blockSize, conv->_blockSize * sizeof(float));
			conv->_current = (conv->_current > 0) ? (conv->_current - 1) : conv->_segCountMinus1;
		}
		processed += processing;
	}
}