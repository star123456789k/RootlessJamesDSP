#include "EELStdOutExtension.h"
#include "Effects/eel2/ns-eel.h"
#include "jdsp_header.h"
#include <pthread.h>

static stdOutHandler _stdOutHandlerPtr = NULL;
static void* _stdOutHandlerUserPtr = NULL;
static pthread_once_t gGlobalMemOnce = PTHREAD_ONCE_INIT;

static void initGlobalMemoryOnce(void)
{
    JamesDSPGlobalMemoryAllocation();
}

void JamesDSPEnsureGlobalMemoryAllocated(void)
{
    pthread_once(&gGlobalMemOnce, initGlobalMemoryOnce);
}

void writeCircularStringBuf(char *cmdCur)
{
    if(_stdOutHandlerPtr != NULL)
    {
        _stdOutHandlerPtr(cmdCur, _stdOutHandlerUserPtr);
    }
}

void setStdOutHandler(stdOutHandler funcPtr, void* userData)
{
    _stdOutHandlerPtr = funcPtr;
    _stdOutHandlerUserPtr = userData;
}

int isStdOutHandlerSet()
{
    return _stdOutHandlerPtr != NULL;
}
