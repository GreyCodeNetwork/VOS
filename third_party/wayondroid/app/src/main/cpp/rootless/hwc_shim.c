/* Preloaded into the composer service of Android 14 and later images.
 *
 * The service asks libhidlbase for four threads and Waydroid's hwcomposer,
 * on a thread of its own, for one. libhidlbase aborts when a pool that
 * already runs is asked to shrink, so it depends on which comes first. One
 * is what they end up with when nothing goes wrong (both callers join too):
 * have the service ask for that. */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <stdbool.h>
#include <stddef.h>

/* android::hardware::configureRpcThreadpool(size_t, bool) */
#define CONFIGURE _ZN7android8hardware22configureRpcThreadpoolEmb

#define STR_(x) #x
#define STR(x) STR_(x)

__attribute__((visibility("default"))) void CONFIGURE(size_t threads, bool caller_joins)
{
    void (*real)(size_t, bool) = (void (*)(size_t, bool))dlsym(RTLD_NEXT, STR(CONFIGURE));
    if (real) real(threads ? 1 : 0, caller_joins);
}
