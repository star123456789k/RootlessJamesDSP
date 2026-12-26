#ifndef EELSTDOUTEXTENSION_H
#define EELSTDOUTEXTENSION_H

#ifdef __cplusplus
extern "C" {
#endif

typedef void (*stdOutHandler)(const char*, void*);

extern void setStdOutHandler(stdOutHandler funcPtr, void* userData);
extern void clearStdOutHandlerIfOwner(void* userData);
extern int isStdOutHandlerSet();
extern void JamesDSPEnsureGlobalMemoryAllocated(void);

#ifdef __cplusplus
}
#endif

#endif // EELSTDOUTEXTENSION_H
