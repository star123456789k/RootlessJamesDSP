#include "TwoStageFFTConvolver.h"
#include "../Effects/eel2/numericSys/FFTConvolverKernels.h"
#include <stdlib.h>
#include <string.h>
#include <float.h>
#include <math.h>
#include "../Effects/eel2/ns-eel.h"
#include "../jdsp_header.h"

#if defined(__linux__) || defined(__ANDROID__)
#include <sys/resource.h>
#include <sys/prctl.h>
static inline void jdsp_configure_tail_worker_thread(void)
{
	setpriority(PRIO_PROCESS, 0, -16);
	prctl(PR_SET_NAME, "jdsp-conv-tail", 0, 0, 0);
}
#else
static inline void jdsp_configure_tail_worker_thread(void) {}
#endif

void TwoStageFFTConvolver1x1Init(TwoStageFFTConvolver1x1 *conv)
{
	memset(conv, 0, sizeof(*conv));
#ifdef THREAD
	conv->shared_info.state = NOTHING;
	conv->shared_info.thread_started = 0;
#endif
}
void TwoStageFFTConvolver2x4x2Init(TwoStageFFTConvolver2x4x2 *conv)
{
	memset(conv, 0, sizeof(*conv));
#ifdef THREAD
	conv->shared_info.state = NOTHING;
	conv->shared_info.thread_started = 0;
#endif
}
void TwoStageFFTConvolver2x2Init(TwoStageFFTConvolver2x2 *conv)
{
	memset(conv, 0, sizeof(*conv));
#ifdef THREAD
	conv->shared_info.state = NOTHING;
	conv->shared_info.thread_started = 0;
#endif
}
void TwoStageFFTConvolver1x2Init(TwoStageFFTConvolver1x2 *conv)
{
	memset(conv, 0, sizeof(*conv));
#ifdef THREAD
	conv->shared_info.state = NOTHING;
	conv->shared_info.thread_started = 0;
#endif
}

#ifdef THREAD
static inline void task_wait1x1(TwoStageFFTConvolver1x1 *conv)
{
	pt_info *info = &conv->shared_info;
	pthread_mutex_lock(&info->mtx);
	while (info->state == WORKING)
		pthread_cond_wait(&info->done_cond, &info->mtx);
	pthread_mutex_unlock(&info->mtx);
}
static inline void task_wait2x4x2(TwoStageFFTConvolver2x4x2 *conv)
{
	pt_info2x4x2 *info = &conv->shared_info;
	pthread_mutex_lock(&info->mtx);
	while (info->state == WORKING)
		pthread_cond_wait(&info->done_cond, &info->mtx);
	pthread_mutex_unlock(&info->mtx);
}
static inline void task_wait2x2(TwoStageFFTConvolver2x2 *conv)
{
	pt_info2x2 *info = &conv->shared_info;
	pthread_mutex_lock(&info->mtx);
	while (info->state == WORKING)
		pthread_cond_wait(&info->done_cond, &info->mtx);
	pthread_mutex_unlock(&info->mtx);
}
static inline void task_wait1x2(TwoStageFFTConvolver1x2 *conv)
{
	pt_info1x2 *info = &conv->shared_info;
	pthread_mutex_lock(&info->mtx);
	while (info->state == WORKING)
		pthread_cond_wait(&info->done_cond, &info->mtx);
	pthread_mutex_unlock(&info->mtx);
}

static inline void task_start1x1(TwoStageFFTConvolver1x1 *conv, float *tailOut)
{
	pt_info *info = &conv->shared_info;
	pthread_mutex_lock(&info->mtx);
	info->_tailOutput = tailOut;
	info->state = WORKING;
	pthread_cond_signal(&info->work_cond);
	pthread_mutex_unlock(&info->mtx);
}
static inline void task_start2x4x2(TwoStageFFTConvolver2x4x2 *conv, float *tailOut0, float *tailOut1)
{
	pt_info2x4x2 *info = &conv->shared_info;
	pthread_mutex_lock(&info->mtx);
	info->_tailOutput[0] = tailOut0;
	info->_tailOutput[1] = tailOut1;
	info->state = WORKING;
	pthread_cond_signal(&info->work_cond);
	pthread_mutex_unlock(&info->mtx);
}
static inline void task_start2x2(TwoStageFFTConvolver2x2 *conv, float *tailOut0, float *tailOut1)
{
	pt_info2x2 *info = &conv->shared_info;
	pthread_mutex_lock(&info->mtx);
	info->_tailOutput[0] = tailOut0;
	info->_tailOutput[1] = tailOut1;
	info->state = WORKING;
	pthread_cond_signal(&info->work_cond);
	pthread_mutex_unlock(&info->mtx);
}
static inline void task_start1x2(TwoStageFFTConvolver1x2 *conv, float *tailOut0, float *tailOut1)
{
	pt_info1x2 *info = &conv->shared_info;
	pthread_mutex_lock(&info->mtx);
	info->_tailOutput[0] = tailOut0;
	info->_tailOutput[1] = tailOut1;
	info->state = WORKING;
	pthread_cond_signal(&info->work_cond);
	pthread_mutex_unlock(&info->mtx);
}

static void thread_exit1x1(TwoStageFFTConvolver1x1 *conv)
{
	pt_info *info = &conv->shared_info;
	if (!info->thread_started)
		return;
	pthread_mutex_lock(&info->mtx);
	while (info->state == WORKING)
		pthread_cond_wait(&info->done_cond, &info->mtx);
	info->state = GET_OFF_FROM_WORK;
	pthread_cond_signal(&info->work_cond);
	pthread_mutex_unlock(&info->mtx);
	pthread_join(conv->threads, NULL);
	info->thread_started = 0;
	info->state = NOTHING;
	pthread_cond_destroy(&info->work_cond);
	pthread_cond_destroy(&info->done_cond);
	pthread_mutex_destroy(&info->mtx);
}
static void thread_exit2x4x2(TwoStageFFTConvolver2x4x2 *conv)
{
	pt_info2x4x2 *info = &conv->shared_info;
	if (!info->thread_started)
		return;
	pthread_mutex_lock(&info->mtx);
	while (info->state == WORKING)
		pthread_cond_wait(&info->done_cond, &info->mtx);
	info->state = GET_OFF_FROM_WORK;
	pthread_cond_signal(&info->work_cond);
	pthread_mutex_unlock(&info->mtx);
	pthread_join(conv->threads, NULL);
	info->thread_started = 0;
	info->state = NOTHING;
	pthread_cond_destroy(&info->work_cond);
	pthread_cond_destroy(&info->done_cond);
	pthread_mutex_destroy(&info->mtx);
}
static void thread_exit2x2(TwoStageFFTConvolver2x2 *conv)
{
	pt_info2x2 *info = &conv->shared_info;
	if (!info->thread_started)
		return;
	pthread_mutex_lock(&info->mtx);
	while (info->state == WORKING)
		pthread_cond_wait(&info->done_cond, &info->mtx);
	info->state = GET_OFF_FROM_WORK;
	pthread_cond_signal(&info->work_cond);
	pthread_mutex_unlock(&info->mtx);
	pthread_join(conv->threads, NULL);
	info->thread_started = 0;
	info->state = NOTHING;
	pthread_cond_destroy(&info->work_cond);
	pthread_cond_destroy(&info->done_cond);
	pthread_mutex_destroy(&info->mtx);
}
static void thread_exit1x2(TwoStageFFTConvolver1x2 *conv)
{
	pt_info1x2 *info = &conv->shared_info;
	if (!info->thread_started)
		return;
	pthread_mutex_lock(&info->mtx);
	while (info->state == WORKING)
		pthread_cond_wait(&info->done_cond, &info->mtx);
	info->state = GET_OFF_FROM_WORK;
	pthread_cond_signal(&info->work_cond);
	pthread_mutex_unlock(&info->mtx);
	pthread_join(conv->threads, NULL);
	info->thread_started = 0;
	info->state = NOTHING;
	pthread_cond_destroy(&info->work_cond);
	pthread_cond_destroy(&info->done_cond);
	pthread_mutex_destroy(&info->mtx);
}

static void *task_type2(void *arg)
{
	pt_info *info = (pt_info *)arg;
	jdsp_configure_tail_worker_thread();
	pthread_mutex_lock(&info->mtx);
	info->state = IDLE;
	pthread_cond_signal(&info->done_cond);
	for (;;)
	{
		while (info->state == IDLE)
			pthread_cond_wait(&info->work_cond, &info->mtx);
		if (info->state == GET_OFF_FROM_WORK)
			break;
		FFTConvolver1x1 *tailConv = info->_tailConvolver;
		float *inBuf = info->_backgroundProcessingInput;
		float *outBuf = info->_tailOutput;
		unsigned int blockLen = info->_tailBlockSize;
		pthread_mutex_unlock(&info->mtx);

		FFTConvolver1x1Process(tailConv, inBuf, outBuf, blockLen);

		pthread_mutex_lock(&info->mtx);
		if (info->state == WORKING)
			info->state = IDLE;
		pthread_cond_signal(&info->done_cond);
	}
	pthread_mutex_unlock(&info->mtx);
	return NULL;
}
static void *task_type22x4x2(void *arg)
{
	pt_info2x4x2 *info = (pt_info2x4x2 *)arg;
	jdsp_configure_tail_worker_thread();
	pthread_mutex_lock(&info->mtx);
	info->state = IDLE;
	pthread_cond_signal(&info->done_cond);
	for (;;)
	{
		while (info->state == IDLE)
			pthread_cond_wait(&info->work_cond, &info->mtx);
		if (info->state == GET_OFF_FROM_WORK)
			break;
		FFTConvolver2x4x2 *tailConv = info->_tailConvolver;
		float *in0 = info->_backgroundProcessingInput[0];
		float *in1 = info->_backgroundProcessingInput[1];
		float *out0 = info->_tailOutput[0];
		float *out1 = info->_tailOutput[1];
		unsigned int blockLen = info->_tailBlockSize;
		pthread_mutex_unlock(&info->mtx);

		FFTConvolver2x4x2Process(tailConv, in0, in1, out0, out1, blockLen);

		pthread_mutex_lock(&info->mtx);
		if (info->state == WORKING)
			info->state = IDLE;
		pthread_cond_signal(&info->done_cond);
	}
	pthread_mutex_unlock(&info->mtx);
	return NULL;
}
static void *task_type22x2(void *arg)
{
	pt_info2x2 *info = (pt_info2x2 *)arg;
	jdsp_configure_tail_worker_thread();
	pthread_mutex_lock(&info->mtx);
	info->state = IDLE;
	pthread_cond_signal(&info->done_cond);
	for (;;)
	{
		while (info->state == IDLE)
			pthread_cond_wait(&info->work_cond, &info->mtx);
		if (info->state == GET_OFF_FROM_WORK)
			break;
		FFTConvolver2x2 *tailConv = info->_tailConvolver;
		float *in0 = info->_backgroundProcessingInput[0];
		float *in1 = info->_backgroundProcessingInput[1];
		float *out0 = info->_tailOutput[0];
		float *out1 = info->_tailOutput[1];
		unsigned int blockLen = info->_tailBlockSize;
		pthread_mutex_unlock(&info->mtx);

		FFTConvolver2x2Process(tailConv, in0, in1, out0, out1, blockLen);

		pthread_mutex_lock(&info->mtx);
		if (info->state == WORKING)
			info->state = IDLE;
		pthread_cond_signal(&info->done_cond);
	}
	pthread_mutex_unlock(&info->mtx);
	return NULL;
}
static void *task_type21x2(void *arg)
{
	pt_info1x2 *info = (pt_info1x2 *)arg;
	jdsp_configure_tail_worker_thread();
	pthread_mutex_lock(&info->mtx);
	info->state = IDLE;
	pthread_cond_signal(&info->done_cond);
	for (;;)
	{
		while (info->state == IDLE)
			pthread_cond_wait(&info->work_cond, &info->mtx);
		if (info->state == GET_OFF_FROM_WORK)
			break;
		FFTConvolver1x2 *tailConv = info->_tailConvolver;
		float *inBuf = info->_backgroundProcessingInput;
		float *out0 = info->_tailOutput[0];
		float *out1 = info->_tailOutput[1];
		unsigned int blockLen = info->_tailBlockSize;
		pthread_mutex_unlock(&info->mtx);

		FFTConvolver1x2Process(tailConv, inBuf, out0, out1, blockLen);

		pthread_mutex_lock(&info->mtx);
		if (info->state == WORKING)
			info->state = IDLE;
		pthread_cond_signal(&info->done_cond);
	}
	pthread_mutex_unlock(&info->mtx);
	return NULL;
}

static void thread_init1x1(TwoStageFFTConvolver1x1 *conv)
{
	pt_info *info = &conv->shared_info;
	info->state = SETUP;
	info->thread_started = 0;
	pthread_mutex_init(&info->mtx, NULL);
	pthread_cond_init(&info->work_cond, NULL);
	pthread_cond_init(&info->done_cond, NULL);
	info->_tailConvolver = &conv->_tailConvolver;
	info->_backgroundProcessingInput = conv->_backgroundProcessingInput;
	info->_tailOutput = conv->_tailOutput;
	info->_tailBlockSize = conv->_tailBlockSize;
	if (pthread_create(&conv->threads, NULL, task_type2, (void *)info) == 0)
	{
		info->thread_started = 1;
		pthread_mutex_lock(&info->mtx);
		while (info->state == SETUP)
			pthread_cond_wait(&info->done_cond, &info->mtx);
		pthread_mutex_unlock(&info->mtx);
	}
	else
	{
		info->state = NOTHING;
		pthread_cond_destroy(&info->work_cond);
		pthread_cond_destroy(&info->done_cond);
		pthread_mutex_destroy(&info->mtx);
	}
}
static void thread_init2x4x2(TwoStageFFTConvolver2x4x2 *conv)
{
	pt_info2x4x2 *info = &conv->shared_info;
	info->state = SETUP;
	info->thread_started = 0;
	pthread_mutex_init(&info->mtx, NULL);
	pthread_cond_init(&info->work_cond, NULL);
	pthread_cond_init(&info->done_cond, NULL);
	info->_tailConvolver = &conv->_tailConvolver;
	info->_backgroundProcessingInput[0] = conv->_backgroundProcessingInput[0];
	info->_backgroundProcessingInput[1] = conv->_backgroundProcessingInput[1];
	info->_tailOutput[0] = conv->_tailOutput[0];
	info->_tailOutput[1] = conv->_tailOutput[1];
	info->_tailBlockSize = conv->_tailBlockSize;
	if (pthread_create(&conv->threads, NULL, task_type22x4x2, (void *)info) == 0)
	{
		info->thread_started = 1;
		pthread_mutex_lock(&info->mtx);
		while (info->state == SETUP)
			pthread_cond_wait(&info->done_cond, &info->mtx);
		pthread_mutex_unlock(&info->mtx);
	}
	else
	{
		info->state = NOTHING;
		pthread_cond_destroy(&info->work_cond);
		pthread_cond_destroy(&info->done_cond);
		pthread_mutex_destroy(&info->mtx);
	}
}
static void thread_init2x2(TwoStageFFTConvolver2x2 *conv)
{
	pt_info2x2 *info = &conv->shared_info;
	info->state = SETUP;
	info->thread_started = 0;
	pthread_mutex_init(&info->mtx, NULL);
	pthread_cond_init(&info->work_cond, NULL);
	pthread_cond_init(&info->done_cond, NULL);
	info->_tailConvolver = &conv->_tailConvolver;
	info->_backgroundProcessingInput[0] = conv->_backgroundProcessingInput[0];
	info->_backgroundProcessingInput[1] = conv->_backgroundProcessingInput[1];
	info->_tailOutput[0] = conv->_tailOutput[0];
	info->_tailOutput[1] = conv->_tailOutput[1];
	info->_tailBlockSize = conv->_tailBlockSize;
	if (pthread_create(&conv->threads, NULL, task_type22x2, (void *)info) == 0)
	{
		info->thread_started = 1;
		pthread_mutex_lock(&info->mtx);
		while (info->state == SETUP)
			pthread_cond_wait(&info->done_cond, &info->mtx);
		pthread_mutex_unlock(&info->mtx);
	}
	else
	{
		info->state = NOTHING;
		pthread_cond_destroy(&info->work_cond);
		pthread_cond_destroy(&info->done_cond);
		pthread_mutex_destroy(&info->mtx);
	}
}
static void thread_init1x2(TwoStageFFTConvolver1x2 *conv)
{
	pt_info1x2 *info = &conv->shared_info;
	info->state = SETUP;
	info->thread_started = 0;
	pthread_mutex_init(&info->mtx, NULL);
	pthread_cond_init(&info->work_cond, NULL);
	pthread_cond_init(&info->done_cond, NULL);
	info->_tailConvolver = &conv->_tailConvolver;
	info->_backgroundProcessingInput = conv->_backgroundProcessingInput;
	info->_tailOutput[0] = conv->_tailOutput[0];
	info->_tailOutput[1] = conv->_tailOutput[1];
	info->_tailBlockSize = conv->_tailBlockSize;
	if (pthread_create(&conv->threads, NULL, task_type21x2, (void *)info) == 0)
	{
		info->thread_started = 1;
		pthread_mutex_lock(&info->mtx);
		while (info->state == SETUP)
			pthread_cond_wait(&info->done_cond, &info->mtx);
		pthread_mutex_unlock(&info->mtx);
	}
	else
	{
		info->state = NOTHING;
		pthread_cond_destroy(&info->work_cond);
		pthread_cond_destroy(&info->done_cond);
		pthread_mutex_destroy(&info->mtx);
	}
}
#endif

void TwoStageFFTConvolver1x1Free(TwoStageFFTConvolver1x1 *conv)
{
#ifdef THREAD
	if (conv->shared_info.thread_started)
		thread_exit1x1(conv);
#endif
	conv->_headBlockSize = 0;
	conv->_tailBlockSize = 0;
	if (conv->_headConvolver.bit)
		FFTConvolver1x1Free(&conv->_headConvolver);
	if (conv->_tailConvolver0.bit)
		FFTConvolver1x1Free(&conv->_tailConvolver0);
	free(conv->_tailOutput0); conv->_tailOutput0 = 0;
	free(conv->_tailPrecalculated0); conv->_tailPrecalculated0 = 0;
	free(conv->_tailOutput); conv->_tailOutput = 0;
	free(conv->_tailPrecalculated); conv->_tailPrecalculated = 0;
	free(conv->_tailInput); conv->_tailInput = 0;
	free(conv->_backgroundProcessingInput); conv->_backgroundProcessingInput = 0;
	if (conv->_tailConvolver.bit)
		FFTConvolver1x1Free(&conv->_tailConvolver);
	conv->_tailInputFill = 0;
	conv->_precalculatedPos = 0;
}

void TwoStageFFTConvolver2x4x2Free(TwoStageFFTConvolver2x4x2 *conv)
{
#ifdef THREAD
	if (conv->shared_info.thread_started)
		thread_exit2x4x2(conv);
#endif
	conv->_headBlockSize = 0;
	conv->_tailBlockSize = 0;
	if (conv->_headConvolver.bit)
		FFTConvolver2x4x2Free(&conv->_headConvolver);
	if (conv->_tailConvolver0.bit)
		FFTConvolver2x4x2Free(&conv->_tailConvolver0);
	free(conv->_tailOutput0[0]); conv->_tailOutput0[0] = 0;
	free(conv->_tailOutput0[1]); conv->_tailOutput0[1] = 0;
	free(conv->_tailPrecalculated0[0]); conv->_tailPrecalculated0[0] = 0;
	free(conv->_tailPrecalculated0[1]); conv->_tailPrecalculated0[1] = 0;
	free(conv->_tailOutput[0]); conv->_tailOutput[0] = 0;
	free(conv->_tailOutput[1]); conv->_tailOutput[1] = 0;
	free(conv->_tailPrecalculated[0]); conv->_tailPrecalculated[0] = 0;
	free(conv->_tailPrecalculated[1]); conv->_tailPrecalculated[1] = 0;
	free(conv->_tailInput[0]); conv->_tailInput[0] = 0;
	free(conv->_tailInput[1]); conv->_tailInput[1] = 0;
	free(conv->_backgroundProcessingInput[0]); conv->_backgroundProcessingInput[0] = 0;
	free(conv->_backgroundProcessingInput[1]); conv->_backgroundProcessingInput[1] = 0;
	if (conv->_tailConvolver.bit)
		FFTConvolver2x4x2Free(&conv->_tailConvolver);
	conv->_tailInputFill = 0;
	conv->_precalculatedPos = 0;
}

void TwoStageFFTConvolver2x2Free(TwoStageFFTConvolver2x2 *conv)
{
#ifdef THREAD
	if (conv->shared_info.thread_started)
		thread_exit2x2(conv);
#endif
	conv->_headBlockSize = 0;
	conv->_tailBlockSize = 0;
	if (conv->_headConvolver.bit)
		FFTConvolver2x2Free(&conv->_headConvolver);
	if (conv->_tailConvolver0.bit)
		FFTConvolver2x2Free(&conv->_tailConvolver0);
	free(conv->_tailOutput0[0]); conv->_tailOutput0[0] = 0;
	free(conv->_tailOutput0[1]); conv->_tailOutput0[1] = 0;
	free(conv->_tailPrecalculated0[0]); conv->_tailPrecalculated0[0] = 0;
	free(conv->_tailPrecalculated0[1]); conv->_tailPrecalculated0[1] = 0;
	free(conv->_tailOutput[0]); conv->_tailOutput[0] = 0;
	free(conv->_tailOutput[1]); conv->_tailOutput[1] = 0;
	free(conv->_tailPrecalculated[0]); conv->_tailPrecalculated[0] = 0;
	free(conv->_tailPrecalculated[1]); conv->_tailPrecalculated[1] = 0;
	free(conv->_tailInput[0]); conv->_tailInput[0] = 0;
	free(conv->_tailInput[1]); conv->_tailInput[1] = 0;
	free(conv->_backgroundProcessingInput[0]); conv->_backgroundProcessingInput[0] = 0;
	free(conv->_backgroundProcessingInput[1]); conv->_backgroundProcessingInput[1] = 0;
	if (conv->_tailConvolver.bit)
		FFTConvolver2x2Free(&conv->_tailConvolver);
	conv->_tailInputFill = 0;
	conv->_precalculatedPos = 0;
}

void TwoStageFFTConvolver1x2Free(TwoStageFFTConvolver1x2 *conv)
{
#ifdef THREAD
	if (conv->shared_info.thread_started)
		thread_exit1x2(conv);
#endif
	conv->_headBlockSize = 0;
	conv->_tailBlockSize = 0;
	if (conv->_headConvolver.bit)
		FFTConvolver1x2Free(&conv->_headConvolver);
	if (conv->_tailConvolver0.bit)
		FFTConvolver1x2Free(&conv->_tailConvolver0);
	free(conv->_tailOutput0[0]); conv->_tailOutput0[0] = 0;
	free(conv->_tailOutput0[1]); conv->_tailOutput0[1] = 0;
	free(conv->_tailPrecalculated0[0]); conv->_tailPrecalculated0[0] = 0;
	free(conv->_tailPrecalculated0[1]); conv->_tailPrecalculated0[1] = 0;
	free(conv->_tailOutput[0]); conv->_tailOutput[0] = 0;
	free(conv->_tailOutput[1]); conv->_tailOutput[1] = 0;
	free(conv->_tailPrecalculated[0]); conv->_tailPrecalculated[0] = 0;
	free(conv->_tailPrecalculated[1]); conv->_tailPrecalculated[1] = 0;
	free(conv->_tailInput); conv->_tailInput = 0;
	free(conv->_backgroundProcessingInput); conv->_backgroundProcessingInput = 0;
	if (conv->_tailConvolver.bit)
		FFTConvolver1x2Free(&conv->_tailConvolver);
	conv->_tailInputFill = 0;
	conv->_precalculatedPos = 0;
}

int TwoStageFFTConvolver1x1LoadImpulseResponse(TwoStageFFTConvolver1x1 *conv, unsigned int headBlockSize, unsigned int tailBlockSize, const float* ir, unsigned int irLen)
{
	if (headBlockSize == 0 || tailBlockSize == 0)
		return 0;
	if (headBlockSize > tailBlockSize)
	{
		unsigned int tmp = headBlockSize;
		headBlockSize = tailBlockSize;
		tailBlockSize = tmp;
	}
	while (irLen > 0 && fabsf(ir[irLen - 1]) < FLT_EPSILON)
		--irLen;
	if (irLen == 0)
		return 0;
	if (conv->_headConvolver.bit)
		TwoStageFFTConvolver1x1Free(conv);

	conv->_headBlockSize = upper_power_of_two(headBlockSize);
	conv->_tailBlockSize = upper_power_of_two(tailBlockSize);
	if (conv->_headBlockSize > 524288) conv->_headBlockSize = 524288;
	if (conv->_tailBlockSize > 524288) conv->_tailBlockSize = 524288;
	const unsigned int headIrLen = min(irLen, conv->_tailBlockSize);
	if (!FFTConvolver1x1LoadImpulseResponse(&conv->_headConvolver, conv->_headBlockSize, ir, headIrLen))
	{
		TwoStageFFTConvolver1x1Free(conv);
		return 0;
	}
	if (irLen > conv->_tailBlockSize)
	{
		const unsigned int conv1IrLen = min(irLen - conv->_tailBlockSize, conv->_tailBlockSize);
		if (!FFTConvolver1x1LoadImpulseResponse(&conv->_tailConvolver0, conv->_headBlockSize, ir + conv->_tailBlockSize, conv1IrLen))
		{
			TwoStageFFTConvolver1x1Free(conv);
			return 0;
		}
		conv->_tailOutput0 = (float*)calloc(conv->_tailBlockSize, sizeof(float));
		conv->_tailPrecalculated0 = (float*)calloc(conv->_tailBlockSize, sizeof(float));
		if (!conv->_tailOutput0 || !conv->_tailPrecalculated0)
		{
			TwoStageFFTConvolver1x1Free(conv);
			return 0;
		}
	}
	if (irLen > 2 * conv->_tailBlockSize)
	{
		const unsigned int tailIrLen = irLen - (2 * conv->_tailBlockSize);
		if (!FFTConvolver1x1LoadImpulseResponse(&conv->_tailConvolver, conv->_tailBlockSize, ir + (2 * conv->_tailBlockSize), tailIrLen))
		{
			TwoStageFFTConvolver1x1Free(conv);
			return 0;
		}
		conv->_tailOutput = (float*)calloc(conv->_tailBlockSize, sizeof(float));
		conv->_tailPrecalculated = (float*)calloc(conv->_tailBlockSize, sizeof(float));
		conv->_backgroundProcessingInput = (float*)calloc(conv->_tailBlockSize, sizeof(float));
		if (!conv->_tailOutput || !conv->_tailPrecalculated || !conv->_backgroundProcessingInput)
		{
			TwoStageFFTConvolver1x1Free(conv);
			return 0;
		}
#ifdef THREAD
		thread_init1x1(conv);
#endif
	}
	if (conv->_tailPrecalculated0 || conv->_tailPrecalculated)
	{
		conv->_tailInput = (float*)calloc(conv->_tailBlockSize, sizeof(float));
		if (!conv->_tailInput)
		{
			TwoStageFFTConvolver1x1Free(conv);
			return 0;
		}
	}
	conv->_tailInputFill = 0;
	conv->_precalculatedPos = 0;
	return 1;
}

int TwoStageFFTConvolver2x4x2LoadImpulseResponse(TwoStageFFTConvolver2x4x2 *conv, unsigned int headBlockSize, unsigned int tailBlockSize, const float* irLL, const float* irLR, const float* irRL, const float* irRR, unsigned int irLen)
{
	if (headBlockSize == 0 || tailBlockSize == 0)
		return 0;
	if (headBlockSize > tailBlockSize)
	{
		unsigned int tmp = headBlockSize;
		headBlockSize = tailBlockSize;
		tailBlockSize = tmp;
	}
	while (irLen > 0 && (fabsf(irLL[irLen - 1]) + fabsf(irLR[irLen - 1]) + fabsf(irRL[irLen - 1]) + fabsf(irRR[irLen - 1])) < (FLT_EPSILON * 4.0f))
		--irLen;
	if (irLen == 0)
		return 0;
	if (conv->_headConvolver.bit)
		TwoStageFFTConvolver2x4x2Free(conv);

	conv->_headBlockSize = upper_power_of_two(headBlockSize);
	conv->_tailBlockSize = upper_power_of_two(tailBlockSize);
	if (conv->_headBlockSize > 524288) conv->_headBlockSize = 524288;
	if (conv->_tailBlockSize > 524288) conv->_tailBlockSize = 524288;
	const unsigned int headIrLen = min(irLen, conv->_tailBlockSize);
	if (!FFTConvolver2x4x2LoadImpulseResponse(&conv->_headConvolver, conv->_headBlockSize, irLL, irLR, irRL, irRR, headIrLen))
	{
		TwoStageFFTConvolver2x4x2Free(conv);
		return 0;
	}
	if (irLen > conv->_tailBlockSize)
	{
		const unsigned int conv1IrLen = min(irLen - conv->_tailBlockSize, conv->_tailBlockSize);
		if (!FFTConvolver2x4x2LoadImpulseResponse(&conv->_tailConvolver0, conv->_headBlockSize, irLL + conv->_tailBlockSize, irLR + conv->_tailBlockSize, irRL + conv->_tailBlockSize, irRR + conv->_tailBlockSize, conv1IrLen))
		{
			TwoStageFFTConvolver2x4x2Free(conv);
			return 0;
		}
		conv->_tailOutput0[0] = (float*)calloc(conv->_tailBlockSize, sizeof(float));
		conv->_tailOutput0[1] = (float*)calloc(conv->_tailBlockSize, sizeof(float));
		conv->_tailPrecalculated0[0] = (float*)calloc(conv->_tailBlockSize, sizeof(float));
		conv->_tailPrecalculated0[1] = (float*)calloc(conv->_tailBlockSize, sizeof(float));
		if (!conv->_tailOutput0[0] || !conv->_tailOutput0[1] || !conv->_tailPrecalculated0[0] || !conv->_tailPrecalculated0[1])
		{
			TwoStageFFTConvolver2x4x2Free(conv);
			return 0;
		}
	}
	if (irLen > 2 * conv->_tailBlockSize)
	{
		const unsigned int tailIrLen = irLen - (2 * conv->_tailBlockSize);
		if (!FFTConvolver2x4x2LoadImpulseResponse(&conv->_tailConvolver, conv->_tailBlockSize, irLL + (2 * conv->_tailBlockSize), irLR + (2 * conv->_tailBlockSize), irRL + (2 * conv->_tailBlockSize), irRR + (2 * conv->_tailBlockSize), tailIrLen))
		{
			TwoStageFFTConvolver2x4x2Free(conv);
			return 0;
		}
		conv->_tailOutput[0] = (float*)calloc(conv->_tailBlockSize, sizeof(float));
		conv->_tailOutput[1] = (float*)calloc(conv->_tailBlockSize, sizeof(float));
		conv->_tailPrecalculated[0] = (float*)calloc(conv->_tailBlockSize, sizeof(float));
		conv->_tailPrecalculated[1] = (float*)calloc(conv->_tailBlockSize, sizeof(float));
		conv->_backgroundProcessingInput[0] = (float*)calloc(conv->_tailBlockSize, sizeof(float));
		conv->_backgroundProcessingInput[1] = (float*)calloc(conv->_tailBlockSize, sizeof(float));
		if (!conv->_tailOutput[0] || !conv->_tailOutput[1] || !conv->_tailPrecalculated[0] || !conv->_tailPrecalculated[1] || !conv->_backgroundProcessingInput[0] || !conv->_backgroundProcessingInput[1])
		{
			TwoStageFFTConvolver2x4x2Free(conv);
			return 0;
		}
#ifdef THREAD
		thread_init2x4x2(conv);
#endif
	}
	if (conv->_tailPrecalculated0[0] || conv->_tailPrecalculated[0])
	{
		conv->_tailInput[0] = (float*)calloc(conv->_tailBlockSize, sizeof(float));
		conv->_tailInput[1] = (float*)calloc(conv->_tailBlockSize, sizeof(float));
		if (!conv->_tailInput[0] || !conv->_tailInput[1])
		{
			TwoStageFFTConvolver2x4x2Free(conv);
			return 0;
		}
	}
	conv->_tailInputFill = 0;
	conv->_precalculatedPos = 0;
	return 1;
}

int TwoStageFFTConvolver2x2LoadImpulseResponse(TwoStageFFTConvolver2x2 *conv, unsigned int headBlockSize, unsigned int tailBlockSize, const float* irL, const float* irR, unsigned int irLen)
{
	if (headBlockSize == 0 || tailBlockSize == 0)
		return 0;
	if (headBlockSize > tailBlockSize)
	{
		unsigned int tmp = headBlockSize;
		headBlockSize = tailBlockSize;
		tailBlockSize = tmp;
	}
	while (irLen > 0 && (fabsf(irL[irLen - 1]) + fabsf(irR[irLen - 1])) < (FLT_EPSILON * 2.0f))
		--irLen;
	if (irLen == 0)
		return 0;
	if (conv->_headConvolver.bit)
		TwoStageFFTConvolver2x2Free(conv);

	conv->_headBlockSize = upper_power_of_two(headBlockSize);
	conv->_tailBlockSize = upper_power_of_two(tailBlockSize);
	if (conv->_headBlockSize > 524288) conv->_headBlockSize = 524288;
	if (conv->_tailBlockSize > 524288) conv->_tailBlockSize = 524288;
	const unsigned int headIrLen = min(irLen, conv->_tailBlockSize);
	if (!FFTConvolver2x2LoadImpulseResponse(&conv->_headConvolver, conv->_headBlockSize, irL, irR, headIrLen))
	{
		TwoStageFFTConvolver2x2Free(conv);
		return 0;
	}
	if (irLen > conv->_tailBlockSize)
	{
		const unsigned int conv1IrLen = min(irLen - conv->_tailBlockSize, conv->_tailBlockSize);
		if (!FFTConvolver2x2LoadImpulseResponse(&conv->_tailConvolver0, conv->_headBlockSize, irL + conv->_tailBlockSize, irR + conv->_tailBlockSize, conv1IrLen))
		{
			TwoStageFFTConvolver2x2Free(conv);
			return 0;
		}
		conv->_tailOutput0[0] = (float*)calloc(conv->_tailBlockSize, sizeof(float));
		conv->_tailOutput0[1] = (float*)calloc(conv->_tailBlockSize, sizeof(float));
		conv->_tailPrecalculated0[0] = (float*)calloc(conv->_tailBlockSize, sizeof(float));
		conv->_tailPrecalculated0[1] = (float*)calloc(conv->_tailBlockSize, sizeof(float));
		if (!conv->_tailOutput0[0] || !conv->_tailOutput0[1] || !conv->_tailPrecalculated0[0] || !conv->_tailPrecalculated0[1])
		{
			TwoStageFFTConvolver2x2Free(conv);
			return 0;
		}
	}
	if (irLen > 2 * conv->_tailBlockSize)
	{
		const unsigned int tailIrLen = irLen - (2 * conv->_tailBlockSize);
		if (!FFTConvolver2x2LoadImpulseResponse(&conv->_tailConvolver, conv->_tailBlockSize, irL + (2 * conv->_tailBlockSize), irR + (2 * conv->_tailBlockSize), tailIrLen))
		{
			TwoStageFFTConvolver2x2Free(conv);
			return 0;
		}
		conv->_tailOutput[0] = (float*)calloc(conv->_tailBlockSize, sizeof(float));
		conv->_tailOutput[1] = (float*)calloc(conv->_tailBlockSize, sizeof(float));
		conv->_tailPrecalculated[0] = (float*)calloc(conv->_tailBlockSize, sizeof(float));
		conv->_tailPrecalculated[1] = (float*)calloc(conv->_tailBlockSize, sizeof(float));
		conv->_backgroundProcessingInput[0] = (float*)calloc(conv->_tailBlockSize, sizeof(float));
		conv->_backgroundProcessingInput[1] = (float*)calloc(conv->_tailBlockSize, sizeof(float));
		if (!conv->_tailOutput[0] || !conv->_tailOutput[1] || !conv->_tailPrecalculated[0] || !conv->_tailPrecalculated[1] || !conv->_backgroundProcessingInput[0] || !conv->_backgroundProcessingInput[1])
		{
			TwoStageFFTConvolver2x2Free(conv);
			return 0;
		}
#ifdef THREAD
		thread_init2x2(conv);
#endif
	}
	if (conv->_tailPrecalculated0[0] || conv->_tailPrecalculated[0])
	{
		conv->_tailInput[0] = (float*)calloc(conv->_tailBlockSize, sizeof(float));
		conv->_tailInput[1] = (float*)calloc(conv->_tailBlockSize, sizeof(float));
		if (!conv->_tailInput[0] || !conv->_tailInput[1])
		{
			TwoStageFFTConvolver2x2Free(conv);
			return 0;
		}
	}
	conv->_tailInputFill = 0;
	conv->_precalculatedPos = 0;
	return 1;
}

int TwoStageFFTConvolver1x2LoadImpulseResponse(TwoStageFFTConvolver1x2 *conv, unsigned int headBlockSize, unsigned int tailBlockSize, const float* irL, const float* irR, unsigned int irLen)
{
	if (headBlockSize == 0 || tailBlockSize == 0)
		return 0;
	if (headBlockSize > tailBlockSize)
	{
		unsigned int tmp = headBlockSize;
		headBlockSize = tailBlockSize;
		tailBlockSize = tmp;
	}
	while (irLen > 0 && (fabsf(irL[irLen - 1]) + fabsf(irR[irLen - 1])) < (FLT_EPSILON * 2.0f))
		--irLen;
	if (irLen == 0)
		return 0;
	if (conv->_headConvolver.bit)
		TwoStageFFTConvolver1x2Free(conv);

	conv->_headBlockSize = upper_power_of_two(headBlockSize);
	conv->_tailBlockSize = upper_power_of_two(tailBlockSize);
	if (conv->_headBlockSize > 524288) conv->_headBlockSize = 524288;
	if (conv->_tailBlockSize > 524288) conv->_tailBlockSize = 524288;
	const unsigned int headIrLen = min(irLen, conv->_tailBlockSize);
	if (!FFTConvolver1x2LoadImpulseResponse(&conv->_headConvolver, conv->_headBlockSize, irL, irR, headIrLen))
	{
		TwoStageFFTConvolver1x2Free(conv);
		return 0;
	}
	if (irLen > conv->_tailBlockSize)
	{
		const unsigned int conv1IrLen = min(irLen - conv->_tailBlockSize, conv->_tailBlockSize);
		if (!FFTConvolver1x2LoadImpulseResponse(&conv->_tailConvolver0, conv->_headBlockSize, irL + conv->_tailBlockSize, irR + conv->_tailBlockSize, conv1IrLen))
		{
			TwoStageFFTConvolver1x2Free(conv);
			return 0;
		}
		conv->_tailOutput0[0] = (float*)calloc(conv->_tailBlockSize, sizeof(float));
		conv->_tailOutput0[1] = (float*)calloc(conv->_tailBlockSize, sizeof(float));
		conv->_tailPrecalculated0[0] = (float*)calloc(conv->_tailBlockSize, sizeof(float));
		conv->_tailPrecalculated0[1] = (float*)calloc(conv->_tailBlockSize, sizeof(float));
		if (!conv->_tailOutput0[0] || !conv->_tailOutput0[1] || !conv->_tailPrecalculated0[0] || !conv->_tailPrecalculated0[1])
		{
			TwoStageFFTConvolver1x2Free(conv);
			return 0;
		}
	}
	if (irLen > 2 * conv->_tailBlockSize)
	{
		const unsigned int tailIrLen = irLen - (2 * conv->_tailBlockSize);
		if (!FFTConvolver1x2LoadImpulseResponse(&conv->_tailConvolver, conv->_tailBlockSize, irL + (2 * conv->_tailBlockSize), irR + (2 * conv->_tailBlockSize), tailIrLen))
		{
			TwoStageFFTConvolver1x2Free(conv);
			return 0;
		}
		conv->_tailOutput[0] = (float*)calloc(conv->_tailBlockSize, sizeof(float));
		conv->_tailOutput[1] = (float*)calloc(conv->_tailBlockSize, sizeof(float));
		conv->_tailPrecalculated[0] = (float*)calloc(conv->_tailBlockSize, sizeof(float));
		conv->_tailPrecalculated[1] = (float*)calloc(conv->_tailBlockSize, sizeof(float));
		conv->_backgroundProcessingInput = (float*)calloc(conv->_tailBlockSize, sizeof(float));
		if (!conv->_tailOutput[0] || !conv->_tailOutput[1] || !conv->_tailPrecalculated[0] || !conv->_tailPrecalculated[1] || !conv->_backgroundProcessingInput)
		{
			TwoStageFFTConvolver1x2Free(conv);
			return 0;
		}
#ifdef THREAD
		thread_init1x2(conv);
#endif
	}
	if (conv->_tailPrecalculated0[0] || conv->_tailPrecalculated[0])
	{
		conv->_tailInput = (float*)calloc(conv->_tailBlockSize, sizeof(float));
		if (!conv->_tailInput)
		{
			TwoStageFFTConvolver1x2Free(conv);
			return 0;
		}
	}
	conv->_tailInputFill = 0;
	conv->_precalculatedPos = 0;
	return 1;
}

void TwoStageFFTConvolver1x1Process(TwoStageFFTConvolver1x1 *conv, const float* input, float* output, unsigned int len)
{
	if (!conv->_tailInput)
	{
		FFTConvolver1x1Process(&conv->_headConvolver, input, output, len);
		return;
	}
	unsigned int processed = 0;
	while (processed < len)
	{
		const unsigned int remaining = len - processed;
		const unsigned int processing = min(remaining, conv->_headBlockSize - (conv->_tailInputFill % conv->_headBlockSize));
		memcpy(conv->_tailInput + conv->_tailInputFill, input + processed, processing * sizeof(float));
		conv->_tailInputFill += processing;

		FFTConvolver1x1Process(&conv->_headConvolver, input + processed, output + processed, processing);

		if (conv->_tailPrecalculated0)
			conv_vec_add_inplace(output + processed, conv->_tailPrecalculated0 + conv->_precalculatedPos, processing);
		if (conv->_tailPrecalculated)
			conv_vec_add_inplace(output + processed, conv->_tailPrecalculated + conv->_precalculatedPos, processing);
		conv->_precalculatedPos += processing;

		if (conv->_tailPrecalculated0 && conv->_tailInputFill % conv->_headBlockSize == 0)
		{
			const unsigned int blockOffset = conv->_tailInputFill - conv->_headBlockSize;
			FFTConvolver1x1Process(&conv->_tailConvolver0, conv->_tailInput + blockOffset, conv->_tailOutput0 + blockOffset, conv->_headBlockSize);
			if (conv->_tailInputFill == conv->_tailBlockSize)
			{
				float *tmp = conv->_tailOutput0;
				conv->_tailOutput0 = conv->_tailPrecalculated0;
				conv->_tailPrecalculated0 = tmp;
			}
		}

		if (conv->_tailPrecalculated && conv->_tailInputFill == conv->_tailBlockSize && conv->_backgroundProcessingInput && conv->_tailOutput)
		{
#ifdef THREAD
			if (conv->shared_info.thread_started)
				task_wait1x1(conv);
#endif
			float *tmp = conv->_tailOutput;
			conv->_tailOutput = conv->_tailPrecalculated;
			conv->_tailPrecalculated = tmp;
			memcpy(conv->_backgroundProcessingInput, conv->_tailInput, conv->_tailBlockSize * sizeof(float));
#ifdef THREAD
			if (conv->shared_info.thread_started)
				task_start1x1(conv, conv->_tailOutput);
			else
				FFTConvolver1x1Process(&conv->_tailConvolver, conv->_backgroundProcessingInput, conv->_tailOutput, conv->_tailBlockSize);
#else
			FFTConvolver1x1Process(&conv->_tailConvolver, conv->_backgroundProcessingInput, conv->_tailOutput, conv->_tailBlockSize);
#endif
		}
		if (conv->_tailInputFill == conv->_tailBlockSize)
		{
			conv->_tailInputFill = 0;
			conv->_precalculatedPos = 0;
		}
		processed += processing;
	}
}

void TwoStageFFTConvolver2x4x2Process(TwoStageFFTConvolver2x4x2 *conv, const float* x1, const float* x2, float* y1, float* y2, unsigned int len)
{
	if (!conv->_tailInput[0])
	{
		FFTConvolver2x4x2Process(&conv->_headConvolver, x1, x2, y1, y2, len);
		return;
	}
	unsigned int processed = 0;
	while (processed < len)
	{
		const unsigned int processing = min(len - processed, conv->_headConvolver._blockSize - conv->_headConvolver._inputBufferFill);
		memcpy(conv->_tailInput[0] + conv->_tailInputFill, x1 + processed, processing * sizeof(float));
		memcpy(conv->_tailInput[1] + conv->_tailInputFill, x2 + processed, processing * sizeof(float));
		conv->_tailInputFill += processing;

		FFTConvolver2x4x2Process(&conv->_headConvolver, x1 + processed, x2 + processed, y1 + processed, y2 + processed, processing);

		if (conv->_tailPrecalculated0[0])
		{
			conv_vec_add_inplace(y1 + processed, conv->_tailPrecalculated0[0] + conv->_precalculatedPos, processing);
			conv_vec_add_inplace(y2 + processed, conv->_tailPrecalculated0[1] + conv->_precalculatedPos, processing);
		}
		if (conv->_tailPrecalculated[0])
		{
			conv_vec_add_inplace(y1 + processed, conv->_tailPrecalculated[0] + conv->_precalculatedPos, processing);
			conv_vec_add_inplace(y2 + processed, conv->_tailPrecalculated[1] + conv->_precalculatedPos, processing);
		}
		conv->_precalculatedPos += processing;

		if (conv->_tailPrecalculated0[0] && conv->_tailInputFill % conv->_headBlockSize == 0)
		{
			const unsigned int blockOffset = conv->_tailInputFill - conv->_headBlockSize;
			FFTConvolver2x4x2Process(&conv->_tailConvolver0,
				conv->_tailInput[0] + blockOffset, conv->_tailInput[1] + blockOffset,
				conv->_tailOutput0[0] + blockOffset, conv->_tailOutput0[1] + blockOffset,
				conv->_headBlockSize);
			if (conv->_tailInputFill == conv->_tailBlockSize)
			{
				float *tmp = conv->_tailOutput0[0];
				conv->_tailOutput0[0] = conv->_tailPrecalculated0[0];
				conv->_tailPrecalculated0[0] = tmp;
				tmp = conv->_tailOutput0[1];
				conv->_tailOutput0[1] = conv->_tailPrecalculated0[1];
				conv->_tailPrecalculated0[1] = tmp;
			}
		}

		if (conv->_tailPrecalculated[0] && conv->_tailInputFill == conv->_tailBlockSize && conv->_backgroundProcessingInput[0])
		{
#ifdef THREAD
			if (conv->shared_info.thread_started)
				task_wait2x4x2(conv);
#endif
			float *tmp = conv->_tailOutput[0];
			conv->_tailOutput[0] = conv->_tailPrecalculated[0];
			conv->_tailPrecalculated[0] = tmp;
			tmp = conv->_tailOutput[1];
			conv->_tailOutput[1] = conv->_tailPrecalculated[1];
			conv->_tailPrecalculated[1] = tmp;
			memcpy(conv->_backgroundProcessingInput[0], conv->_tailInput[0], conv->_tailBlockSize * sizeof(float));
			memcpy(conv->_backgroundProcessingInput[1], conv->_tailInput[1], conv->_tailBlockSize * sizeof(float));
#ifdef THREAD
			if (conv->shared_info.thread_started)
				task_start2x4x2(conv, conv->_tailOutput[0], conv->_tailOutput[1]);
			else
				FFTConvolver2x4x2Process(&conv->_tailConvolver, conv->_backgroundProcessingInput[0], conv->_backgroundProcessingInput[1], conv->_tailOutput[0], conv->_tailOutput[1], conv->_tailBlockSize);
#else
			FFTConvolver2x4x2Process(&conv->_tailConvolver, conv->_backgroundProcessingInput[0], conv->_backgroundProcessingInput[1], conv->_tailOutput[0], conv->_tailOutput[1], conv->_tailBlockSize);
#endif
		}
		if (conv->_tailInputFill == conv->_tailBlockSize)
		{
			conv->_tailInputFill = 0;
			conv->_precalculatedPos = 0;
		}
		processed += processing;
	}
}

void TwoStageFFTConvolver2x2Process(TwoStageFFTConvolver2x2 *conv, const float* x1, const float* x2, float* y1, float* y2, unsigned int len)
{
	if (!conv->_tailInput[0])
	{
		FFTConvolver2x2Process(&conv->_headConvolver, x1, x2, y1, y2, len);
		return;
	}
	unsigned int processed = 0;
	while (processed < len)
	{
		const unsigned int remaining = len - processed;
		const unsigned int processing = min(remaining, conv->_headBlockSize - (conv->_tailInputFill % conv->_headBlockSize));
		memcpy(conv->_tailInput[0] + conv->_tailInputFill, x1 + processed, processing * sizeof(float));
		memcpy(conv->_tailInput[1] + conv->_tailInputFill, x2 + processed, processing * sizeof(float));
		conv->_tailInputFill += processing;

		FFTConvolver2x2Process(&conv->_headConvolver, x1 + processed, x2 + processed, y1 + processed, y2 + processed, processing);

		if (conv->_tailPrecalculated0[0])
		{
			conv_vec_add_inplace(y1 + processed, conv->_tailPrecalculated0[0] + conv->_precalculatedPos, processing);
			conv_vec_add_inplace(y2 + processed, conv->_tailPrecalculated0[1] + conv->_precalculatedPos, processing);
		}
		if (conv->_tailPrecalculated[0])
		{
			conv_vec_add_inplace(y1 + processed, conv->_tailPrecalculated[0] + conv->_precalculatedPos, processing);
			conv_vec_add_inplace(y2 + processed, conv->_tailPrecalculated[1] + conv->_precalculatedPos, processing);
		}
		conv->_precalculatedPos += processing;

		if (conv->_tailPrecalculated0[0] && conv->_tailInputFill % conv->_headBlockSize == 0)
		{
			const unsigned int blockOffset = conv->_tailInputFill - conv->_headBlockSize;
			FFTConvolver2x2Process(&conv->_tailConvolver0,
				conv->_tailInput[0] + blockOffset, conv->_tailInput[1] + blockOffset,
				conv->_tailOutput0[0] + blockOffset, conv->_tailOutput0[1] + blockOffset,
				conv->_headBlockSize);
			if (conv->_tailInputFill == conv->_tailBlockSize)
			{
				float *tmp = conv->_tailOutput0[0];
				conv->_tailOutput0[0] = conv->_tailPrecalculated0[0];
				conv->_tailPrecalculated0[0] = tmp;
				tmp = conv->_tailOutput0[1];
				conv->_tailOutput0[1] = conv->_tailPrecalculated0[1];
				conv->_tailPrecalculated0[1] = tmp;
			}
		}

		if (conv->_tailPrecalculated[0] && conv->_tailInputFill == conv->_tailBlockSize && conv->_backgroundProcessingInput[0])
		{
#ifdef THREAD
			if (conv->shared_info.thread_started)
				task_wait2x2(conv);
#endif
			float *tmp = conv->_tailOutput[0];
			conv->_tailOutput[0] = conv->_tailPrecalculated[0];
			conv->_tailPrecalculated[0] = tmp;
			tmp = conv->_tailOutput[1];
			conv->_tailOutput[1] = conv->_tailPrecalculated[1];
			conv->_tailPrecalculated[1] = tmp;
			memcpy(conv->_backgroundProcessingInput[0], conv->_tailInput[0], conv->_tailBlockSize * sizeof(float));
			memcpy(conv->_backgroundProcessingInput[1], conv->_tailInput[1], conv->_tailBlockSize * sizeof(float));
#ifdef THREAD
			if (conv->shared_info.thread_started)
				task_start2x2(conv, conv->_tailOutput[0], conv->_tailOutput[1]);
			else
				FFTConvolver2x2Process(&conv->_tailConvolver, conv->_backgroundProcessingInput[0], conv->_backgroundProcessingInput[1], conv->_tailOutput[0], conv->_tailOutput[1], conv->_tailBlockSize);
#else
			FFTConvolver2x2Process(&conv->_tailConvolver, conv->_backgroundProcessingInput[0], conv->_backgroundProcessingInput[1], conv->_tailOutput[0], conv->_tailOutput[1], conv->_tailBlockSize);
#endif
		}
		if (conv->_tailInputFill == conv->_tailBlockSize)
		{
			conv->_tailInputFill = 0;
			conv->_precalculatedPos = 0;
		}
		processed += processing;
	}
}

void TwoStageFFTConvolver1x2Process(TwoStageFFTConvolver1x2 *conv, const float* x, float* y1, float* y2, unsigned int len)
{
	if (!conv->_tailInput)
	{
		FFTConvolver1x2Process(&conv->_headConvolver, x, y1, y2, len);
		return;
	}
	unsigned int processed = 0;
	while (processed < len)
	{
		const unsigned int remaining = len - processed;
		const unsigned int processing = min(remaining, conv->_headBlockSize - (conv->_tailInputFill % conv->_headBlockSize));
		memcpy(conv->_tailInput + conv->_tailInputFill, x + processed, processing * sizeof(float));
		conv->_tailInputFill += processing;

		FFTConvolver1x2Process(&conv->_headConvolver, x + processed, y1 + processed, y2 + processed, processing);

		if (conv->_tailPrecalculated0[0])
		{
			conv_vec_add_inplace(y1 + processed, conv->_tailPrecalculated0[0] + conv->_precalculatedPos, processing);
			conv_vec_add_inplace(y2 + processed, conv->_tailPrecalculated0[1] + conv->_precalculatedPos, processing);
		}
		if (conv->_tailPrecalculated[0])
		{
			conv_vec_add_inplace(y1 + processed, conv->_tailPrecalculated[0] + conv->_precalculatedPos, processing);
			conv_vec_add_inplace(y2 + processed, conv->_tailPrecalculated[1] + conv->_precalculatedPos, processing);
		}
		conv->_precalculatedPos += processing;

		if (conv->_tailPrecalculated0[0] && conv->_tailInputFill % conv->_headBlockSize == 0)
		{
			const unsigned int blockOffset = conv->_tailInputFill - conv->_headBlockSize;
			FFTConvolver1x2Process(&conv->_tailConvolver0,
				conv->_tailInput + blockOffset,
				conv->_tailOutput0[0] + blockOffset, conv->_tailOutput0[1] + blockOffset,
				conv->_headBlockSize);
			if (conv->_tailInputFill == conv->_tailBlockSize)
			{
				float *tmp = conv->_tailOutput0[0];
				conv->_tailOutput0[0] = conv->_tailPrecalculated0[0];
				conv->_tailPrecalculated0[0] = tmp;
				tmp = conv->_tailOutput0[1];
				conv->_tailOutput0[1] = conv->_tailPrecalculated0[1];
				conv->_tailPrecalculated0[1] = tmp;
			}
		}

		if (conv->_tailPrecalculated[0] && conv->_tailInputFill == conv->_tailBlockSize && conv->_backgroundProcessingInput)
		{
#ifdef THREAD
			if (conv->shared_info.thread_started)
				task_wait1x2(conv);
#endif
			float *tmp = conv->_tailOutput[0];
			conv->_tailOutput[0] = conv->_tailPrecalculated[0];
			conv->_tailPrecalculated[0] = tmp;
			tmp = conv->_tailOutput[1];
			conv->_tailOutput[1] = conv->_tailPrecalculated[1];
			conv->_tailPrecalculated[1] = tmp;
			memcpy(conv->_backgroundProcessingInput, conv->_tailInput, conv->_tailBlockSize * sizeof(float));
#ifdef THREAD
			if (conv->shared_info.thread_started)
				task_start1x2(conv, conv->_tailOutput[0], conv->_tailOutput[1]);
			else
				FFTConvolver1x2Process(&conv->_tailConvolver, conv->_backgroundProcessingInput, conv->_tailOutput[0], conv->_tailOutput[1], conv->_tailBlockSize);
#else
			FFTConvolver1x2Process(&conv->_tailConvolver, conv->_backgroundProcessingInput, conv->_tailOutput[0], conv->_tailOutput[1], conv->_tailBlockSize);
#endif
		}
		if (conv->_tailInputFill == conv->_tailBlockSize)
		{
			conv->_tailInputFill = 0;
			conv->_precalculatedPos = 0;
		}
		processed += processing;
	}
}
