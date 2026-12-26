#include "EELStdOutExtension.h"
#include "Effects/eel2/ns-eel.h"
#include "jdsp_header.h"
#include <pthread.h>

static stdOutHandler _stdOutHandlerPtr = NULL;
static void* _stdOutHandlerUserPtr = NULL;
static pthread_mutex_t gStdOutMutex = PTHREAD_MUTEX_INITIALIZER;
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
    stdOutHandler fn = NULL;
    void* ctx = NULL;
    pthread_mutex_lock(&gStdOutMutex);
    fn = _stdOutHandlerPtr;
    ctx = _stdOutHandlerUserPtr;
    pthread_mutex_unlock(&gStdOutMutex);

    if (fn != NULL)
    {
        fn(cmdCur, ctx);
    }
}

void setStdOutHandler(stdOutHandler funcPtr, void* userData)
{
    pthread_mutex_lock(&gStdOutMutex);
    _stdOutHandlerPtr = funcPtr;
    _stdOutHandlerUserPtr = userData;
    pthread_mutex_unlock(&gStdOutMutex);
}

void clearStdOutHandlerIfOwner(void* userData)
{
    pthread_mutex_lock(&gStdOutMutex);
    if (_stdOutHandlerUserPtr == userData)
    {
        _stdOutHandlerPtr = NULL;
        _stdOutHandlerUserPtr = NULL;
    }
    pthread_mutex_unlock(&gStdOutMutex);
}

int isStdOutHandlerSet()
{
    pthread_mutex_lock(&gStdOutMutex);
    int isSet = (_stdOutHandlerPtr != NULL);
    pthread_mutex_unlock(&gStdOutMutex);
    return isSet;
}
