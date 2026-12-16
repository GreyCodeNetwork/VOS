#pragma once

#include <android/binder_ibinder.h>
#include <android/binder_parcel.h>
#include <android/binder_status.h>

#include <cstdint>
#include <cstdlib>
#include <dlfcn.h>
#include <functional>
#include <string>

namespace nestbox::aidl {

inline void* binder_ndk_handle() {
    static void* h = dlopen("libbinder_ndk.so", RTLD_NOW | RTLD_GLOBAL);
    return h;
}

inline binder_status_t add_service(AIBinder* binder, const char* instance) {
    using Fn = binder_status_t (*)(AIBinder*, const char*);
    static auto fn = reinterpret_cast<Fn>(dlsym(binder_ndk_handle(), "AServiceManager_addService"));
    return fn ? fn(binder, instance) : STATUS_UNKNOWN_ERROR;
}

inline void start_thread_pool(uint32_t max_threads = 4) {
    using SetFn = void (*)(uint32_t);
    using StartFn = void (*)(void);
    auto set_fn = reinterpret_cast<SetFn>(dlsym(binder_ndk_handle(), "ABinderProcess_setThreadPoolMaxThreadCount"));
    auto start_fn = reinterpret_cast<StartFn>(dlsym(binder_ndk_handle(), "ABinderProcess_startThreadPool"));
    if (set_fn) set_fn(max_threads);
    if (start_fn) start_fn();
}

inline void join_thread_pool() {
    using JoinFn = void (*)(void);
    auto join_fn = reinterpret_cast<JoinFn>(dlsym(binder_ndk_handle(), "ABinderProcess_joinThreadPool"));
    if (join_fn) join_fn();
}

/** Writes an EX_NONE (0) AIDL exception status header to `out`. */
inline binder_status_t write_ok(AParcel* out) {
    return AParcel_writeInt32(out, 0);
}

/** Writes an EX_UNSUPPORTED_OPERATION (-7) AIDL exception status header. */
inline binder_status_t write_unsupported(AParcel* out) {
    binder_status_t st = AParcel_writeInt32(out, -7);
    if (st != STATUS_OK) return st;
    return AParcel_writeString(out, "unsupported", 11);
}

/** Writes a size-prefixed stable AIDL Parcelable using `fn(AParcel*)`. */
template <typename Fn>
inline binder_status_t write_parcelable(AParcel* p, Fn&& fn) {
    const int32_t start = AParcel_getDataPosition(p);
    binder_status_t st = AParcel_writeInt32(p, 0);
    if (st != STATUS_OK) return st;
    st = fn(p);
    if (st != STATUS_OK) return st;
    const int32_t end = AParcel_getDataPosition(p);
    st = AParcel_setDataPosition(p, start);
    if (st != STATUS_OK) return st;
    st = AParcel_writeInt32(p, end - start);
    if (st != STATUS_OK) return st;
    return AParcel_setDataPosition(p, end);
}

/** Reads an AIDL string into std::string cleanly. */
inline bool read_string(const AParcel* in, std::string& out) {
    out.clear();
    auto alloc = +[](void* stringData, int32_t len, char** buf) -> bool {
        if (len < 0) {
            *buf = nullptr;
            return true;
        }
        auto* s = static_cast<std::string*>(stringData);
        if (len == 0) {
            s->clear();
            static char empty = '\0';
            *buf = &empty;
            return true;
        }
        s->resize(static_cast<size_t>(len));
        *buf = &(*s)[0];
        return true;
    };
    binder_status_t st = AParcel_readString(in, &out, alloc);
    if (st != STATUS_OK) return false;
    while (!out.empty() && out.back() == '\0') out.pop_back();
    return true;
}

inline binder_status_t write_str(AParcel* out, const std::string& s) {
    return AParcel_writeString(out, s.c_str(), static_cast<int32_t>(s.size()));
}

/** Handles common AIDL version (16777215) & hash (16777214) meta-transactions. */
inline bool handle_meta_tx(transaction_code_t code, AParcel* out, int32_t version, const char* hash,
                           binder_status_t& out_st) {
    if (code == FIRST_CALL_TRANSACTION + 16777214) { // 16777215: getInterfaceVersion
        out_st = write_ok(out);
        if (out_st == STATUS_OK) out_st = AParcel_writeInt32(out, version);
        return true;
    }
    if (code == FIRST_CALL_TRANSACTION + 16777213) { // 16777214: getInterfaceHash
        out_st = write_ok(out);
        if (out_st == STATUS_OK) out_st = write_str(out, hash);
        return true;
    }
    return false;
}

} // namespace nestbox::aidl
