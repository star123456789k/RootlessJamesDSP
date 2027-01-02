#include <string.h>
#include <stdlib.h>
#include <errno.h>
#include <math.h>
#include <float.h>
#include "../jdsp_header.h"
#include "eel2/numericSys/FFTConvolverKernels.h"

void Convolver1DEnable(JamesDSPLib *jdsp)
{
	jdsp_lock(jdsp);
	if (jdsp->conv.process)
		jdsp->convolverEnabled = 1;
	jdsp_unlock(jdsp);
}
void Convolver1DDisable(JamesDSPLib *jdsp)
{
	jdsp_lock(jdsp);
	jdsp->convolverEnabled = 0;
	jdsp_unlock(jdsp);
}
void Convolver1DConstructor(JamesDSPLib *jdsp)
{
	memset(&jdsp->conv, 0, sizeof(jdsp->conv));
}
static void Convolver1DFreeStruct(Convolver1D *conv)
{
	if (conv->conv1d2x2_S_S)
	{
		FFTConvolver2x2Free(conv->conv1d2x2_S_S);
		free(conv->conv1d2x2_S_S);
	}
	if (conv->conv1d2x2_T_S)
	{
		TwoStageFFTConvolver2x2Free(conv->conv1d2x2_T_S);
		free(conv->conv1d2x2_T_S);
	}
	if (conv->conv1d2x4x2_S_S)
	{
		FFTConvolver2x4x2Free(conv->conv1d2x4x2_S_S);
		free(conv->conv1d2x4x2_S_S);
	}
	if (conv->conv1d2x4x2_T_S)
	{
		TwoStageFFTConvolver2x4x2Free(conv->conv1d2x4x2_T_S);
		free(conv->conv1d2x4x2_T_S);
	}
	if (conv->conv1d2x4x2_S_S_amb)
	{
		FFTConvolver2x4x2Free(conv->conv1d2x4x2_S_S_amb);
		free(conv->conv1d2x4x2_S_S_amb);
	}
	if (conv->conv1d2x4x2_T_S_amb)
	{
		TwoStageFFTConvolver2x4x2Free(conv->conv1d2x4x2_T_S_amb);
		free(conv->conv1d2x4x2_T_S_amb);
	}
	memset(conv, 0, sizeof(*conv));
}
void Convolver1DDestructor(JamesDSPLib *jdsp)
{
	Convolver1DFreeStruct(&jdsp->conv);
}
void Convolver1DProcessFFTConvolver2x2(JamesDSPLib *jdsp, size_t n)
{
	FFTConvolver2x2Process(jdsp->conv.conv1d2x2_S_S, jdsp->tmpBuffer[0], jdsp->tmpBuffer[1], jdsp->tmpBuffer[0], jdsp->tmpBuffer[1], (unsigned int)n);
}
void Convolver1DProcessTwoStageFFTConvolver2x2(JamesDSPLib *jdsp, size_t n)
{
	TwoStageFFTConvolver2x2Process(jdsp->conv.conv1d2x2_T_S, jdsp->tmpBuffer[0], jdsp->tmpBuffer[1], jdsp->tmpBuffer[0], jdsp->tmpBuffer[1], (unsigned int)n);
}
void Convolver1DProcessFFTConvolver2x4x2(JamesDSPLib *jdsp, size_t n)
{
	FFTConvolver2x4x2Process(jdsp->conv.conv1d2x4x2_S_S, jdsp->tmpBuffer[0], jdsp->tmpBuffer[1], jdsp->tmpBuffer[0], jdsp->tmpBuffer[1], (unsigned int)n);
}
void Convolver1DProcessTwoStageFFTConvolver2x4x2(JamesDSPLib *jdsp, size_t n)
{
	TwoStageFFTConvolver2x4x2Process(jdsp->conv.conv1d2x4x2_T_S, jdsp->tmpBuffer[0], jdsp->tmpBuffer[1], jdsp->tmpBuffer[0], jdsp->tmpBuffer[1], (unsigned int)n);
}
void Convolver1DProcessDual8ch_S_S(JamesDSPLib *jdsp, size_t n)
{
	if (!jdsp->auxBuffer[0] || !jdsp->auxBuffer[1])
	{
		FFTConvolver2x4x2Process(jdsp->conv.conv1d2x4x2_S_S, jdsp->tmpBuffer[0], jdsp->tmpBuffer[1], jdsp->tmpBuffer[0], jdsp->tmpBuffer[1], (unsigned int)n);
		return;
	}
	int useAux = jdsp->liveprogEnabled && jdsp->eel.compileSucessfully && jdsp->eel.active && jdsp->eel.usesAuxBus;
	if (!useAux)
	{
		memcpy(jdsp->auxBuffer[0], jdsp->tmpBuffer[0], n * sizeof(float));
		memcpy(jdsp->auxBuffer[1], jdsp->tmpBuffer[1], n * sizeof(float));
	}
	FFTConvolver2x4x2Process(jdsp->conv.conv1d2x4x2_S_S, jdsp->tmpBuffer[0], jdsp->tmpBuffer[1], jdsp->tmpBuffer[0], jdsp->tmpBuffer[1], (unsigned int)n);
	FFTConvolver2x4x2Process(jdsp->conv.conv1d2x4x2_S_S_amb, jdsp->auxBuffer[0], jdsp->auxBuffer[1], jdsp->auxBuffer[0], jdsp->auxBuffer[1], (unsigned int)n);
	conv_vec_add_inplace(jdsp->tmpBuffer[0], jdsp->auxBuffer[0], (unsigned int)n);
	conv_vec_add_inplace(jdsp->tmpBuffer[1], jdsp->auxBuffer[1], (unsigned int)n);
}
void Convolver1DProcessDual8ch_T_S(JamesDSPLib *jdsp, size_t n)
{
	if (!jdsp->auxBuffer[0] || !jdsp->auxBuffer[1])
	{
		TwoStageFFTConvolver2x4x2Process(jdsp->conv.conv1d2x4x2_T_S, jdsp->tmpBuffer[0], jdsp->tmpBuffer[1], jdsp->tmpBuffer[0], jdsp->tmpBuffer[1], (unsigned int)n);
		return;
	}
	int useAux = jdsp->liveprogEnabled && jdsp->eel.compileSucessfully && jdsp->eel.active && jdsp->eel.usesAuxBus;
	if (!useAux)
	{
		memcpy(jdsp->auxBuffer[0], jdsp->tmpBuffer[0], n * sizeof(float));
		memcpy(jdsp->auxBuffer[1], jdsp->tmpBuffer[1], n * sizeof(float));
	}
	TwoStageFFTConvolver2x4x2Process(jdsp->conv.conv1d2x4x2_T_S, jdsp->tmpBuffer[0], jdsp->tmpBuffer[1], jdsp->tmpBuffer[0], jdsp->tmpBuffer[1], (unsigned int)n);
	TwoStageFFTConvolver2x4x2Process(jdsp->conv.conv1d2x4x2_T_S_amb, jdsp->auxBuffer[0], jdsp->auxBuffer[1], jdsp->auxBuffer[0], jdsp->auxBuffer[1], (unsigned int)n);
	conv_vec_add_inplace(jdsp->tmpBuffer[0], jdsp->auxBuffer[0], (unsigned int)n);
	conv_vec_add_inplace(jdsp->tmpBuffer[1], jdsp->auxBuffer[1], (unsigned int)n);
}
int Convolver1DLoadImpulseResponse(JamesDSPLib *jdsp, float *tempImpulseFloat, unsigned int impChannels, size_t impulseLengthActual, char updateOld)
{
	if (!tempImpulseFloat || impulseLengthActual == 0 ||
		(impChannels != 1 && impChannels != 2 && impChannels != 4 && impChannels != 8))
	{
		return -2;
	}

	/* Snapshot engine parameters briefly under lock so all FFT partitioning,
	 * slab allocation, and worker thread startup run completely off-lock. */
	jdsp_lock(jdsp);
	size_t snapBlockSize = jdsp->blockSize;
	float snapFs = jdsp->fs;
	uint64_t snapGen = jdsp->convGeneration;
	jdsp_unlock(jdsp);

	float *newStorage = NULL;
	if (updateOld)
	{
		newStorage = (float *)malloc(impChannels * impulseLengthActual * sizeof(float));
		if (!newStorage)
		{
			jdsp_lock(jdsp);
			jdsp->convolverEnabled = 0;
			Convolver1D oldConv = jdsp->conv;
			memset(&jdsp->conv, 0, sizeof(jdsp->conv));
			if (jdsp->impulseResponseStorage.impulseResponse)
				free(jdsp->impulseResponseStorage.impulseResponse);
			jdsp->impulseResponseStorage.impulseResponse = NULL;
			jdsp->impulseResponseStorage.impChannels = 0;
			jdsp->impulseResponseStorage.impulseLengthActual = 0;
			jdsp_unlock(jdsp);
			Convolver1DFreeStruct(&oldConv);
			return -2;
		}
		memcpy(newStorage, tempImpulseFloat, impChannels * impulseLengthActual * sizeof(float));
	}

	Convolver1D newConv;
	memset(&newConv, 0, sizeof(newConv));
	float **finalImpulse = (float **)calloc(impChannels, sizeof(float *));
	int ret = 1;
	if (!finalImpulse)
	{
		ret = 0;
		goto finalize;
	}
	for (unsigned int i = 0; i < impChannels; i++)
	{
		float *channelbuf = (float *)malloc(impulseLengthActual * sizeof(float));
		if (!channelbuf)
		{
			ret = 0;
			goto finalize;
		}
		float *p = tempImpulseFloat + i;
		for (size_t j = 0; j < impulseLengthActual; j++)
			channelbuf[j] = p[j * impChannels];
		finalImpulse[i] = channelbuf;
	}

	unsigned int seg2Len = 0;
	if (selectConvPartitionsForParams(snapBlockSize, snapFs, (unsigned int)impulseLengthActual, &seg2Len) == 1)
	{
		if (impChannels == 1)
		{
			newConv.conv1d2x2_S_S = (FFTConvolver2x2 *)malloc(sizeof(FFTConvolver2x2));
			if (!newConv.conv1d2x2_S_S) { ret = 0; goto finalize; }
			FFTConvolver2x2Init(newConv.conv1d2x2_S_S);
			ret = FFTConvolver2x2LoadImpulseResponse(newConv.conv1d2x2_S_S, (unsigned int)snapBlockSize, finalImpulse[0], finalImpulse[0], (unsigned int)impulseLengthActual);
			if (!ret) goto finalize;
			newConv.process = Convolver1DProcessFFTConvolver2x2;
		}
		else if (impChannels == 2)
		{
			newConv.conv1d2x2_S_S = (FFTConvolver2x2 *)malloc(sizeof(FFTConvolver2x2));
			if (!newConv.conv1d2x2_S_S) { ret = 0; goto finalize; }
			FFTConvolver2x2Init(newConv.conv1d2x2_S_S);
			ret = FFTConvolver2x2LoadImpulseResponse(newConv.conv1d2x2_S_S, (unsigned int)snapBlockSize, finalImpulse[0], finalImpulse[1], (unsigned int)impulseLengthActual);
			if (!ret) goto finalize;
			newConv.process = Convolver1DProcessFFTConvolver2x2;
		}
		else if (impChannels == 4)
		{
			newConv.conv1d2x4x2_S_S = (FFTConvolver2x4x2 *)malloc(sizeof(FFTConvolver2x4x2));
			if (!newConv.conv1d2x4x2_S_S) { ret = 0; goto finalize; }
			FFTConvolver2x4x2Init(newConv.conv1d2x4x2_S_S);
			ret = FFTConvolver2x4x2LoadImpulseResponse(newConv.conv1d2x4x2_S_S, (unsigned int)snapBlockSize, finalImpulse[0], finalImpulse[1], finalImpulse[2], finalImpulse[3], (unsigned int)impulseLengthActual);
			if (!ret) goto finalize;
			newConv.process = Convolver1DProcessFFTConvolver2x4x2;
		}
		else if (impChannels == 8)
		{
			newConv.conv1d2x4x2_S_S = (FFTConvolver2x4x2 *)malloc(sizeof(FFTConvolver2x4x2));
			if (!newConv.conv1d2x4x2_S_S) { ret = 0; goto finalize; }
			FFTConvolver2x4x2Init(newConv.conv1d2x4x2_S_S);
			ret = FFTConvolver2x4x2LoadImpulseResponse(newConv.conv1d2x4x2_S_S, (unsigned int)snapBlockSize, finalImpulse[0], finalImpulse[1], finalImpulse[2], finalImpulse[3], (unsigned int)impulseLengthActual);
			if (!ret) goto finalize;
			newConv.conv1d2x4x2_S_S_amb = (FFTConvolver2x4x2 *)malloc(sizeof(FFTConvolver2x4x2));
			if (!newConv.conv1d2x4x2_S_S_amb) { ret = 0; goto finalize; }
			FFTConvolver2x4x2Init(newConv.conv1d2x4x2_S_S_amb);
			ret = FFTConvolver2x4x2LoadImpulseResponse(newConv.conv1d2x4x2_S_S_amb, (unsigned int)snapBlockSize, finalImpulse[4], finalImpulse[5], finalImpulse[6], finalImpulse[7], (unsigned int)impulseLengthActual);
			if (!ret) goto finalize;
			newConv.isDual8ch = 1;
			newConv.process = Convolver1DProcessDual8ch_S_S;
		}
	}
	else
	{
		if (seg2Len < 1)
			seg2Len = 1;
		if (impChannels == 1)
		{
			newConv.conv1d2x2_T_S = (TwoStageFFTConvolver2x2 *)malloc(sizeof(TwoStageFFTConvolver2x2));
			if (!newConv.conv1d2x2_T_S) { ret = 0; goto finalize; }
			TwoStageFFTConvolver2x2Init(newConv.conv1d2x2_T_S);
			ret = TwoStageFFTConvolver2x2LoadImpulseResponse(newConv.conv1d2x2_T_S, (unsigned int)snapBlockSize, seg2Len, finalImpulse[0], finalImpulse[0], (unsigned int)impulseLengthActual);
			if (!ret) goto finalize;
			newConv.process = Convolver1DProcessTwoStageFFTConvolver2x2;
		}
		else if (impChannels == 2)
		{
			newConv.conv1d2x2_T_S = (TwoStageFFTConvolver2x2 *)malloc(sizeof(TwoStageFFTConvolver2x2));
			if (!newConv.conv1d2x2_T_S) { ret = 0; goto finalize; }
			TwoStageFFTConvolver2x2Init(newConv.conv1d2x2_T_S);
			ret = TwoStageFFTConvolver2x2LoadImpulseResponse(newConv.conv1d2x2_T_S, (unsigned int)snapBlockSize, seg2Len, finalImpulse[0], finalImpulse[1], (unsigned int)impulseLengthActual);
			if (!ret) goto finalize;
			newConv.process = Convolver1DProcessTwoStageFFTConvolver2x2;
		}
		else if (impChannels == 4)
		{
			newConv.conv1d2x4x2_T_S = (TwoStageFFTConvolver2x4x2 *)malloc(sizeof(TwoStageFFTConvolver2x4x2));
			if (!newConv.conv1d2x4x2_T_S) { ret = 0; goto finalize; }
			TwoStageFFTConvolver2x4x2Init(newConv.conv1d2x4x2_T_S);
			ret = TwoStageFFTConvolver2x4x2LoadImpulseResponse(newConv.conv1d2x4x2_T_S, (unsigned int)snapBlockSize, seg2Len, finalImpulse[0], finalImpulse[1], finalImpulse[2], finalImpulse[3], (unsigned int)impulseLengthActual);
			if (!ret) goto finalize;
			newConv.process = Convolver1DProcessTwoStageFFTConvolver2x4x2;
		}
		else if (impChannels == 8)
		{
			newConv.conv1d2x4x2_T_S = (TwoStageFFTConvolver2x4x2 *)malloc(sizeof(TwoStageFFTConvolver2x4x2));
			if (!newConv.conv1d2x4x2_T_S) { ret = 0; goto finalize; }
			TwoStageFFTConvolver2x4x2Init(newConv.conv1d2x4x2_T_S);
			ret = TwoStageFFTConvolver2x4x2LoadImpulseResponse(newConv.conv1d2x4x2_T_S, (unsigned int)snapBlockSize, seg2Len, finalImpulse[0], finalImpulse[1], finalImpulse[2], finalImpulse[3], (unsigned int)impulseLengthActual);
			if (!ret) goto finalize;
			newConv.conv1d2x4x2_T_S_amb = (TwoStageFFTConvolver2x4x2 *)malloc(sizeof(TwoStageFFTConvolver2x4x2));
			if (!newConv.conv1d2x4x2_T_S_amb) { ret = 0; goto finalize; }
			TwoStageFFTConvolver2x4x2Init(newConv.conv1d2x4x2_T_S_amb);
			ret = TwoStageFFTConvolver2x4x2LoadImpulseResponse(newConv.conv1d2x4x2_T_S_amb, (unsigned int)snapBlockSize, seg2Len, finalImpulse[4], finalImpulse[5], finalImpulse[6], finalImpulse[7], (unsigned int)impulseLengthActual);
			if (!ret) goto finalize;
			newConv.isDual8ch = 1;
			newConv.process = Convolver1DProcessDual8ch_T_S;
		}
	}

finalize:
	if (finalImpulse)
	{
		for (unsigned int i = 0; i < impChannels; i++)
			free(finalImpulse[i]);
		free(finalImpulse);
	}

	Convolver1D oldConv;
	float *oldStorage = NULL;
	if (ret)
	{
		/* Fast pointer swap under jdsp_lock so the audio thread never stalls during IR build. */
		jdsp_lock(jdsp);
		if (!updateOld && jdsp->convGeneration != snapGen)
		{
			jdsp_unlock(jdsp);
			Convolver1DFreeStruct(&newConv);
			return 1;
		}
		oldConv = jdsp->conv;
		jdsp->conv = newConv;
		if (updateOld)
		{
			oldStorage = jdsp->impulseResponseStorage.impulseResponse;
			jdsp->impulseResponseStorage.impulseResponse = newStorage;
			jdsp->impulseResponseStorage.impChannels = impChannels;
			jdsp->impulseResponseStorage.impulseLengthActual = (unsigned int)impulseLengthActual;
			jdsp->convGeneration++;
		}
		jdsp_unlock(jdsp);
		Convolver1DFreeStruct(&oldConv);
		free(oldStorage);
		return 1;
	}
	else
	{
		Convolver1DFreeStruct(&newConv);
		free(newStorage);
		// Only tear down the active convolver on an explicit user load (updateOld != 0).
		// A failed background benchmark refresh (updateOld == 0) preserves the working convolver.
		if (updateOld)
		{
			jdsp_lock(jdsp);
			jdsp->convolverEnabled = 0;
			oldConv = jdsp->conv;
			memset(&jdsp->conv, 0, sizeof(jdsp->conv));
			jdsp_unlock(jdsp);
			Convolver1DFreeStruct(&oldConv);
		}
		return -2;
	}
}
