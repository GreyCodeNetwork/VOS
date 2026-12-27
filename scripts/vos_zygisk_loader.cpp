// Container Zygisk-v4 ABI Zygote bridge for Vector (LSPosed fork supporting Android 8.1-17)
// inside VOS's tawcroot sandbox. Loaded in service zygote via LD_PRELOAD; no ptrace needed.

#include <android/log.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <jni.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/types.h>
#include <unistd.h>

#include "dobby.h"

#define LOGI(...) do { __android_log_print(ANDROID_LOG_INFO, "VosZygisk", __VA_ARGS__); trace_log("I", __VA_ARGS__); } while (0)
#define LOGE(...) do { __android_log_print(ANDROID_LOG_ERROR, "VosZygisk", __VA_ARGS__); trace_log("E", __VA_ARGS__); } while (0)

namespace {

constexpr const char *kVectorModuleDir = "/system/etc/vos-lsposed/vector";
constexpr const char *kVectorLibPath = "/system/lib64/libvos_vector.so";
constexpr const char *kStartRegSym = "_ZN7android14AndroidRuntime8startRegEP7_JNIEnv";
constexpr const char *kTracePath = "/data/adb/lspd/vos_zygisk.log";

void trace_log(const char *lvl, const char *fmt, ...) {
    int fd = open(kTracePath, O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0644);
    if (fd < 0) fd = open("/data/local/tmp/vos_zygisk.log", O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0644);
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

// Zygisk API v4 structures matching zygisk.hpp (ARM64 LP64).
struct AppSpecializeArgs {
    jint &uid;
    jint &gid;
    jintArray &gids;
    jint &runtime_flags;
    jobjectArray &rlimits;
    jint &mount_external;
    jstring &se_info;
    jstring &nice_name;
    jstring &instruction_set;
    jstring &app_data_dir;

    jintArray *fds_to_ignore;
    jboolean *is_child_zygote;
    jboolean *is_top_app;
    jobjectArray *pkg_data_info_list;
    jobjectArray *whitelisted_data_info_list;
    jboolean *mount_data_dirs;
    jboolean *mount_storage_dirs;
};

struct ServerSpecializeArgs {
    jint &uid;
    jint &gid;
    jintArray &gids;
    jint &runtime_flags;
    jlong &permitted_capabilities;
    jlong &effective_capabilities;
};

struct ModuleAbi {
    long api_version;
    void *impl;
    void (*preAppSpecialize)(void *, AppSpecializeArgs *);
    void (*postAppSpecialize)(void *, const AppSpecializeArgs *);
    void (*preServerSpecialize)(void *, ServerSpecializeArgs *);
    void (*postServerSpecialize)(void *, const ServerSpecializeArgs *);
};

struct ApiTable {
    void *impl;
    bool (*registerModule)(ApiTable *, ModuleAbi *);
    void (*hookJniNativeMethods)(JNIEnv *, const char *, JNINativeMethod *, int);
    void (*pltHookRegister)(dev_t, ino_t, const char *, void *, void **);
    bool (*exemptFd)(int);
    bool (*pltHookCommit)();
    int (*connectCompanion)(void *);
    void (*setOption)(void *, int);
    int (*getModuleDir)(void *);
    uint32_t (*getFlags)(void *);
};

using ZygiskEntryFn = void (*)(ApiTable *, JNIEnv *);
using StartRegFn = jint (*)(JNIEnv *);
using RegisterNativesFn = jint (*)(JNIEnv *, jclass, const JNINativeMethod *, jint);

// API 29 (Android 10) Zygote signatures
using ForkSpec29Fn = jint (*)(
    JNIEnv *, jclass, jint, jint, jintArray, jint, jobjectArray, jint,
    jstring, jstring, jintArray, jintArray, jboolean, jstring, jstring, jboolean);
using SpecApp29Fn = void (*)(
    JNIEnv *, jclass, jint, jint, jintArray, jint, jobjectArray, jint,
    jstring, jstring, jboolean, jstring, jstring, jboolean);

// API 30-35 (Android 11-15) Zygote signatures
using ForkSpec30Fn = jint (*)(
    JNIEnv *, jclass, jint, jint, jintArray, jint, jobjectArray, jint,
    jstring, jstring, jintArray, jintArray, jboolean, jstring, jstring,
    jboolean, jobjectArray, jobjectArray, jboolean, jboolean);
using SpecApp30Fn = void (*)(
    JNIEnv *, jclass, jint, jint, jintArray, jint, jobjectArray, jint,
    jstring, jstring, jboolean, jstring, jstring, jboolean, jobjectArray,
    jobjectArray, jboolean, jboolean);

// API 36-37 (Android 16-17) Zygote signatures (20 / 17 args)
using ForkSpec36Fn = jint (*)(
    JNIEnv *, jclass, jint, jint, jintArray, jint, jobjectArray, jint,
    jstring, jstring, jintArray, jintArray, jboolean, jstring, jstring,
    jboolean, jboolean, jobjectArray, jobjectArray, jboolean, jboolean, jboolean);
using SpecApp36Fn = void (*)(
    JNIEnv *, jclass, jint, jint, jintArray, jint, jobjectArray, jint,
    jstring, jstring, jboolean, jstring, jstring, jboolean, jobjectArray,
    jobjectArray, jboolean, jboolean, jboolean);

using ForkServerFn = jint (*)(
    JNIEnv *, jclass, jint, jint, jintArray, jint, jobjectArray, jlong, jlong);

StartRegFn g_orig_start_reg = nullptr;
RegisterNativesFn g_orig_register_natives = nullptr;
ModuleAbi *g_module = nullptr;
bool g_allow_unload = false;
bool g_entry_called = false;

ForkSpec29Fn g_orig_fork29 = nullptr;
ForkSpec30Fn g_orig_fork30 = nullptr;
ForkSpec36Fn g_orig_fork36 = nullptr;
SpecApp29Fn g_orig_spec29 = nullptr;
SpecApp30Fn g_orig_spec30 = nullptr;
SpecApp36Fn g_orig_spec36 = nullptr;
ForkServerFn g_orig_fork_server = nullptr;

bool api_register_module(ApiTable *, ModuleAbi *mod) {
    if (!mod || mod->api_version < 1) return false;
    g_module = mod;
    LOGI("registered Vector module (api_version=%ld)", mod->api_version);
    return true;
}

void api_hook_jni(JNIEnv *, const char *, JNINativeMethod *, int) {}
void api_plt_register(dev_t, ino_t, const char *, void *, void **) {}
bool api_exempt_fd(int) { return true; }
bool api_plt_commit() { return true; }
int api_connect_companion(void *) { return -1; }
void api_set_option(void *, int opt) {
    // Option::DLCLOSE_MODULE_LIBRARY == 1
    if (opt == 1) g_allow_unload = true;
}
int api_get_module_dir(void *) {
    return open(kVectorModuleDir, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
}
uint32_t api_get_flags(void *) { return 0; }

ApiTable g_api_table{
    .impl = nullptr,
    .registerModule = &api_register_module,
    .hookJniNativeMethods = &api_hook_jni,
    .pltHookRegister = &api_plt_register,
    .exemptFd = &api_exempt_fd,
    .pltHookCommit = &api_plt_commit,
    .connectCompanion = &api_connect_companion,
    .setOption = &api_set_option,
    .getModuleDir = &api_get_module_dir,
    .getFlags = &api_get_flags,
};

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

bool ensure_vector_loaded(JNIEnv *env) {
    if (g_module) return true;
    if (g_entry_called) return false;
    g_entry_called = true;
    void *handle = dlopen(kVectorLibPath, RTLD_NOW | RTLD_LOCAL);
    if (!handle) {
        LOGE("dlopen(%s) failed: %s", kVectorLibPath, dlerror());
        return false;
    }
    auto *entry = reinterpret_cast<ZygiskEntryFn>(dlsym(handle, "zygisk_module_entry"));
    if (!entry) {
        LOGE("dlsym(zygisk_module_entry) failed: %s", dlerror());
        return false;
    }
    entry(&g_api_table, env);
    if (!g_module) {
        LOGE("zygisk_module_entry did not register a module");
        return false;
    }
    return true;
}

jint hook_fork29(JNIEnv *env, jclass clazz, jint uid, jint gid, jintArray gids,
                 jint runtimeFlags, jobjectArray rlimits, jint mountExternal,
                 jstring seInfo, jstring niceName, jintArray fdsToClose,
                 jintArray fdsToIgnore, jboolean isChildZygote,
                 jstring instructionSet, jstring appDataDir, jboolean isTopApp) {
    g_allow_unload = false;
    AppSpecializeArgs args{
        uid, gid, gids, runtimeFlags, rlimits, mountExternal,
        seInfo, niceName, instructionSet, appDataDir,
        &fdsToIgnore, &isChildZygote, &isTopApp,
        nullptr, nullptr, nullptr, nullptr,
    };
    if (g_module && g_module->preAppSpecialize) {
        g_module->preAppSpecialize(g_module->impl, &args);
    }
    jint pid = g_orig_fork29(env, clazz, uid, gid, gids, runtimeFlags, rlimits,
                             mountExternal, seInfo, niceName, fdsToClose, fdsToIgnore,
                             isChildZygote, instructionSet, appDataDir, isTopApp);
    if (pid == 0) {
        if (g_module && g_module->postAppSpecialize) {
            g_module->postAppSpecialize(g_module->impl, &args);
        }
        if (g_allow_unload) g_module = nullptr;
    }
    return pid;
}

jint hook_fork30(JNIEnv *env, jclass clazz, jint uid, jint gid, jintArray gids,
                 jint runtimeFlags, jobjectArray rlimits, jint mountExternal,
                 jstring seInfo, jstring niceName, jintArray fdsToClose,
                 jintArray fdsToIgnore, jboolean isChildZygote,
                 jstring instructionSet, jstring appDataDir, jboolean isTopApp,
                 jobjectArray pkgDataInfoList, jobjectArray allowlistedDataInfoList,
                 jboolean bindMountAppDataDirs, jboolean bindMountAppStorageDirs) {
    g_allow_unload = false;
    AppSpecializeArgs args{
        uid, gid, gids, runtimeFlags, rlimits, mountExternal,
        seInfo, niceName, instructionSet, appDataDir,
        &fdsToIgnore, &isChildZygote, &isTopApp,
        &pkgDataInfoList, &allowlistedDataInfoList,
        &bindMountAppDataDirs, &bindMountAppStorageDirs,
    };
    if (g_module && g_module->preAppSpecialize) {
        g_module->preAppSpecialize(g_module->impl, &args);
    }
    jint pid = g_orig_fork30(env, clazz, uid, gid, gids, runtimeFlags, rlimits,
                             mountExternal, seInfo, niceName, fdsToClose, fdsToIgnore,
                             isChildZygote, instructionSet, appDataDir, isTopApp,
                             pkgDataInfoList, allowlistedDataInfoList,
                             bindMountAppDataDirs, bindMountAppStorageDirs);
    if (pid == 0) {
        if (g_module && g_module->postAppSpecialize) {
            g_module->postAppSpecialize(g_module->impl, &args);
        }
        if (g_allow_unload) g_module = nullptr;
    }
    return pid;
}

jint hook_fork36(JNIEnv *env, jclass clazz, jint uid, jint gid, jintArray gids,
                 jint runtimeFlags, jobjectArray rlimits, jint mountExternal,
                 jstring seInfo, jstring niceName, jintArray fdsToClose,
                 jintArray fdsToIgnore, jboolean isChildZygote,
                 jstring instructionSet, jstring appDataDir, jboolean isTopApp,
                 jboolean extraBool1, jobjectArray pkgDataInfoList,
                 jobjectArray allowlistedDataInfoList, jboolean bindMountAppDataDirs,
                 jboolean bindMountAppStorageDirs, jboolean extraBool2) {
    g_allow_unload = false;
    AppSpecializeArgs args{
        uid, gid, gids, runtimeFlags, rlimits, mountExternal,
        seInfo, niceName, instructionSet, appDataDir,
        &fdsToIgnore, &isChildZygote, &isTopApp,
        &pkgDataInfoList, &allowlistedDataInfoList,
        &bindMountAppDataDirs, &bindMountAppStorageDirs,
    };
    if (g_module && g_module->preAppSpecialize) {
        g_module->preAppSpecialize(g_module->impl, &args);
    }
    jint pid = g_orig_fork36(env, clazz, uid, gid, gids, runtimeFlags, rlimits,
                             mountExternal, seInfo, niceName, fdsToClose, fdsToIgnore,
                             isChildZygote, instructionSet, appDataDir, isTopApp,
                             extraBool1, pkgDataInfoList, allowlistedDataInfoList,
                             bindMountAppDataDirs, bindMountAppStorageDirs, extraBool2);
    if (pid == 0) {
        if (g_module && g_module->postAppSpecialize) {
            g_module->postAppSpecialize(g_module->impl, &args);
        }
        if (g_allow_unload) g_module = nullptr;
    }
    return pid;
}

void hook_spec29(JNIEnv *env, jclass clazz, jint uid, jint gid, jintArray gids,
                 jint runtimeFlags, jobjectArray rlimits, jint mountExternal,
                 jstring seInfo, jstring niceName, jboolean isChildZygote,
                 jstring instructionSet, jstring appDataDir, jboolean isTopApp) {
    g_allow_unload = false;
    AppSpecializeArgs args{
        uid, gid, gids, runtimeFlags, rlimits, mountExternal,
        seInfo, niceName, instructionSet, appDataDir,
        nullptr, &isChildZygote, &isTopApp,
        nullptr, nullptr, nullptr, nullptr,
    };
    if (g_module && g_module->preAppSpecialize) {
        g_module->preAppSpecialize(g_module->impl, &args);
    }
    g_orig_spec29(env, clazz, uid, gid, gids, runtimeFlags, rlimits,
                  mountExternal, seInfo, niceName, isChildZygote,
                  instructionSet, appDataDir, isTopApp);
    if (g_module && g_module->postAppSpecialize) {
        g_module->postAppSpecialize(g_module->impl, &args);
    }
    if (g_allow_unload) g_module = nullptr;
}

void hook_spec30(JNIEnv *env, jclass clazz, jint uid, jint gid, jintArray gids,
                 jint runtimeFlags, jobjectArray rlimits, jint mountExternal,
                 jstring seInfo, jstring niceName, jboolean isChildZygote,
                 jstring instructionSet, jstring appDataDir, jboolean isTopApp,
                 jobjectArray pkgDataInfoList, jobjectArray allowlistedDataInfoList,
                 jboolean bindMountAppDataDirs, jboolean bindMountAppStorageDirs) {
    g_allow_unload = false;
    AppSpecializeArgs args{
        uid, gid, gids, runtimeFlags, rlimits, mountExternal,
        seInfo, niceName, instructionSet, appDataDir,
        nullptr, &isChildZygote, &isTopApp,
        &pkgDataInfoList, &allowlistedDataInfoList,
        &bindMountAppDataDirs, &bindMountAppStorageDirs,
    };
    if (g_module && g_module->preAppSpecialize) {
        g_module->preAppSpecialize(g_module->impl, &args);
    }
    g_orig_spec30(env, clazz, uid, gid, gids, runtimeFlags, rlimits,
                  mountExternal, seInfo, niceName, isChildZygote,
                  instructionSet, appDataDir, isTopApp, pkgDataInfoList,
                  allowlistedDataInfoList, bindMountAppDataDirs, bindMountAppStorageDirs);
    if (g_module && g_module->postAppSpecialize) {
        g_module->postAppSpecialize(g_module->impl, &args);
    }
    if (g_allow_unload) g_module = nullptr;
}

void hook_spec36(JNIEnv *env, jclass clazz, jint uid, jint gid, jintArray gids,
                 jint runtimeFlags, jobjectArray rlimits, jint mountExternal,
                 jstring seInfo, jstring niceName, jboolean isChildZygote,
                 jstring instructionSet, jstring appDataDir, jboolean isTopApp,
                 jobjectArray pkgDataInfoList, jobjectArray allowlistedDataInfoList,
                 jboolean bindMountAppDataDirs, jboolean bindMountAppStorageDirs,
                 jboolean extraBool2) {
    g_allow_unload = false;
    AppSpecializeArgs args{
        uid, gid, gids, runtimeFlags, rlimits, mountExternal,
        seInfo, niceName, instructionSet, appDataDir,
        nullptr, &isChildZygote, &isTopApp,
        &pkgDataInfoList, &allowlistedDataInfoList,
        &bindMountAppDataDirs, &bindMountAppStorageDirs,
    };
    if (g_module && g_module->preAppSpecialize) {
        g_module->preAppSpecialize(g_module->impl, &args);
    }
    g_orig_spec36(env, clazz, uid, gid, gids, runtimeFlags, rlimits,
                  mountExternal, seInfo, niceName, isChildZygote,
                  instructionSet, appDataDir, isTopApp, pkgDataInfoList,
                  allowlistedDataInfoList, bindMountAppDataDirs,
                  bindMountAppStorageDirs, extraBool2);
    if (g_module && g_module->postAppSpecialize) {
        g_module->postAppSpecialize(g_module->impl, &args);
    }
    if (g_allow_unload) g_module = nullptr;
}

jint hook_fork_server(JNIEnv *env, jclass clazz, jint uid, jint gid, jintArray gids,
                      jint runtimeFlags, jobjectArray rlimits,
                      jlong permittedCapabilities, jlong effectiveCapabilities) {
    g_allow_unload = false;
    ServerSpecializeArgs args{
        uid, gid, gids, runtimeFlags, permittedCapabilities, effectiveCapabilities,
    };
    if (g_module && g_module->preServerSpecialize) {
        g_module->preServerSpecialize(g_module->impl, &args);
    }
    jint pid = g_orig_fork_server(env, clazz, uid, gid, gids, runtimeFlags, rlimits,
                                  permittedCapabilities, effectiveCapabilities);
    if (pid == 0) {
        if (g_module && g_module->postServerSpecialize) {
            g_module->postServerSpecialize(g_module->impl, &args);
        }
        if (g_allow_unload) g_module = nullptr;
    }
    return pid;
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
    if (has_zygote_method(methods, numMethods) && ensure_vector_loaded(env)) {
        auto *patched = static_cast<JNINativeMethod *>(
            calloc(static_cast<size_t>(numMethods), sizeof(JNINativeMethod)));
        if (patched) {
            memcpy(patched, methods, static_cast<size_t>(numMethods) * sizeof(JNINativeMethod));
            for (jint i = 0; i < numMethods; ++i) {
                const char *nm = patched[i].name;
                const char *sig = patched[i].signature;
                if (!nm || !sig || !patched[i].fnPtr) continue;
                if (strcmp(nm, "nativeForkAndSpecialize") == 0) {
                    if (strstr(sig, "ZZ[Ljava/lang/String;[Ljava/lang/String;ZZZ)I")) {
                        g_orig_fork36 = reinterpret_cast<ForkSpec36Fn>(patched[i].fnPtr);
                        patched[i].fnPtr = reinterpret_cast<void *>(&hook_fork36);
                        LOGI("hooked nativeForkAndSpecialize (API 36+)");
                    } else if (strstr(sig, "Z[Ljava/lang/String;[Ljava/lang/String;ZZ)I")) {
                        g_orig_fork30 = reinterpret_cast<ForkSpec30Fn>(patched[i].fnPtr);
                        patched[i].fnPtr = reinterpret_cast<void *>(&hook_fork30);
                        LOGI("hooked nativeForkAndSpecialize (API 30-35)");
                    } else {
                        g_orig_fork29 = reinterpret_cast<ForkSpec29Fn>(patched[i].fnPtr);
                        patched[i].fnPtr = reinterpret_cast<void *>(&hook_fork29);
                        LOGI("hooked nativeForkAndSpecialize (API 29)");
                    }
                } else if (strcmp(nm, "nativeSpecializeAppProcess") == 0) {
                    if (strstr(sig, "Z[Ljava/lang/String;[Ljava/lang/String;ZZZ)V")) {
                        g_orig_spec36 = reinterpret_cast<SpecApp36Fn>(patched[i].fnPtr);
                        patched[i].fnPtr = reinterpret_cast<void *>(&hook_spec36);
                        LOGI("hooked nativeSpecializeAppProcess (API 36+)");
                    } else if (strstr(sig, "Z[Ljava/lang/String;[Ljava/lang/String;ZZ)V")) {
                        g_orig_spec30 = reinterpret_cast<SpecApp30Fn>(patched[i].fnPtr);
                        patched[i].fnPtr = reinterpret_cast<void *>(&hook_spec30);
                        LOGI("hooked nativeSpecializeAppProcess (API 30-35)");
                    } else {
                        g_orig_spec29 = reinterpret_cast<SpecApp29Fn>(patched[i].fnPtr);
                        patched[i].fnPtr = reinterpret_cast<void *>(&hook_spec29);
                        LOGI("hooked nativeSpecializeAppProcess (API 29)");
                    }
                } else if (strcmp(nm, "nativeForkSystemServer") == 0) {
                    g_orig_fork_server = reinterpret_cast<ForkServerFn>(patched[i].fnPtr);
                    patched[i].fnPtr = reinterpret_cast<void *>(&hook_fork_server);
                    LOGI("hooked nativeForkSystemServer");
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

__attribute__((constructor)) void vos_zygisk_init() {
    if (!is_zygote_process()) return;
    LOGI("vos_zygisk_init entered in zygote");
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
