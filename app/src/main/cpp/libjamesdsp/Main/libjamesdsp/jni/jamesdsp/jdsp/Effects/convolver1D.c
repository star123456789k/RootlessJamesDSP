#include <string.h>
#include <stdlib.h>
#include <errno.h>
#include <math.h>
#include <float.h>
#include "../jdsp_header.h"
void Convolver1DEnable(JamesDSPLib *jdsp)
{
	if (jdsp->conv.process)
		jdsp->convolverEnabled = 1;
}
void Convolver1DDisable(JamesDSPLib *jdsp)
{
	jdsp->convolverEnabled = 0;
}
void Convolver1DConstructor(JamesDSPLib *jdsp)
{
	memset(&jdsp->conv, 0, sizeof(jdsp->conv));
}
void Convolver1DDestructor(JamesDSPLib *jdsp)
{
	if (jdsp->conv.conv1d2x2_S_S)
	{
		FFTConvolver2x2Free(jdsp->conv.conv1d2x2_S_S);
		free(jdsp->conv.conv1d2x2_S_S);
	}
	if (jdsp->conv.conv1d2x2_T_S)
	{
		TwoStageFFTConvolver2x2Free(jdsp->conv.conv1d2x2_T_S);
		free(jdsp->conv.conv1d2x2_T_S);
	}
	if (jdsp->conv.conv1d2x4x2_S_S)
	{
		FFTConvolver2x4x2Free(jdsp->conv.conv1d2x4x2_S_S);
		free(jdsp->conv.conv1d2x4x2_S_S);
	}
	if (jdsp->conv.conv1d2x4x2_T_S)
	{
		TwoStageFFTConvolver2x4x2Free(jdsp->conv.conv1d2x4x2_T_S);
		free(jdsp->conv.conv1d2x4x2_T_S);
	}
	if (jdsp->conv.conv1d2x4x2_S_S_amb)
	{
		FFTConvolver2x4x2Free(jdsp->conv.conv1d2x4x2_S_S_amb);
		free(jdsp->conv.conv1d2x4x2_S_S_amb);
	}
	if (jdsp->conv.conv1d2x4x2_T_S_amb)
	{
		TwoStageFFTConvolver2x4x2Free(jdsp->conv.conv1d2x4x2_T_S_amb);
		free(jdsp->conv.conv1d2x4x2_T_S_amb);
	}
	memset(&jdsp->conv, 0, sizeof(jdsp->conv));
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
	for (size_t i = 0; i < n; i++)
	{
		jdsp->tmpBuffer[0][i] += jdsp->auxBuffer[0][i];
		jdsp->tmpBuffer[1][i] += jdsp->auxBuffer[1][i];
	}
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
	for (size_t i = 0; i < n; i++)
	{
		jdsp->tmpBuffer[0][i] += jdsp->auxBuffer[0][i];
		jdsp->tmpBuffer[1][i] += jdsp->auxBuffer[1][i];
	}
}
int Convolver1DLoadImpulseResponse(JamesDSPLib *jdsp, float *tempImpulseFloat, unsigned int impChannels, size_t impulseLengthActual, char updateOld)
{
	jdsp_lock(jdsp);
	if (impChannels != 1 && impChannels != 2 && impChannels != 4 && impChannels != 8)
	{
		jdsp_unlock(jdsp);
		return -2;
	}
	Convolver1DDestructor(jdsp);
	if (updateOld)
	{
		if (jdsp->impulseResponseStorage.impulseResponse)
			free(jdsp->impulseResponseStorage.impulseResponse);
		jdsp->impulseResponseStorage.impulseResponse = (float *)malloc(impChannels * impulseLengthActual * sizeof(float));
		if (!jdsp->impulseResponseStorage.impulseResponse)
		{
			jdsp->impulseResponseStorage.impChannels = 0;
			jdsp->impulseResponseStorage.impulseLengthActual = 0;
			jdsp_unlock(jdsp);
			return -2;
		}
		memcpy(jdsp->impulseResponseStorage.impulseResponse, tempImpulseFloat, impChannels * impulseLengthActual * sizeof(float));
		jdsp->impulseResponseStorage.impChannels = impChannels;
		jdsp->impulseResponseStorage.impulseLengthActual = impulseLengthActual;
	}
	Convolver1DConstructor(jdsp);
	float **finalImpulse = (float**)malloc(impChannels * sizeof(float*));
	memset(finalImpulse, 0, impChannels * sizeof(float*));
	int ret = 1;
	if (!finalImpulse)
	{
		ret = 0;
		goto bufDeleteAndUnlock;
	}
	for (unsigned int i = 0; i < impChannels; i++)
	{
		float* channelbuf = (float*)malloc(impulseLengthActual * sizeof(float));
		if (!channelbuf)
		{
			ret = 0;
			goto bufDeleteAndUnlock;
		}
		float* p = tempImpulseFloat + i;
		for (unsigned int j = 0; j < impulseLengthActual; j++)
			channelbuf[j] = p[j * impChannels];
		finalImpulse[i] = channelbuf;
	}
	unsigned int seg2Len = 0;
	if (selectConvPartitions(jdsp, impulseLengthActual, &seg2Len) == 1)
	{
		if (impChannels == 1)
		{
			jdsp->conv.conv1d2x2_S_S = (FFTConvolver2x2*)malloc(sizeof(FFTConvolver2x2));
			if (!jdsp->conv.conv1d2x2_S_S)
			{
				ret = 0;
				goto bufDeleteAndUnlock;
			}
			FFTConvolver2x2Init(jdsp->conv.conv1d2x2_S_S);
			ret = FFTConvolver2x2LoadImpulseResponse(jdsp->conv.conv1d2x2_S_S, (unsigned int)jdsp->blockSize, finalImpulse[0], finalImpulse[0], impulseLengthActual);
			if (!ret)
			{
				free(jdsp->conv.conv1d2x2_S_S);
				jdsp->conv.conv1d2x2_S_S = 0;
				goto bufDeleteAndUnlock;
			}
			jdsp->conv.process = Convolver1DProcessFFTConvolver2x2;
		}
		if (impChannels == 2)
		{
			jdsp->conv.conv1d2x2_S_S = (FFTConvolver2x2*)malloc(sizeof(FFTConvolver2x2));
			if (!jdsp->conv.conv1d2x2_S_S)
			{
				ret = 0;
				goto bufDeleteAndUnlock;
			}
			FFTConvolver2x2Init(jdsp->conv.conv1d2x2_S_S);
			ret = FFTConvolver2x2LoadImpulseResponse(jdsp->conv.conv1d2x2_S_S, (unsigned int)jdsp->blockSize, finalImpulse[0], finalImpulse[1], impulseLengthActual);
			if (!ret)
			{
				free(jdsp->conv.conv1d2x2_S_S);
				jdsp->conv.conv1d2x2_S_S = 0;
				goto bufDeleteAndUnlock;
			}
			jdsp->conv.process = Convolver1DProcessFFTConvolver2x2;
		}
		if (impChannels == 4)
		{
			jdsp->conv.conv1d2x4x2_S_S = (FFTConvolver2x4x2*)malloc(sizeof(FFTConvolver2x4x2));
			if (!jdsp->conv.conv1d2x4x2_S_S)
			{
				ret = 0;
				goto bufDeleteAndUnlock;
			}
			FFTConvolver2x4x2Init(jdsp->conv.conv1d2x4x2_S_S);
			ret = FFTConvolver2x4x2LoadImpulseResponse(jdsp->conv.conv1d2x4x2_S_S, (unsigned int)jdsp->blockSize, finalImpulse[0], finalImpulse[1], finalImpulse[2], finalImpulse[3], impulseLengthActual);
			if (!ret)
			{
				free(jdsp->conv.conv1d2x4x2_S_S);
				jdsp->conv.conv1d2x4x2_S_S = 0;
				goto bufDeleteAndUnlock;
			}
			jdsp->conv.process = Convolver1DProcessFFTConvolver2x4x2;
		}
		if (impChannels == 8)
		{
			jdsp->conv.conv1d2x4x2_S_S = (FFTConvolver2x4x2*)malloc(sizeof(FFTConvolver2x4x2));
			if (!jdsp->conv.conv1d2x4x2_S_S)
			{
				ret = 0;
				goto bufDeleteAndUnlock;
			}
			FFTConvolver2x4x2Init(jdsp->conv.conv1d2x4x2_S_S);
			ret = FFTConvolver2x4x2LoadImpulseResponse(jdsp->conv.conv1d2x4x2_S_S, (unsigned int)jdsp->blockSize, finalImpulse[0], finalImpulse[1], finalImpulse[2], finalImpulse[3], impulseLengthActual);
			if (!ret)
			{
				Convolver1DDestructor(jdsp);
				ret = 0;
				goto bufDeleteAndUnlock;
			}
			jdsp->conv.conv1d2x4x2_S_S_amb = (FFTConvolver2x4x2*)malloc(sizeof(FFTConvolver2x4x2));
			if (!jdsp->conv.conv1d2x4x2_S_S_amb)
			{
				Convolver1DDestructor(jdsp);
				ret = 0;
				goto bufDeleteAndUnlock;
			}
			FFTConvolver2x4x2Init(jdsp->conv.conv1d2x4x2_S_S_amb);
			ret = FFTConvolver2x4x2LoadImpulseResponse(jdsp->conv.conv1d2x4x2_S_S_amb, (unsigned int)jdsp->blockSize, finalImpulse[4], finalImpulse[5], finalImpulse[6], finalImpulse[7], impulseLengthActual);
			if (!ret)
			{
				Convolver1DDestructor(jdsp);
				ret = 0;
				goto bufDeleteAndUnlock;
			}
			jdsp->conv.isDual8ch = 1;
			jdsp->conv.process = Convolver1DProcessDual8ch_S_S;
		}
	}
	else
	{
		if (seg2Len < 1)
			seg2Len = 1;
		if (impChannels == 1)
		{
			jdsp->conv.conv1d2x2_T_S = (TwoStageFFTConvolver2x2*)malloc(sizeof(TwoStageFFTConvolver2x2));
			if (!jdsp->conv.conv1d2x2_T_S)
			{
				ret = 0;
				goto bufDeleteAndUnlock;
			}
			TwoStageFFTConvolver2x2Init(jdsp->conv.conv1d2x2_T_S);
			ret = TwoStageFFTConvolver2x2LoadImpulseResponse(jdsp->conv.conv1d2x2_T_S, (unsigned int)jdsp->blockSize, seg2Len, finalImpulse[0], finalImpulse[0], impulseLengthActual);
			if (!ret)
			{
				free(jdsp->conv.conv1d2x2_T_S);
				jdsp->conv.conv1d2x2_T_S = 0;
				goto bufDeleteAndUnlock;
			}
			jdsp->conv.process = Convolver1DProcessTwoStageFFTConvolver2x2;
		}
		if (impChannels == 2)
		{
			jdsp->conv.conv1d2x2_T_S = (TwoStageFFTConvolver2x2*)malloc(sizeof(TwoStageFFTConvolver2x2));
			if (!jdsp->conv.conv1d2x2_T_S)
			{
				ret = 0;
				goto bufDeleteAndUnlock;
			}
			TwoStageFFTConvolver2x2Init(jdsp->conv.conv1d2x2_T_S);
			ret = TwoStageFFTConvolver2x2LoadImpulseResponse(jdsp->conv.conv1d2x2_T_S, (unsigned int)jdsp->blockSize, seg2Len, finalImpulse[0], finalImpulse[1], impulseLengthActual);
			if (!ret)
			{
				free(jdsp->conv.conv1d2x2_T_S);
				jdsp->conv.conv1d2x2_T_S = 0;
				goto bufDeleteAndUnlock;
			}
			jdsp->conv.process = Convolver1DProcessTwoStageFFTConvolver2x2;
		}
		if (impChannels == 4)
		{
			jdsp->conv.conv1d2x4x2_T_S = (TwoStageFFTConvolver2x4x2*)malloc(sizeof(TwoStageFFTConvolver2x4x2));
			if (!jdsp->conv.conv1d2x4x2_T_S)
			{
				ret = 0;
				goto bufDeleteAndUnlock;
			}
			TwoStageFFTConvolver2x4x2Init(jdsp->conv.conv1d2x4x2_T_S);
			ret = TwoStageFFTConvolver2x4x2LoadImpulseResponse(jdsp->conv.conv1d2x4x2_T_S, (unsigned int)jdsp->blockSize, seg2Len, finalImpulse[0], finalImpulse[1], finalImpulse[2], finalImpulse[3], impulseLengthActual);
			if (!ret)
			{
				free(jdsp->conv.conv1d2x4x2_T_S);
				jdsp->conv.conv1d2x4x2_T_S = 0;
				goto bufDeleteAndUnlock;
			}
			jdsp->conv.process = Convolver1DProcessTwoStageFFTConvolver2x4x2;
		}
		if (impChannels == 8)
		{
			jdsp->conv.conv1d2x4x2_T_S = (TwoStageFFTConvolver2x4x2*)malloc(sizeof(TwoStageFFTConvolver2x4x2));
			if (!jdsp->conv.conv1d2x4x2_T_S)
			{
				ret = 0;
				goto bufDeleteAndUnlock;
			}
			TwoStageFFTConvolver2x4x2Init(jdsp->conv.conv1d2x4x2_T_S);
			ret = TwoStageFFTConvolver2x4x2LoadImpulseResponse(jdsp->conv.conv1d2x4x2_T_S, (unsigned int)jdsp->blockSize, seg2Len, finalImpulse[0], finalImpulse[1], finalImpulse[2], finalImpulse[3], impulseLengthActual);
			if (!ret)
			{
				Convolver1DDestructor(jdsp);
				ret = 0;
				goto bufDeleteAndUnlock;
			}
			jdsp->conv.conv1d2x4x2_T_S_amb = (TwoStageFFTConvolver2x4x2*)malloc(sizeof(TwoStageFFTConvolver2x4x2));
			if (!jdsp->conv.conv1d2x4x2_T_S_amb)
			{
				Convolver1DDestructor(jdsp);
				ret = 0;
				goto bufDeleteAndUnlock;
			}
			TwoStageFFTConvolver2x4x2Init(jdsp->conv.conv1d2x4x2_T_S_amb);
			ret = TwoStageFFTConvolver2x4x2LoadImpulseResponse(jdsp->conv.conv1d2x4x2_T_S_amb, (unsigned int)jdsp->blockSize, seg2Len, finalImpulse[4], finalImpulse[5], finalImpulse[6], finalImpulse[7], impulseLengthActual);
			if (!ret)
			{
				Convolver1DDestructor(jdsp);
				ret = 0;
				goto bufDeleteAndUnlock;
			}
			jdsp->conv.isDual8ch = 1;
			jdsp->conv.process = Convolver1DProcessDual8ch_T_S;
		}
	}
bufDeleteAndUnlock:
	for (unsigned int i = 0; i < impChannels; i++)
		if (finalImpulse[i])
			free(finalImpulse[i]);
	if (finalImpulse)
		free(finalImpulse);
	jdsp_unlock(jdsp);
	if (!ret)
		return -2;
	else
		return 1;
}
