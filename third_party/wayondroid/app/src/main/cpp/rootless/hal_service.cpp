// vine_hal_service IFACE...: serves passthrough HIDL implementations
// as their own (vendor) process, e.g.
//   vine_hal_service android.hardware.audio@4.0::IDevicesFactory \
//                    android.hardware.audio.effect@4.0::IEffectsFactory
// Stands in for a ROM's 32-bit-only HAL services on hosts without
// AArch32: the 64-bit implementations are in the image, only their
// service executables are not. Runs inside the guest and dlopen()s the
// guest's libhidlbase, whose libc++ namespace is std::__1 (the NDK's is
// std::__ndk1). The string layout is the same in both, so the NDK's
// strings are passed straight to the platform's functions, which only
// read them.
#include <cstddef>
#include <cerrno>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <ctime>
#include <dlfcn.h>
#include <signal.h>
#include <string>

namespace {

using RegisterFn = int (*)(const std::string&, const std::string&, const std::string&);
using ConfigureFn = void (*)(size_t, bool);
using JoinFn = void (*)();

// android::hardware::registerPassthroughServiceImplementation(const std::string&, const std::string&, const std::string&)
const char* const kRegister =
    "_ZN7android8hardware40registerPassthroughServiceImplementationERKNSt3__112basic_stringIcNS1_11char_traitsIcEENS1_"
    "9allocatorIcEEEES9_S9_";
// android::hardware::configureRpcThreadpool(size_t, bool)
const char* const kConfigure = "_ZN7android8hardware22configureRpcThreadpoolEmb";
// android::hardware::joinRpcThreadpool()
const char* const kJoin = "_ZN7android8hardware17joinRpcThreadpoolEv";

// Android 10 has no registerPassthroughServiceImplementation(): "android.hardware.audio@4.0::IDevicesFactory" from its -impl library
int nb_q_register(const std::string& iface) {
    const size_t at = iface.find('@'), sep = iface.find("::"), dot = iface.find('.', at);
    if (at == std::string::npos || sep == std::string::npos || dot == std::string::npos || dot > sep) return -1;
    const std::string package = iface.substr(0, sep), name = iface.substr(sep + 2);
    void* impl = dlopen(("/vendor/lib64/hw/" + package + "-impl.so").c_str(), RTLD_NOW);
    void* lib = impl ? dlopen((package + ".so").c_str(), RTLD_NOW) : nullptr;
    if (!lib) return -1;
    std::string sym = "_ZN7android";
    for (size_t from = 8; from < at;) {
        size_t end = iface.find('.', from);
        if (end == std::string::npos || end > at) end = at;
        sym += std::to_string(end - from) + iface.substr(from, end - from);
        from = end + 1;
    }
    const std::string version = "V" + iface.substr(at + 1, dot - at - 1) + "_" + iface.substr(dot + 1, sep - dot - 1);
    sym += std::to_string(version.size()) + version + std::to_string(name.size()) + name + "17registerAsServiceERKNSt3__1";
    const char base = sym.find("6effect") == std::string::npos ? '4' : '5';
    sym += "12basic_stringIcNS";
    sym += base;
    sym += "_11char_traitsIcEENS";
    sym += base;
    sym += "_9allocatorIcEEEE";
    using Fetch = void* (*)(const char*);
    using Register = int (*)(void*, const std::string&);
    const auto fetch = reinterpret_cast<Fetch>(dlsym(impl, ("HIDL_FETCH_" + name).c_str()));
    const auto add = reinterpret_cast<Register>(dlsym(lib, sym.c_str()));
    void* service = fetch && add ? fetch("default") : nullptr;
    return service ? add(service, "default") : -1;
}

} // namespace

extern "C" __attribute__((visibility("default"), used)) int snd_pcm_htimestamp(void* pcm, unsigned long* avail, timespec* at) {
    using Fn = int (*)(void*, unsigned long*, timespec*);
    static const Fn real = [] {
        void* lib = dlopen("libasound.so", RTLD_NOW);
        return lib ? reinterpret_cast<Fn>(dlsym(lib, "snd_pcm_htimestamp")) : nullptr;
    }();
    if (!real) return -ENOSYS;
    const int result = real(pcm, avail, at);
    timespec boot{}, date{};
    clock_gettime(CLOCK_MONOTONIC, &boot);
    clock_gettime(CLOCK_REALTIME, &date);
    const auto ns = [](const timespec& t) { return static_cast<int64_t>(t.tv_sec) * 1000000000LL + t.tv_nsec; };
    if (result == 0 && at && llabs(ns(*at) - ns(date)) < llabs(ns(*at) - ns(boot))) {
        const int64_t t = ns(boot) - (ns(date) - ns(*at));
        at->tv_sec = static_cast<time_t>(t / 1000000000LL);
        at->tv_nsec = static_cast<long>(t % 1000000000LL);
    }
    return result;
}

int main(int argc, char** argv) {
    if (argc < 2) {
        fprintf(stderr, "usage: vine_hal_service IFACE...\n");
        return 2;
    }
    signal(SIGPIPE, SIG_IGN);
    void* hidl = dlopen("libhidlbase.so", RTLD_NOW);
    auto reg = hidl ? reinterpret_cast<RegisterFn>(dlsym(hidl, kRegister)) : nullptr;
    auto configure = hidl ? reinterpret_cast<ConfigureFn>(dlsym(hidl, kConfigure)) : nullptr;
    auto join = hidl ? reinterpret_cast<JoinFn>(dlsym(hidl, kJoin)) : nullptr;
    if (!configure || !join) {
        fprintf(stderr, "vine_hal_service: libhidlbase: %s\n", dlerror());
        return 1;
    }
    configure(16, true);
    int registered = 0;
    for (int i = 1; i < argc; ++i) {
        const std::string iface = argv[i];
        if ((reg ? reg(iface, iface, "default") : nb_q_register(iface)) == 0) {
            ++registered;
        } else {
            fprintf(stderr, "vine_hal_service: cannot register %s: %s\n", argv[i], dlerror());
        }
    }
    if (registered == 0) return 1;
    join();
    return 1;
}
