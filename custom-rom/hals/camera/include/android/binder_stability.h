#pragma once
/* In every Android's libbinder_ndk.so, but not in the NDK's headers */
#include <android/binder_ibinder.h>
#ifdef __cplusplus
extern "C" {
#endif
void AIBinder_markVintfStability(AIBinder* binder);
#ifdef __cplusplus
}
#endif
