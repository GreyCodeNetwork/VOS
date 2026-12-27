// Container Riru-ABI Zygote bridge for LSPosed inside VOS's tawcroot sandbox.
// Loaded in service zygote via LD_PRELOAD when LSPosed is enabled; no ptrace needed.

#include <android/log.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <jni.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#include "dobby.h"
#include "riru.h"

#define LOGI(...) do { __android_log_print(ANDROID_LOG_INFO, "VosRiru", __VA_ARGS__); trace_log("I", __VA_ARGS__); } while (0)
#define LOGE(...) do { __android_log_print(ANDROID_LOG_ERROR, "VosRiru", __VA_ARGS__); trace_log("E", __VA_ARGS__); } while (0)

namespace {

constexpr const char *kLspdModuleDir = "/system/etc/vos-lsposed/riru_lsposed";
constexpr const char *kLspdLibPath = "/system/lib64/libvos_lspd.so";
constexpr const char *kStartRegSym = "_ZN7android14AndroidRuntime8startRegEP7_JNIEnv";
constexpr const char *kTracePath = "/data/adb/lspd/vos_riru.log";

void trace_log(const char *lvl, const char *fmt, ...) {
    int fd = open(kTracePath, O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0644);
    if (fd < 0) fd = open("/data/local/tmp/vos_riru.log", O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0644);
    if (fd < 0) return;
    char buf[512];
    int n = snprintf(buf, sizeof(buf), "[%s pid=%d] ", lvl, getpid());
    if (n > 0 && n < static_cast<int>(sizeof(buf))) {
        va_list ap;
        va_start(ap, fmt);
        int m = vsnprintf(buf + n, sizeof(buf) - n - 1, fmt, ap);
        va_end(ap);
        if (m > 0) n += (n + m < static_cast<int>(sizeof(buf)) - 1) ? m : (static_cast<int>(sizeof(buf)) - 1 - n);
    }
    buf[n++] = '\n';
    (void)write(fd, buf, static_cast<size_t>(n));
    close(fd);
}

int g_allow_unload = 0;
RiruVersionedModuleInfo *g_module = nullptr;
bool g_loaded_called = false;

using StartRegFn = jint (*)(JNIEnv *);
StartRegFn g_orig_start_reg = nullptr;

using RegisterNativesFn = jint (*)(JNIEnv *, jclass, const JNINativeMethod *, jint);
RegisterNativesFn g_orig_register_natives = nullptr;

using NativeForkAndSpecializeFn = jint (*)(
    JNIEnv *, jclass, jint, jint, jintArray, jint, jobjectArray, jint,
    jstring, jstring, jintArray, jintArray, jboolean, jstring, jstring,
    jboolean, jobjectArray, jobjectArray, jboolean, jboolean);
NativeForkAndSpecializeFn g_orig_fork_and_specialize = nullptr;

using NativeForkSystemServerFn = jint (*)(
    JNIEnv *, jclass, uid_t, gid_t, jintArray, jint, jobjectArray, jlong, jlong);
NativeForkSystemServerFn g_orig_fork_system_server = nullptr;

using NativeSpecializeAppProcessFn = void (*)(
    JNIEnv *, jclass, jint, jint, jintArray, jint, jobjectArray, jint,
    jstring, jstring, jboolean, jstring, jstring, jboolean, jobjectArray,
    jobjectArray, jboolean, jboolean);
NativeSpecializeAppProcessFn g_orig_specialize_app_process = nullptr;

bool is_zygote_process() {
    int fd = open("/proc/self/cmdline", O_RDONLY | O_CLOEXEC);
    if (fd < 0) return false;
    char buf[512];
    ssize_t n = read(fd, buf, sizeof(buf) - 1);
    close(fd);
    if (n <= 0) return false;
    for (ssize_t i = 0; i < n;) {
        size_t len = strnlen(buf + i, static_cast<size_t>(n - i));
        if (len == 8 && memcmp(buf + i, "--zygote", 8) == 0) return true;
        i += static_cast<ssize_t>(len) + 1;
    }
    return false;
}

bool ensure_lspd_loaded() {
    if (g_module) return true;
    void *handle = dlopen(kLspdLibPath, RTLD_NOW | RTLD_LOCAL);
    if (!handle) {
        const char *err = dlerror();
        LOGE("dlopen(%s) failed: %s", kLspdLibPath, err ? err : "unknown");
        return false;
    }
    auto *init_fn = reinterpret_cast<RiruInit_t *>(dlsym(handle, "init"));
    if (!init_fn) {
        const char *err = dlerror();
        LOGE("dlsym(init) failed: %s", err ? err : "unknown");
        return false;
    }
    static Riru riru{
        .riruApiVersion = 26,
        .unused = nullptr,
        .magiskModulePath = kLspdModuleDir,
        .allowUnload = &g_allow_unload,
    };
    g_module = init_fn(&riru);
    if (!g_module) {
        LOGE("liblspd init() returned null");
        return false;
    }
    LOGI("loaded LSPosed module v%d (%s)", g_module->moduleInfo.version,
         g_module->moduleInfo.versionName ? g_module->moduleInfo.versionName : "?");
    return true;
}

jint hook_nativeForkAndSpecialize(
    JNIEnv *env, jclass clazz, jint uid, jint gid, jintArray gids, jint runtimeFlags,
    jobjectArray rlimits, jint mountExternal, jstring seInfo, jstring niceName,
    jintArray fdsToClose, jintArray fdsToIgnore, jboolean is_child_zygote,
    jstring instructionSet, jstring appDataDir, jboolean isTopApp,
    jobjectArray pkgDataInfoList, jobjectArray allowlistedDataInfoList,
    jboolean bindMountAppDataDirs, jboolean bindMountAppStorageDirs) {
    static bool logged_pre = false;
    if (!logged_pre) { logged_pre = true; LOGI("hook_nativeForkAndSpecialize first call uid=%d", uid); }
    if (g_module && g_module->moduleInfo.forkAndSpecializePre) {
        g_allow_unload = 0;
        g_module->moduleInfo.forkAndSpecializePre(
            env, clazz, &uid, &gid, &gids, &runtimeFlags, &rlimits, &mountExternal,
            &seInfo, &niceName, &fdsToClose, &fdsToIgnore, &is_child_zygote,
            &instructionSet, &appDataDir, &isTopApp, &pkgDataInfoList,
            &allowlistedDataInfoList, &bindMountAppDataDirs, &bindMountAppStorageDirs);
    }
    jint res = g_orig_fork_and_specialize(
        env, clazz, uid, gid, gids, runtimeFlags, rlimits, mountExternal,
        seInfo, niceName, fdsToClose, fdsToIgnore, is_child_zygote,
        instructionSet, appDataDir, isTopApp, pkgDataInfoList,
        allowlistedDataInfoList, bindMountAppDataDirs, bindMountAppStorageDirs);
    if (res == 0) {
        static bool logged_child = false;
        if (!logged_child) { logged_child = true; LOGI("forkAndSpecializePost child uid=%d", uid); }
    }
    if (g_module && g_module->moduleInfo.forkAndSpecializePost) {
        g_module->moduleInfo.forkAndSpecializePost(env, clazz, res);
    }
    if (res == 0 && g_allow_unload) {
        // LSPosed calls Service::ReleaseInstance() when skipping a child (e.g. webview_zygote
        // or app_zygote) and expects Riru to unload it; leaving g_module active causes a NULL
        // dereference on the child zygote's next fork.
        g_module = nullptr;
    }
    return res;
}

jint hook_nativeForkSystemServer(
    JNIEnv *env, jclass clazz, uid_t uid, gid_t gid, jintArray gids, jint runtimeFlags,
    jobjectArray rlimits, jlong permittedCapabilities, jlong effectiveCapabilities) {
    LOGI("hook_nativeForkSystemServer pre uid=%u", static_cast<unsigned>(uid));
    if (g_module && g_module->moduleInfo.forkSystemServerPre) {
        g_allow_unload = 0;
        g_module->moduleInfo.forkSystemServerPre(
            env, clazz, &uid, &gid, &gids, &runtimeFlags, &rlimits,
            &permittedCapabilities, &effectiveCapabilities);
    }
    jint res = g_orig_fork_system_server(
        env, clazz, uid, gid, gids, runtimeFlags, rlimits,
        permittedCapabilities, effectiveCapabilities);
    LOGI("hook_nativeForkSystemServer post res=%d", res);
    if (g_module && g_module->moduleInfo.forkSystemServerPost) {
        g_module->moduleInfo.forkSystemServerPost(env, clazz, res);
    }
    if (res == 0) {
        LOGI("forkSystemServerPost completed");
        if (g_allow_unload) g_module = nullptr;
    }
    return res;
}

void hook_nativeSpecializeAppProcess(
    JNIEnv *env, jclass clazz, jint uid, jint gid, jintArray gids, jint runtimeFlags,
    jobjectArray rlimits, jint mountExternal, jstring seInfo, jstring niceName,
    jboolean startChildZygote, jstring instructionSet, jstring appDataDir,
    jboolean isTopApp, jobjectArray pkgDataInfoList, jobjectArray allowlistedDataInfoList,
    jboolean bindMountAppDataDirs, jboolean bindMountAppStorageDirs) {
    if (g_module && g_module->moduleInfo.specializeAppProcessPre) {
        g_allow_unload = 0;
        g_module->moduleInfo.specializeAppProcessPre(
            env, clazz, &uid, &gid, &gids, &runtimeFlags, &rlimits, &mountExternal,
            &seInfo, &niceName, &startChildZygote, &instructionSet, &appDataDir,
            &isTopApp, &pkgDataInfoList, &allowlistedDataInfoList,
            &bindMountAppDataDirs, &bindMountAppStorageDirs);
    }
    g_orig_specialize_app_process(
        env, clazz, uid, gid, gids, runtimeFlags, rlimits, mountExternal,
        seInfo, niceName, startChildZygote, instructionSet, appDataDir,
        isTopApp, pkgDataInfoList, allowlistedDataInfoList,
        bindMountAppDataDirs, bindMountAppStorageDirs);
    if (g_module && g_module->moduleInfo.specializeAppProcessPost) {
        g_module->moduleInfo.specializeAppProcessPost(env, clazz);
    }
    if (g_allow_unload) {
        g_module = nullptr;
    }
}

bool has_zygote_method(const JNINativeMethod *methods, jint numMethods) {
    if (!methods || numMethods <= 0) return false;
    for (jint i = 0; i < numMethods; ++i) {
        if (methods[i].name && strcmp(methods[i].name, "nativeForkAndSpecialize") == 0) {
            return true;
        }
    }
    return false;
}

jint hook_RegisterNatives(JNIEnv *env, jclass clazz,
                          const JNINativeMethod *methods, jint numMethods) {
    if (has_zygote_method(methods, numMethods) && ensure_lspd_loaded()) {
        if (!g_loaded_called && g_module->moduleInfo.onModuleLoaded) {
            g_loaded_called = true;
            LOGI("calling onModuleLoaded");
            g_module->moduleInfo.onModuleLoaded();
        }
        auto *patched = static_cast<JNINativeMethod *>(
            calloc(static_cast<size_t>(numMethods), sizeof(JNINativeMethod)));
        if (patched) {
            memcpy(patched, methods, static_cast<size_t>(numMethods) * sizeof(JNINativeMethod));
            for (jint i = 0; i < numMethods; ++i) {
                if (!patched[i].name || !patched[i].fnPtr) continue;
                if (strcmp(patched[i].name, "nativeForkAndSpecialize") == 0) {
                    g_orig_fork_and_specialize =
                        reinterpret_cast<NativeForkAndSpecializeFn>(patched[i].fnPtr);
                    patched[i].fnPtr = reinterpret_cast<void *>(&hook_nativeForkAndSpecialize);
                    LOGI("hooked Zygote.nativeForkAndSpecialize");
                } else if (strcmp(patched[i].name, "nativeForkSystemServer") == 0) {
                    g_orig_fork_system_server =
                        reinterpret_cast<NativeForkSystemServerFn>(patched[i].fnPtr);
                    patched[i].fnPtr = reinterpret_cast<void *>(&hook_nativeForkSystemServer);
                    LOGI("hooked Zygote.nativeForkSystemServer");
                } else if (strcmp(patched[i].name, "nativeSpecializeAppProcess") == 0) {
                    g_orig_specialize_app_process =
                        reinterpret_cast<NativeSpecializeAppProcessFn>(patched[i].fnPtr);
                    patched[i].fnPtr = reinterpret_cast<void *>(&hook_nativeSpecializeAppProcess);
                    LOGI("hooked Zygote.nativeSpecializeAppProcess");
                }
            }
            jint rc = g_orig_register_natives(env, clazz, patched, numMethods);
            free(patched);
            return rc;
        }
    }
    return g_orig_register_natives(env, clazz, methods, numMethods);
}

jint hook_startReg(JNIEnv *env) {
    LOGI("entered hook_startReg env=%p", static_cast<void *>(env));
    if (!env || !env->functions || !env->functions->RegisterNatives) {
        return g_orig_start_reg(env);
    }
    const JNINativeInterface *orig_funcs = env->functions;
    JNINativeInterface patched_funcs = *orig_funcs;
    g_orig_register_natives = orig_funcs->RegisterNatives;
    patched_funcs.RegisterNatives = &hook_RegisterNatives;
    env->functions = &patched_funcs;
    jint rc = g_orig_start_reg(env);
    env->functions = orig_funcs;
    return rc;
}

__attribute__((constructor)) void vos_riru_init() {
    if (!is_zygote_process()) return;
    LOGI("vos_riru_init entered in zygote");
    // Prevent forked child processes from re-preloading inside unrelated binaries.
    unsetenv("LD_PRELOAD");
    void *rt = dlopen("libandroid_runtime.so", RTLD_NOLOAD | RTLD_NOW);
    void *sym = rt ? dlsym(rt, kStartRegSym) : nullptr;
    if (!sym) sym = dlsym(RTLD_DEFAULT, kStartRegSym);
    if (!sym) {
        LOGE("startReg symbol not found (rt=%p)", rt);
        return;
    }
    if (DobbyHook(sym, reinterpret_cast<dobby_dummy_func_t>(&hook_startReg),
                  reinterpret_cast<dobby_dummy_func_t *>(&g_orig_start_reg)) != 0) {
        LOGE("DobbyHook(startReg) failed");
        return;
    }
    LOGI("armed Zygote startReg hook at %p", sym);
}

}  // namespace
