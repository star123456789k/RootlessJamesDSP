void NSEEL_HOSTSTUB_EnterMutex() { }
void NSEEL_HOSTSTUB_LeaveMutex() { }
#include <math.h>
#include "../jdsp_header.h"
void LiveProgConstructor(JamesDSPLib *jdsp)
{
	LiveProg *pg = &jdsp->eel;
    pg->active = 1;
	pg->compileSucessfully = 0;
	pg->codehandleInit = 0;
	pg->codehandleProcess = 0;
	pg->vm = NSEEL_VM_alloc(); // create virtual machine
	pg->vmFs = NSEEL_VM_regvar(pg->vm, "srate");
	*pg->vmFs = jdsp->fs;
	pg->input1 = NSEEL_VM_regvar(pg->vm, "spl0");
	pg->input2 = NSEEL_VM_regvar(pg->vm, "spl1");
	pg->outAmb1 = NULL;
	pg->outAmb2 = NULL;
	pg->usesAuxBus = 0;
}
void LiveProgDestructor(JamesDSPLib *jdsp)
{
	if (jdsp->eel.vm)
	{
		NSEEL_code_free(jdsp->eel.codehandleInit);
		NSEEL_code_free(jdsp->eel.codehandleProcess);
		NSEEL_VM_free(jdsp->eel.vm);
	}
}
void LiveProgEnable(JamesDSPLib *jdsp)
{
	*jdsp->eel.vmFs = jdsp->fs;
	jdsp->liveprogEnabled = 1;
}
void LiveProgDisable(JamesDSPLib *jdsp)
{
	jdsp->liveprogEnabled = 0;
}
int LiveProgLoadCode(JamesDSPLib *jdsp, char *codeTextInit, char *codeTextProcess)
{
	LiveProg *pg = &jdsp->eel;
	pg->compileSucessfully = 0;
	pg->outAmb1 = NULL;
	pg->outAmb2 = NULL;
	pg->usesAuxBus = 0;
	compileContext *ctx = (compileContext*)pg->vm;
	NSEEL_VM_freevars(pg->vm);
	NSEEL_init_memRegion(pg->vm);
	memset(ctx->ram_state, 0, sizeof(ctx->ram_state));
	pg->vmFs = NSEEL_VM_regvar(pg->vm, "srate");
	*pg->vmFs = jdsp->fs;
	pg->input1 = NSEEL_VM_regvar(pg->vm, "spl0");
	pg->input2 = NSEEL_VM_regvar(pg->vm, "spl1");
	if (pg->codehandleInit)
	{
		NSEEL_code_free(pg->codehandleInit);
		pg->codehandleInit = 0;
	}
	if (pg->codehandleProcess)
	{
		NSEEL_code_free(pg->codehandleProcess);
		pg->codehandleProcess = 0;
	}
	ctx->functions_common = 0;
	pg->codehandleInit = NSEEL_code_compile_ex(pg->vm, codeTextInit, 0, 1);
	if (!pg->codehandleInit)
	{
		pg->compileSucessfully = 0;
		return -1;
	}
	NSEEL_code_execute(pg->codehandleInit);
	pg->codehandleProcess = NSEEL_code_compile(pg->vm, codeTextProcess, 0);
	if (pg->codehandleInit && pg->codehandleProcess)
	{
		if (pg->codehandleProcess)
		{
			pg->compileSucessfully = 1;
			pg->outAmb1 = NSEEL_VM_getvar(pg->vm, "spl2");
			pg->outAmb2 = NSEEL_VM_getvar(pg->vm, "spl3");
			pg->usesAuxBus = (pg->outAmb1 != NULL || pg->outAmb2 != NULL) ? 1 : 0;
		}
		else
			pg->compileSucessfully = 0;
	}
	else
	{
		pg->compileSucessfully = 0;
		return -3;
	}
	return 1;
}
const char* checkErrorCode(int errCode)
{
	switch (errCode)
	{
	case 0:
		return "@init section not found";
	case -1:
		return "Syntax error at @init section";
	case -2:
		return "@sample section not found";
	case -3:
		return "Syntax error at @sample section";
	default:
		return "No syntax errors detected";
	}
}
int LiveProgStringParser(JamesDSPLib *jdsp, char *eelCode)
{
	jdsp_lock(jdsp);
	long long strLen = (long long)strlen(eelCode);
	const char *initTag = strstr(eelCode, "@init");
	if (!initTag)
	{
		jdsp_unlock(jdsp);
		return 0;
	}
	const char *sampleTag = strstr(eelCode, "@sample");
	if (!sampleTag)
	{
		jdsp_unlock(jdsp);
		return -2;
	}

	const char *initStart = initTag + 5;
	if (*initStart == '\r') initStart++;
	if (*initStart == '\n') initStart++;

	const char *sampleStart = sampleTag + 7;
	if (*sampleStart == '\r') sampleStart++;
	if (*sampleStart == '\n') sampleStart++;

	char *codeTextInit = (char*)calloc((size_t)strLen + 1, sizeof(char));
	char *codeTextProcess = (char*)calloc((size_t)strLen + 1, sizeof(char));
	if (!codeTextInit || !codeTextProcess)
	{
		free(codeTextInit);
		free(codeTextProcess);
		jdsp_unlock(jdsp);
		return -1;
	}

	int errorMsg = 1;
	if (initTag < sampleTag)
	{
		long long initLen = sampleTag - initStart;
		if (initLen > 0)
			memcpy(codeTextInit, initStart, (size_t)initLen);
		strcpy(codeTextProcess, sampleStart);
	}
	else
	{
		long long sampleLen = initTag - sampleStart;
		if (sampleLen > 0)
			memcpy(codeTextProcess, sampleStart, (size_t)sampleLen);
		strcpy(codeTextInit, initStart);
	}
	errorMsg = LiveProgLoadCode(jdsp, codeTextInit, codeTextProcess);
	free(codeTextInit);
	free(codeTextProcess);
	jdsp_unlock(jdsp);
	return errorMsg;
}
void LiveProgProcess(JamesDSPLib *jdsp, size_t n)
{
	LiveProg *eel = &jdsp->eel;
    if (eel->compileSucessfully && eel->active)
	{
		float *aux0 = jdsp->auxBuffer[0];
		float *aux1 = jdsp->auxBuffer[1];
		for (size_t i = 0; i < n; i++)
		{
			*eel->input1 = jdsp->tmpBuffer[0][i];
			*eel->input2 = jdsp->tmpBuffer[1][i];
			if (eel->outAmb1) *eel->outAmb1 = 0.0f;
			if (eel->outAmb2) *eel->outAmb2 = 0.0f;
			NSEEL_code_execute(eel->codehandleProcess);

			// Prevent broken scripts (returning NaN or inf) causing permanent audio loss
			float pL = (float)*eel->input1;
			float pR = (float)*eel->input2;
			jdsp->tmpBuffer[0][i] = isfinite(pL) ? pL : 0.0f;
			jdsp->tmpBuffer[1][i] = isfinite(pR) ? pR : 0.0f;

			if (aux0 && aux1)
			{
				float aL = eel->outAmb1 ? (float)*eel->outAmb1 : 0.0f;
				float aR = eel->outAmb2 ? (float)*eel->outAmb2 : 0.0f;
				aux0[i] = isfinite(aL) ? aL : 0.0f;
				aux1[i] = isfinite(aR) ? aR : 0.0f;
			}
		}
	}
}
