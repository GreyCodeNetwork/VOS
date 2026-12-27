#include "rootless_prep.h"
#include "ext4_extract.h"
#include "../utils/vine_utils.h"
#include "bpf.h"

#include <cctype>
#include <cerrno>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <dirent.h>
#include <fcntl.h>
#include <vector>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

namespace vine::rootless {

namespace {

const char* const kStampVersion = "vine-rootfs 1";
// The guest's only ABI on a host without 32-bit support
#if defined(__x86_64__)
const char* const kAbi64 = "x86_64";
#else
const char* const kAbi64 = "arm64-v8a";
#endif

bool fail(std::string* error, const std::string& what) {
    if (error) *error = what;
    return false;
}

bool fail_errno(std::string* error, const std::string& what) {
    return fail(error, what + ": " + strerror(errno));
}

// What the stamp records about the images a rootfs came from
std::string image_stamp(const Layout& l) {
    std::string s = std::string(kStampVersion) + "\n";
    for (const char* name : {"system.img", "vendor.img"}) {
        struct stat st{};
        if (stat((l.instance + "/" + name).c_str(), &st) != 0) continue;
        s += std::string(name) + " " + std::to_string((long long)st.st_size) + " " + std::to_string((long long)st.st_mtime) + "\n";
    }
    return s;
}

bool remove_if_exists(const std::string& path, std::string* error) {
    struct stat st{};
    if (lstat(path.c_str(), &st) != 0) return true;
    return remove_recursive(path) || fail(error, "could not remove " + path);
}

bool write_mode(const std::string& path, const std::string& text, mode_t mode, std::string* error) {
    if (!write_file_atomic(path, text, mode)) return fail(error, "could not write " + path);
    // init skips group/world-writable rc files whatever the umask did
    return chmod(path.c_str(), mode) == 0 || fail_errno(error, "chmod " + path);
}

bool copy_mode(const std::string& src, const std::string& dst, mode_t mode, std::string* error) {
    const std::string tmp = dst + ".tmp";
    if (!copy_file_sparse(src, tmp)) return fail(error, "could not copy " + src);
    if (chmod(tmp.c_str(), mode) != 0 || rename(tmp.c_str(), dst.c_str()) != 0) {
        unlink(tmp.c_str());
        return fail_errno(error, "install " + dst);
    }
    return true;
}

bool symlink_over(const std::string& target, const std::string& path, std::string* error) {
    unlink(path.c_str());
    return symlink(target.c_str(), path.c_str()) == 0 || fail_errno(error, "symlink " + path);
}

bool mkdirs_or_fail(const std::string& path, std::string* error) {
    return mkdirs(path) || fail(error, "could not create " + path);
}

// `rc` with `option` added to `service`'s definition (after its
// backslash-continued first line); unchanged if it has no such service
std::string with_service_option(const std::string& rc, const std::string& service, const std::string& option) {
    const std::string head = "service " + service + " ";
    size_t at = rc.compare(0, head.size(), head) == 0 ? 0 : rc.find("\n" + head);
    if (at == std::string::npos) return rc;
    if (at) ++at;
    size_t end = rc.find('\n', at);
    while (end != std::string::npos && end > 0 && rc[end - 1] == '\\') end = rc.find('\n', end + 1);
    if (end == std::string::npos) return rc + "\n    " + option + "\n";
    return rc.substr(0, end + 1) + "    " + option + "\n" + rc.substr(end + 1);
}

// The rc that adapts init's services to an app sandbox
std::string rootless_rc(bool own_audio_hal, bool gpu, int ram_mb) {
    std::string rc =
        // lmkd needs PSI or memcg, both closed to apps: vine_lmkd kills
        // by system_server's priorities, within the instance's RAM
        "service lmkd /system/bin/vine_lmkd" + (ram_mb > 0 ? " --budget-mb " + std::to_string(ram_mb) : std::string()) + "\n"
        "    class core\n"
        "    user lmkd\n"
        "    group lmkd system readproc\n"
        "    capabilities DAC_OVERRIDE KILL IPC_LOCK SYS_NICE SYS_RESOURCE\n"
        "    socket lmkd seqpacket+passcred 0660 system system\n"
        "    task_profiles ServiceCapacityLow\n"
        "    override\n"
        "\n"
        // No keychords: init would open the input FIFOs and block until
        // the hwcomposer writes one
        "service bugreport /system/bin/dumpstate -d -p -z\n"
        "    oneshot\n"
        "    disabled\n"
        "    override\n"
        "\n"
        // Waydroid's statsd can't find libstatssocket (APEX library
        // namespaces) and would restart every few seconds (init.rc
        // starts it by name, so `disabled` alone is not enough)
        "service statsd /apex/com.android.os.statsd/bin/statsd\n"
        "    class main\n"
        "    disabled\n"
        "    oneshot\n"
        "    override\n"
        "\n"
        // llvmpipe rasterizes in the drawing thread: with its own
        // rasterizer threads, now and then one runs a shader whose JIT
        // code was already released (SEGV_ACCERR in llvmpipe-N), which
        // takes SurfaceFlinger or an app down
        "on early-init\n"
        "    export LP_NUM_THREADS 0\n"
        // The audio HAL's libpulse takes PULSE_RUNTIME_PATH only when it
        // is its own and 0700, or it never connects to vine_pulse
        "    chown audioserver audio /run/user/1000/pulse\n"
        "    chmod 0700 /run/user/1000/pulse\n";
    if (gpu) {
        // gfxstream-vk talks to vine_kumquat over kumquat's socket
        rc += "    export VIRTGPU_KUMQUAT 1\n"
              "    export VIRTGPU_KUMQUAT_GPU_SOCKET /run/user/1000/kumquat-gpu-0\n";
    }
    rc += "\n"
        // Emulated storage without FUSE (libvine_vold_shim fakes vold's
        // FUSE mount): /data/media where FUSE and its pass-through would
        // be, before zygote forks apps that bind /mnt/user/0 onto /storage
        "on post-fs-data\n"
        "    mkdir /mnt/user/0 0710 shell everybody\n"
        "    mkdir /mnt/user/0/emulated 0700 root root\n"
        "    mkdir /mnt/pass_through/0 0710 root media_rw\n"
        "    mkdir /mnt/pass_through/0/emulated 0710 root media_rw\n"
        "    mount none /data/media /mnt/user/0/emulated bind rec\n"
        "    mount none /data/media /mnt/pass_through/0/emulated bind rec\n"
        "    mount none /mnt/user/0 /storage bind rec\n"
        "\n"
        // Without FUSE nothing tells MediaProvider what apps write
        "service vine_mediascan /system/bin/vine_mediascan /data/media/0 /storage/emulated/0\n"
        "    user root\n"
        "    group media_rw\n"
        "    disabled\n"
        "\n"
        // The engine's boot signal, in its /run/user/1000
        "on property:sys.boot_completed=1\n"
        "    write /run/user/1000/boot_completed 1\n"
        "    start vine_mediascan\n";
    if (own_audio_hal) {
        // The image's audio HAL service is 32-bit only; its 64-bit
        // implementations are served by our passthrough service
        rc += "\n"
              "service vendor.audio-hal /vendor/bin/hw/vine_hal_service "
              "android.hardware.audio@4.0::IDevicesFactory android.hardware.audio.effect@4.0::IEffectsFactory\n"
              "    class hal\n"
              "    user audioserver\n"
              "    group audio camera drmrpc inet media mediadrm net_bt net_bt_admin net_bw_acct wakelock context_hub\n"
              "    capabilities BLOCK_SUSPEND SYS_NICE\n"
              "    onrestart restart audioserver\n"
              "    override\n";
    }
    return rc;
}

// Software rendering: Mesa's LLVM takes the processor's name from /proc/cpuinfo and assumes everything
// that model can do. Phone makers switch parts of it off (SVE on some Cortex-A720), and the first shader
// is then an illegal instruction. The library no longer finds the file and compiles for any arm64
// processor; apps still read the real one. From NestBox 0.8.9.
bool nb_llvm_cpu(const std::string& R, std::string* error) {
    const std::string dir = R + "/vendor/lib64";
    DIR* d = opendir(dir.c_str());
    if (!d) return true;
    std::vector<std::string> names;
    while (const dirent* e = readdir(d)) names.emplace_back(e->d_name);
    closedir(d);
    for (const std::string& n : names) {
        if (n.rfind("libLLVM", 0) != 0) continue;
        const std::string lib = dir + "/" + n, done = dir + "/." + n + ".nb";
        // The mark holds the changed library's time: one unpacked anew has another
        struct stat a{};
        if (stat(lib.c_str(), &a) != 0 || !S_ISREG(a.st_mode)) continue;
        if (read_file(done).value_or("") == std::to_string(a.st_mtime)) continue;
        const int fd = open(lib.c_str(), O_RDWR | O_CLOEXEC | O_NOFOLLOW);
        if (fd < 0) return fail_errno(error, "open " + lib);
        void* p = mmap(nullptr, (size_t)a.st_size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
        close(fd);
        if (p == MAP_FAILED) return fail_errno(error, "mmap " + lib);
        static const char kFile[] = "/proc/cpuinfo"; // with its end
        char* at = (char*)memmem(p, (size_t)a.st_size, kFile, sizeof kFile);
        if (at) at[sizeof kFile - 2] = '-';
        munmap(p, (size_t)a.st_size);
        if (stat(lib.c_str(), &a) != 0 || !write_file(done, std::to_string(a.st_mtime))) return fail_errno(error, "mark " + done);
    }
    return true;
}

// What Waydroid's host writes with no GPU device: software GLES (ANGLE on
// lavapipe) over memfd-backed gralloc buffers. With the GPU, ANGLE runs
// on gfxstream-vk and gralloc hands out host ColorBuffers. gralloc "vine"
// (not "default") makes the hwcomposer pass buffers on by handle over
// android_wlegl, so frames stay on the GPU. zygote must not preload the
// driver, or its kumquat socket leaks into every fork and zygote's fd
// check aborts.
// `angle` is false on Android 10 without a GPU, whose vendor image has SwiftShader for GLES
std::string waydroid_prop(int dpi, bool gpu, bool angle) {
    return std::string(gpu ? "ro.hardware.gralloc=vine\n" : "ro.hardware.gralloc=default\n") +
           (angle ? "ro.hardware.egl=angle\n" : "ro.hardware.egl=swiftshader\ndebug.hwui.renderer=skiagl\n") +
           (gpu ? "ro.hardware.vulkan=gfxstream\nro.vendor.vine.gpu=1\nro.zygote.disable_gl_preload=true\n" : "ro.hardware.vulkan=lvp\n") +
           "sys.use_memfd=true\n"
           // Codec2 takes linear buffers from DMA-BUF heaps, which apps
           // can't open: gralloc blobs instead (ION | BUFFERQUEUE | BLOB)
           "debug.stagefright.c2-poolmask=851968\n"
           // The phone's own volume sets the loudness; a guest volume
           // below max only attenuates twice
           "ro.config.media_vol_default=15\n"
           // The hwcomposer releases a frame as soon as the next one is
           // set, but the host still shows it until that one lands:
           // with SurfaceFlinger's 2 framebuffers the guest draws into the
           // frame on screen (tearing). 4 give it 2 frames to land.
           "ro.surface_flinger.max_frame_buffer_acquired_buffers=4\n"
           // Give SurfaceFlinger 9.1ms instead of 5.1ms within an 11.1ms 90Hz vsync window.
           "ro.surface_flinger.vsync_sf_event_phase_offset_ns=2000000\n"
           + (angle ? "ro.opengles.version=196610\n" : "ro.opengles.version=196608\n") +
           "ro.sf.lcd_density=" + std::to_string(dpi) + "\n"
           "waydroid.background_start=false\n"
           "waydroid.stub_sensors_hal=1\n";
}

// True for a 32-bit ELF file
// java.io.DataOutputStream's writeUTF / writeInt
void put_utf(std::string& out, const std::string& s) {
    out += char(s.size() >> 8);
    out += char(s.size() & 0xff);
    out += s;
}

void put_int(std::string& out, uint32_t v) {
    for (int shift = 24; shift >= 0; shift -= 8) out += char((v >> shift) & 0xff);
}

} // namespace

// The fake eth0's static configuration, in IpConfigStore's format:
// EthernetTracker brings eth0 up with it, no DHCP needed.
std::string ethernet_ipconfig() {
    std::string out;
    put_int(out, 3);
    put_utf(out, "ipAssignment");
    put_utf(out, "STATIC");
    put_utf(out, "linkAddress");
    put_utf(out, "10.0.2.15");
    put_int(out, 24);
    put_utf(out, "gateway");
    put_int(out, 0); // default route
    put_int(out, 1);
    put_utf(out, "10.0.2.2");
    for (const char* dns : {"8.8.8.8", "1.1.1.1"}) {
        put_utf(out, "dns");
        put_utf(out, dns);
    }
    put_utf(out, "proxySettings");
    put_utf(out, "NONE");
    put_utf(out, "id");
    put_utf(out, "eth0");
    put_utf(out, "eos");
    return out;
}

namespace {

bool is_elf32(const std::string& path) {
    const auto head = read_file_prefix(path, 5);
    return head && head->size() == 5 && head->compare(0, 4, "\x7f" "ELF") == 0 && (*head)[4] == 1;
}

// The HAL a vendor service binary serves, from its name:
// android.hardware.media.omx@1.0-service -> android.hardware.media.omx
std::string hal_of_binary(const std::string& path) {
    std::string base = path.substr(path.rfind('/') + 1);
    const size_t at = base.find('@');
    if (at != std::string::npos) return base.substr(0, at);
    const size_t svc = base.find("-service");
    return svc == std::string::npos ? base : base.substr(0, svc);
}

// The manifest without the <hal> entries named `hal`
std::string drop_manifest_hal(const std::string& xml, const std::string& hal) {
    std::string out;
    size_t pos = 0;
    for (;;) {
        const size_t start = xml.find("<hal", pos);
        if (start == std::string::npos) break;
        const size_t end = xml.find("</hal>", start);
        if (end == std::string::npos) break;
        const size_t stop = end + 6;
        const std::string block = xml.substr(start, stop - start);
        const bool drop = block.find("<name>" + hal + "</name>") != std::string::npos;
        size_t line_start = start;
        while (line_start > pos && (xml[line_start - 1] == ' ' || xml[line_start - 1] == '\t')) --line_start;
        out += xml.substr(pos, (drop ? line_start : stop) - pos);
        pos = stop;
        if (drop && pos < xml.size() && xml[pos] == '\n') ++pos;
    }
    return out + xml.substr(pos);
}

bool drop_vendor_hals(const std::string& R, const std::vector<std::string>& hals, std::string* error);

// Services the host can't run (32-bit only binaries, e.g. mediaserver and
// the omx HAL): their rc files go, and for vendor HALs their VINTF entries
// too, so nothing waits for them (system_server waits forever for a
// declared IOmxStore) and init does not restart them over and over.
// `keep` is served by our own service instead.
bool drop_32bit_services(const std::string& R, const std::string& keep, std::string* error) {
    std::vector<std::string> hals;
    for (const char* dir : {"/system/etc/init", "/vendor/etc/init"}) {
    const bool vendor = dir[1] == 'v';
    const std::string init_dir = R + dir;
    if (DIR* d = opendir(init_dir.c_str())) {
        std::vector<std::string> rcs;
        while (dirent* e = readdir(d)) {
            const std::string n = e->d_name;
            if (n.size() > 3 && n.compare(n.size() - 3, 3, ".rc") == 0) rcs.push_back(n);
        }
        closedir(d);
        for (const auto& n : rcs) {
            const std::string rc = init_dir + "/" + n;
            bool any = false, all32 = true;
            std::vector<std::string> rc_hals;
            for (const auto& line : split_lines(read_file(rc).value_or(""))) {
                char name[128], bin[256];
                if (sscanf(line.c_str(), " service %127s %255s", name, bin) != 2) continue;
                any = true;
                if (!is_elf32(R + bin)) {
                    all32 = false;
                    continue;
                }
                const std::string hal = hal_of_binary(bin);
                if (hal == keep) all32 = false;
                else rc_hals.push_back(hal);
            }
            if (!any || !all32) continue;
            if (unlink(rc.c_str()) != 0) return fail_errno(error, "remove " + rc);
            if (vendor) hals.insert(hals.end(), rc_hals.begin(), rc_hals.end());
        }
    }
    }
    return drop_vendor_hals(R, hals, error);
}

// Removes HALs from the vendor VINTF manifests
bool drop_vendor_hals(const std::string& R, const std::vector<std::string>& hals, std::string* error) {
    if (hals.empty()) return true;
    const std::string vintf = R + "/vendor/etc/vintf";
    std::vector<std::string> manifests = {vintf + "/manifest.xml"};
    if (DIR* d = opendir((vintf + "/manifest").c_str())) {
        while (dirent* e = readdir(d))
            if (e->d_name[0] != '.') manifests.push_back(vintf + "/manifest/" + e->d_name);
        closedir(d);
    }
    for (const auto& m : manifests) {
        const auto xml = read_file(m);
        if (!xml) continue;
        std::string edited = *xml;
        for (const auto& hal : hals) edited = drop_manifest_hal(edited, hal);
        if (edited != *xml && !write_mode(m, edited, 0644, error)) return false;
    }
    return true;
}

// 64-bit-only zygote: the 64_32 one without its 32-bit secondary
std::string zygote64_rc(const std::string& zygote64_32) {
    const size_t at = zygote64_32.find("\nservice zygote_secondary");
    return at == std::string::npos ? zygote64_32 : zygote64_32.substr(0, at + 1);
}

} // namespace

Layout layout_for(const std::string& instance_path) {
    Layout l;
    l.instance = instance_path;
    l.work = instance_path + "/rootless";
    l.rootfs = l.work + "/rootfs";
    l.store = l.work + "/tawcroot";
    l.binderfs = l.work + "/binderfs";
    l.data = l.work + "/data";
    l.run = l.work + "/run";
    l.input = l.work + "/input";
    l.logs = l.work + "/logs";
    l.vinefb = instance_path + "/shared/vinefb";
    return l;
}

std::string props_64bit_only(const std::string& build_prop) {
    std::string out;
    size_t pos = 0;
    while (pos < build_prop.size()) {
        size_t nl = build_prop.find('\n', pos);
        const bool has_nl = nl != std::string::npos;
        std::string line = build_prop.substr(pos, has_nl ? nl - pos : std::string::npos);
        pos = has_nl ? nl + 1 : build_prop.size();
        const size_t eq = line.find('=');
        const std::string key = eq == std::string::npos ? "" : line.substr(0, eq);
        // ro.<partition>.product.cpu.abilist[32], partition in [a-z]*
        size_t p = 3;
        while (key.rfind("ro.", 0) == 0 && p < key.size() && key[p] >= 'a' && key[p] <= 'z') ++p;
        const std::string rest = key.rfind("ro.", 0) == 0 ? key.substr(p) : "";
        if (rest == ".product.cpu.abilist") line = key + "=" + kAbi64;
        else if (rest == ".product.cpu.abilist32") line = key + "=";
        else if (key == "ro.zygote") line = "ro.zygote=zygote64";
        out += line;
        if (has_nl) out += "\n";
    }
    return out;
}

std::vector<std::pair<std::string, std::string>> parse_environ_rc(const std::string& text) {
    std::vector<std::pair<std::string, std::string>> env;
    for (const auto& raw : split_lines(text)) {
        size_t a = raw.find_first_not_of(" \t");
        if (a == std::string::npos || raw.compare(a, 7, "export ") != 0) continue;
        a = raw.find_first_not_of(" \t", a + 7);
        if (a == std::string::npos) continue;
        const size_t b = raw.find_first_of(" \t", a);
        if (b == std::string::npos) continue;
        const size_t c = raw.find_first_not_of(" \t", b);
        if (c == std::string::npos) continue;
        const size_t d = raw.find_last_not_of(" \t");
        env.emplace_back(raw.substr(a, b - a), raw.substr(c, d + 1 - c));
    }
    return env;
}

bool extract_rootfs(const Layout& l, std::string* error) {
    // VOS deletes the images after the first complete boot and leaves this mark: keep the unpacked
    // system then, because starting over would erase the machine's data first.
    if (is_regular_file(l.instance + "/vos.unpacked") && is_regular_file(l.rootfs + "/system/bin/init")) return true;
    const std::string stamp_path = l.work + "/rootfs.stamp";
    const std::string stamp = image_stamp(l);
    if (is_directory(l.rootfs) && read_file(stamp_path).value_or("") == stamp) return true;
    if (!is_regular_file(l.instance + "/system.img")) return fail(error, "this instance has no system.img");

    unlink(stamp_path.c_str());
    if (!remove_if_exists(l.rootfs, error) || !remove_if_exists(l.store, error) || !remove_if_exists(l.data, error)) return false;
    if (!mkdirs_or_fail(l.rootfs, error) || !mkdirs_or_fail(l.store, error)) return false;
    const std::string owners = l.store + "/owners";
    char err[512];
    if (vine_ext4_extract((l.instance + "/system.img").c_str(), l.rootfs.c_str(), owners.c_str(), err, sizeof err) != 0) {
        return fail(error, std::string("system.img: ") + err);
    }
    if (is_regular_file(l.instance + "/vendor.img")) {
        if (!mkdirs_or_fail(l.rootfs + "/vendor", error)) return false;
        if (vine_ext4_extract((l.instance + "/vendor.img").c_str(), (l.rootfs + "/vendor").c_str(), owners.c_str(), err, sizeof err) != 0) {
            return fail(error, std::string("vendor.img: ") + err);
        }
    }
    if (!is_regular_file(l.rootfs + "/system/bin/init")) return fail(error, "system.img is not a system-as-root image (no /system/bin/init)");
    return write_file_atomic(stamp_path, stamp) || fail(error, "could not write " + stamp_path);
}


// ---- VOS additions (see scripts/patch_helper.py) ----
namespace {

// vos.files: copies a tree over the rootfs, keeping each file's mode (set-uid included)
bool nb_copy_tree(const std::string& src, const std::string& dst, std::string* error) {
    DIR* d = opendir(src.c_str());
    if (!d) return true;
    bool ok = true;
    while (dirent* e = readdir(d)) {
        const std::string n = e->d_name;
        if (n == "." || n == "..") continue;
        const std::string from = src + "/" + n, to = dst + "/" + n;
        struct stat st{};
        if (lstat(from.c_str(), &st) != 0) continue;
        if (S_ISDIR(st.st_mode)) {
            ok = mkdirs_or_fail(to, error) && nb_copy_tree(from, to, error);
        } else if (S_ISREG(st.st_mode)) {
            struct stat old{};
            if (lstat(to.c_str(), &old) == 0 && !S_ISREG(old.st_mode)) ok = remove_if_exists(to, error);
            ok = ok && copy_mode(from, to, st.st_mode & 07777, error);
        }
        if (!ok) break;
    }
    closedir(d);
    return ok;
}

// vos.remove deleted, vos.prop into a marked block of /system/product/etc/build.prop,
// vos.files copied, the shared folder mount
bool nb_apply_overlay(const Layout& l, std::string* error) {
    const std::string R = l.rootfs;
    if (const auto list = read_file(l.instance + "/vos.remove")) {
        size_t at = 0;
        while (at < list->size()) {
            size_t nl = list->find('\n', at);
            std::string p = list->substr(at, nl == std::string::npos ? std::string::npos : nl - at);
            at = nl == std::string::npos ? list->size() : nl + 1;
            while (!p.empty() && (p.back() == '\r' || p.back() == ' ')) p.pop_back();
            if (p.size() < 2 || p[0] != '/' || p.find("..") != std::string::npos) continue;
            if (!remove_if_exists(R + p, error)) return false;
        }
    }
    const std::string props = read_file(l.instance + "/vos.prop").value_or("");
    const std::string prop = R + "/system/product/etc/build.prop";
    std::string text = read_file(prop).value_or("");
    const size_t b = text.find("\n# vos-begin");
    if (b != std::string::npos) {
        const size_t e = text.find("# vos-end", b);
        text.erase(b, e == std::string::npos ? std::string::npos : e + 10 - b);
    }
    while (!text.empty() && text.back() == '\n') text.pop_back();
    if (!props.empty()) text += "\n# vos-begin\n" + props + "\n# vos-end\n";
    else text += "\n";
    if (!mkdirs_or_fail(R + "/system/product/etc", error) || !write_mode(prop, text, 0644, error)) return false;
    if (!nb_copy_tree(l.instance + "/vos.files", R, error)) return false;
    const std::string init_dir = R + "/system/product/etc/init";
    // left by legacy VOS 0.6-0.7 (Android 10 port)
    if (!remove_if_exists(init_dir + "/vos-storage-q.rc", error)) return false;
    const std::string shared_rc = init_dir + "/vos-shared.rc";
    if (!is_regular_file(l.instance + "/vos.shared")) return remove_if_exists(shared_rc, error);
    return mkdirs_or_fail(R + "/vos_host", error) && mkdirs_or_fail(init_dir, error) &&
           write_mode(shared_rc,
                      "# VOS shared folder: the phone's folder (bound at /vos_host) as /sdcard/Host\n"
                      "on post-fs-data\n"
                      "    mkdir /data/media/0 0770 media_rw media_rw\n"
                      "    mkdir /data/media/0/Host 0770 media_rw media_rw\n"
                      "    mount none /vos_host /data/media/0/Host bind\n",
                      0644, error);
}

// ---- Android 14 and later: modules (APEX) as sealed files ----
// Android 13 images carry them unpacked. Later ones hold .apex files, each with an ext4 image that apexd
// mounts through a loop device, which an app cannot. Here they are unpacked straight into the guest's
// /apex before it starts. tawcroot leaves an /apex with kApexProvided in it alone when init mounts
// tmpfs there, and libvine_apexd_shim lets apexd "mount" what is already in place.
// Zip reading, service and manifest edits: NestBox 0.8.9 (scripts/patch_helper_apex.py, GPL-3.0).

const char* const kApexProvided = ".tawcroot-provided"; // also in tawcroot/src/mounts.c
const char* const kApexShim = "/system/lib64/libvine_apexd_shim.so";

uint32_t nb_le(const unsigned char* p, int n) {
    uint32_t v = 0;
    for (int i = n - 1; i >= 0; --i) v = v << 8 | p[i];
    return v;
}

bool nb_apex_payload(const std::string& apex, uint64_t* off, uint64_t* size, std::string* why) {
    const int fd = open(apex.c_str(), O_RDONLY | O_CLOEXEC);
    if (fd < 0) return fail_errno(why, "open " + apex);
    struct stat st{};
    std::vector<unsigned char> buf;
    bool ok = false;
    *why = apex + ": no apex_payload.img";
    if (fstat(fd, &st) == 0 && st.st_size > 22) {
        const off_t tail = st.st_size < 65557 ? st.st_size : 65557;
        buf.resize((size_t)tail);
        if (pread(fd, buf.data(), buf.size(), st.st_size - tail) == (ssize_t)buf.size()) {
            for (size_t i = buf.size() - 22 + 1; i-- > 0;) {
                if (nb_le(&buf[i], 4) != 0x06054b50) continue;
                const uint32_t cd_size = nb_le(&buf[i + 12], 4), cd_off = nb_le(&buf[i + 16], 4);
                if ((uint64_t)cd_off + cd_size > (uint64_t)st.st_size) break;
                std::vector<unsigned char> cd(cd_size);
                if (pread(fd, cd.data(), cd.size(), cd_off) != (ssize_t)cd.size()) break;
                for (size_t p = 0; p + 46 <= cd.size();) {
                    if (nb_le(&cd[p], 4) != 0x02014b50) break;
                    const uint32_t method = nb_le(&cd[p + 10], 2), usize = nb_le(&cd[p + 24], 4);
                    const uint32_t nl = nb_le(&cd[p + 28], 2), xl = nb_le(&cd[p + 30], 2), cl = nb_le(&cd[p + 32], 2);
                    const uint32_t loc = nb_le(&cd[p + 42], 4);
                    if (p + 46 + nl > cd.size()) break;
                    const std::string name((const char*)&cd[p + 46], nl);
                    if (name == "original_apex") *why = apex + " is a compressed APEX (not supported yet)";
                    if (name == "apex_payload.img") {
                        unsigned char lh[30];
                        if (method != 0) {
                            *why = apex + ": apex_payload.img is compressed";
                        } else if (pread(fd, lh, sizeof lh, loc) == (ssize_t)sizeof lh && nb_le(lh, 4) == 0x04034b50) {
                            *off = (uint64_t)loc + 30 + nb_le(lh + 26, 2) + nb_le(lh + 28, 2);
                            *size = usize;
                            ok = *off + *size <= (uint64_t)st.st_size;
                        }
                        break;
                    }
                    p += 46 + nl + xl + cl;
                }
                break;
            }
        }
    }
    close(fd);
    return ok;
}

// Every sealed module of the image, as guest paths
std::vector<std::string> sealed_apexes(const std::string& R) {
    std::vector<std::string> out;
    for (const char* dir : {"/system/apex", "/system/system_ext/apex", "/system/product/apex", "/vendor/apex"}) {
        DIR* d = opendir((R + dir).c_str());
        if (!d) continue;
        while (dirent* e = readdir(d)) {
            const std::string n = e->d_name, p = std::string(dir) + "/" + n;
            const size_t dot = n.rfind('.');
            struct stat st{};
            if (dot != std::string::npos && (n.substr(dot) == ".apex" || n.substr(dot) == ".capex") &&
                stat((R + p).c_str(), &st) == 0 && S_ISREG(st.st_mode))
                out.push_back(p);
        }
        closedir(d);
    }
    return out;
}

// The module's name: field 1 of apex_manifest.pb
std::string apex_name(const std::string& dir) {
    const std::string pb = read_file(dir + "/apex_manifest.pb").value_or("");
    if (pb.size() < 2 || pb[0] != 0x0a) return {};
    const size_t n = (unsigned char)pb[1];
    if (n == 0 || n > 127 || pb.size() < 2 + n) return {};
    const std::string name = pb.substr(2, n);
    for (char c : name)
        if (!isalnum((unsigned char)c) && c != '.' && c != '_' && c != '-') return {};
    return name[0] == '.' ? std::string() : name;
}

bool unpack_apexes(const Layout& l, const std::vector<std::string>& apexes, std::string* error) {
    const std::string root = l.rootfs + "/apex", mark = root + "/" + kApexProvided;
    if (is_regular_file(mark)) return true;
    if (!remove_if_exists(root, error) || !mkdirs_or_fail(root, error)) return false;
    chmod(root.c_str(), 0755);
    const std::string tmp = root + "/.unpacking";
    for (const std::string& a : apexes) {
        uint64_t off = 0, size = 0;
        std::string why;
        if (!nb_apex_payload(l.rootfs + a, &off, &size, &why)) return fail(error, why);
        if (!remove_if_exists(tmp, error)) return false;
        char err[512];
        if (vine_ext4_extract_at((l.rootfs + a).c_str(), off, size, tmp.c_str(), (l.store + "/owners").c_str(), err, sizeof err) != 0)
            return fail(error, a + ": " + err);
        const std::string name = apex_name(tmp);
        if (name.empty()) return fail(error, a + ": no module name");
        const std::string dest = root + "/" + name;
        if (!remove_if_exists(dest, error)) return false;
        if (rename(tmp.c_str(), dest.c_str()) != 0) return fail_errno(error, "rename " + dest);
    }
    return write_file(mark, "") || fail(error, "could not write " + mark);
}

template <typename Edit>
bool nb_edit_rcs(const std::string& dir, const std::string& suffix, const Edit& edit, std::string* error) {
    std::vector<std::string> names;
    if (DIR* d = opendir(dir.c_str())) {
        while (dirent* e = readdir(d)) {
            const std::string n = e->d_name;
            if (n.size() > suffix.size() && n.compare(n.size() - suffix.size(), suffix.size(), suffix) == 0) names.push_back(n);
        }
        closedir(d);
    }
    for (const auto& n : names) {
        const auto rc = read_file(dir + "/" + n);
        if (!rc) continue;
        const std::string edited = edit(*rc);
        if (edited != *rc && !write_mode(dir + "/" + n, edited, 0644, error)) return false;
    }
    return true;
}

std::string nb_audio_hals(const std::string& R, std::string rc) {
    for (const char* hal : {"android.hardware.audio", "android.hardware.audio.effect"}) {
        const std::string head = std::string(hal) + "@";
        std::string version;
        if (DIR* d = opendir((R + "/vendor/lib64/hw").c_str())) {
            while (dirent* e = readdir(d)) {
                const std::string n = e->d_name;
                const size_t end = n.find("-impl.so");
                if (n.compare(0, head.size(), head) != 0 || end == std::string::npos) continue;
                const std::string v = n.substr(head.size(), end - head.size());
                if (v == "4.0") { version = v; break; }
                if (v > version) version = v;
            }
            closedir(d);
        }
        const size_t at = rc.find(head + "4.0::");
        if (!version.empty() && at != std::string::npos) rc.replace(at + head.size(), 3, version);
    }
    return rc;
}

// The libui of some Android 17 builds skips the graphics mappers before 4.0 when android_get_device_api_level() is
// above 35, and ours is a 2.1. Nothing else in libui asks for the level: bind that import to
// isdigit() instead, which takes any int as well and answers 0 or 1.
bool nb_old_mappers(const std::string& path, std::string* error) {
    static const char kOld[] = "android_get_device_api_level", kNew[] = "isdigit";
    const auto elf = read_file(path);
    if (!elf || elf->size() < 64 || elf->compare(0, 4, "\x7f" "ELF") != 0) return true;
    std::string out = *elf;
    const auto* b = reinterpret_cast<const unsigned char*>(elf->data());
    const bool wide = b[4] == 2;
    const auto num = [&](uint64_t at, int n) -> uint64_t {
        if (at > elf->size() || elf->size() - at < (uint64_t)n) return 0;
        return n == 8 ? (uint64_t)nb_le(b + at, 4) | (uint64_t)nb_le(b + at + 4, 4) << 32 : nb_le(b + at, n);
    };
    struct Section { uint64_t type, off, size, link; };
    const uint64_t table = wide ? num(0x28, 8) : num(0x20, 4), entry = wide ? 64 : 40;
    const uint64_t count = num(wide ? 0x3c : 0x30, 2);
    const auto section = [&](uint64_t i) {
        const uint64_t at = table + i * entry;
        return wide ? Section{num(at + 4, 4), num(at + 24, 8), num(at + 32, 8), num(at + 40, 4)}
                    : Section{num(at + 4, 4), num(at + 16, 4), num(at + 20, 4), num(at + 24, 4)};
    };
    Section symbols{}, versions{};
    for (uint64_t i = 0; i < count; ++i) {
        const Section s = section(i);
        if (s.type == 11) symbols = s;           // SHT_DYNSYM
        if (s.type == 0x6fffffff) versions = s;  // SHT_GNU_versym
    }
    if (!symbols.size || !versions.size) return true;
    const uint64_t strings = section(symbols.link).off, symbol = wide ? 24 : 16;
    for (uint64_t i = 0; i < symbols.size / symbol; ++i) {
        const uint64_t at = symbols.off + i * symbol, name = strings + num(at, 4), version = versions.off + 2 * i;
        if (num(at + (wide ? 6 : 14), 2) != 0 || name + sizeof kOld > elf->size() || version + 2 > elf->size() ||
            memcmp(b + name, kOld, sizeof kOld) != 0) continue;
        out.replace(name, sizeof kNew, kNew, sizeof kNew);
        out.replace(version, 2, "\x01\x00", 2); // any version
        return write_mode(path, out, 0644, error);
    }
    return true;
}

bool nb_adapt_services(const std::string& R, const PrepOptions& o, std::string* error) {
    const auto no_keychords = [](const std::string& rc) {
        std::string out;
        size_t at = 0;
        while (at < rc.size()) {
            size_t end = rc.find('\n', at);
            end = end == std::string::npos ? rc.size() : end + 1;
            const size_t word = rc.find_first_not_of(" \t", at);
            if (word == std::string::npos || rc.compare(word, 9, "keycodes ") != 0) out += rc.substr(at, end - at);
            at = end;
        }
        return out;
    };
    for (const char* dir : {"/system/etc/init", "/system/system_ext/etc/init", "/system/product/etc/init", "/vendor/etc/init"})
        if (!nb_edit_rcs(R + dir, ".rc", no_keychords, error)) return false;
    // No app may load BPF programs. The loader aborts then, and init reboots; report them as loaded
    // like Android 13's own loader does.
    const auto no_bpf = [](std::string rc) {
        const std::string loader = "service bpfloader /apex/com.android.tethering/bin/netbpfload";
        const size_t at = rc.find(loader);
        if (at != std::string::npos) rc.replace(at, loader.size(), "service bpfloader /system/bin/setprop bpf.progs_loaded 1");
        return rc;
    };
    if (!nb_edit_rcs(R + "/apex/com.android.tethering/etc", "rc", no_bpf, error)) return false;
    // The resolver aborts when this helper cannot open its BPF maps, and does without one in modules
    // too old to have it.
    for (const char* lib : {"lib", "lib64"})
        if (!remove_if_exists(R + "/apex/com.android.tethering/" + lib + "/libcom.android.tethering.dns_helper.so", error)) return false;
    for (const char* dir : {"/system", "/vendor", "/apex/com.android.media.swcodec"})
        for (const char* lib : {"/lib/libui.so", "/lib64/libui.so"})
            if (!nb_old_mappers(R + dir + lib, error)) return false;
    // Nor set firewall rules: netd quits when a restore fails. Verbose restores echo comments,
    // and it waits for this one after each batch.
    for (const char* tool : {"/system/bin/iptables-restore", "/system/bin/ip6tables-restore"}) {
        if (!remove_if_exists(R + tool, error) ||
            !write_mode(R + tool, "#!/system/bin/sh\nwhile read -r l; do [ \"$l\" = \"#PING\" ] && echo \"$l\"; done\n", 0755, error))
            return false;
    }
    if (!mkdirs_or_fail(R + "/vendor/lib64", error) ||
        !copy_mode(o.lib_dir + "/libvine_hwc_shim.so", R + "/vendor/lib64/libvine_hwc_shim.so", 0644, error)) return false;
    const auto one_pool = [](const std::string& rc) {
        std::string out = rc;
        for (const char* v : {"2-1", "2-2", "2-3", "2-4"}) {
            const std::string svc = std::string("vendor.hwcomposer-") + v;
            if (rc.find("libvine_hwc_shim") == std::string::npos)
                out = with_service_option(out, svc, "setenv LD_PRELOAD /vendor/lib64/libvine_hwc_shim.so");
        }
        return out;
    };
    // init.waydroid.rc overrides the service of the vendor image
    for (const char* dir : {"/vendor/etc/init", "/system/etc/init"})
        if (!nb_edit_rcs(R + dir, ".rc", one_pool, error)) return false;
    const auto no_bluetooth = [](const std::string& xml) {
        std::string out;
        size_t at = 0;
        while (at < xml.size()) {
            size_t end = xml.find('\n', at);
            end = end == std::string::npos ? xml.size() : end + 1;
            const std::string line = xml.substr(at, end - at);
            at = end;
            if (line.find("<feature name=\"android.hardware.bluetooth") == std::string::npos) out += line;
        }
        return out;
    };
    for (const char* dir : {"/vendor/etc/permissions", "/system/etc/permissions"})
        if (!nb_edit_rcs(R + dir, ".xml", no_bluetooth, error)) return false;
    return true;
}

// The maps of the network BPF objects, as files that tawcroot's bpf(2) reads and writes (its bpf.h).
// An object's .android_maps section has one record per map: type, key size, value size, entries,
// flags, and further on the path it is pinned at. The record's length differs between versions.
bool nb_bpf_maps(const Layout& l, std::string* error) {
    const std::string out = l.work + "/bpf", pin = "/sys/fs/bpf/";
    if (!remove_if_exists(out, error) || !mkdirs_or_fail(out + "/netd_shared", error)) return false;
    // Memory per process on the GPU, which system_server asks for: the loader of other BPF objects
    // makes it. Unsigned 64-bit pid and size.
    const tawc_bpf_map gpu = {TAWC_BPF_MAGIC, 1, 8, 8, 1024, 0, 0, 0};
    const std::string gpu_file = out + "/map_gpuMem_gpu_mem_total_map";
    if (!write_file(gpu_file, std::string(reinterpret_cast<const char*>(&gpu), sizeof gpu)) ||
        truncate(gpu_file.c_str(), sizeof gpu + 1024 * 24) != 0) return fail(error, "could not write " + gpu_file);
    chmod(gpu_file.c_str(), 0660);
    const auto obj = read_file(l.rootfs + "/apex/com.android.tethering/etc/bpf/mainline/netd.o");
    if (!obj || obj->size() < 64) return true;
    const auto* b = reinterpret_cast<const unsigned char*>(obj->data());
    const auto word = [&](uint64_t at) { return at + 4 <= obj->size() ? nb_le(b + at, 4) : 0u; };
    const auto wide = [&](uint64_t at) { return (uint64_t)word(at) | (uint64_t)word(at + 4) << 32; };
    const uint64_t sections = wide(0x28);
    const uint32_t count = word(0x3c) & 0xffff, names = word(0x3c) >> 16;
    const uint64_t strings = wide(sections + 64ull * names + 24);
    for (uint32_t i = 0; i < count; ++i) {
        const uint64_t at = sections + 64ull * i, name = strings + word(at);
        if (name + 14 > obj->size() || memcmp(b + name, ".android_maps", 14) != 0) continue;
        const uint64_t off = wide(at + 24), size = wide(at + 32);
        if (off > obj->size() || size > obj->size() - off) break;
        const std::string records = obj->substr(off, size);
        std::vector<std::pair<size_t, std::string>> maps; // where the path is, the path
        for (size_t p = records.find(pin); p != std::string::npos; p = records.find(pin, p + 1)) {
            const std::string path = records.c_str() + p;
            if (path.find("/map_") != std::string::npos && path.find("..") == std::string::npos) maps.emplace_back(p, path);
        }
        if (maps.empty() || size % maps.size() != 0) return fail(error, "netd.o: unknown map records");
        const size_t record = size / maps.size();
        for (const auto& [p, path] : maps) {
            const uint64_t r = off + p / record * record;
            tawc_bpf_map m = {TAWC_BPF_MAGIC, word(r), word(r + 4), word(r + 8), word(r + 12), word(r + 16), 0, 0};
            const bool array = m.type == 2, hash = m.type == 1 || m.type == 9 || m.type == 11; // plain, LRU, LPM trie
            const bool ring = m.type == 27;
            if ((!array && !hash && !ring) || path.compare(0, pin.size() + 12, pin + "netd_shared/") != 0) continue;
            const uint64_t key = (m.key_size + 7) & ~7u, value = (m.value_size + 7) & ~7u;
            const std::string file = out + path.substr(pin.size() - 1);
            const uint64_t bytes = ring ? 2 * ((uint64_t)sysconf(_SC_PAGESIZE) + m.max_entries)
                                        : sizeof m + (uint64_t)m.max_entries * (array ? value : 8 + key + value);
            if (!write_file(file, std::string(reinterpret_cast<const char*>(&m), sizeof m)) ||
                truncate(file.c_str(), (off_t)bytes) != 0)
                return fail(error, "could not write " + file);
            chmod(file.c_str(), 0660);
        }
    }
    return write_file(out + "/netd_shared/mainline_done", "") || fail(error, "could not write " + out);
}

bool prepare_sealed_apexes(const Layout& l, const PrepOptions& o, std::string* error) {
    const std::string& R = l.rootfs;
    const std::vector<std::string> apexes = sealed_apexes(R);
    if (apexes.empty()) return remove_if_exists(l.work + "/bpf", error);
    if (!unpack_apexes(l, apexes, error)) return false;
    // What apexd made there last time
    if (DIR* d = opendir((R + "/apex").c_str())) {
        std::vector<std::string> old;
        while (dirent* e = readdir(d)) {
            const std::string n = e->d_name;
            if (n.find('@') != std::string::npos || n == "apex-info-list.xml" || n == "sharedlibs") old.push_back(n);
        }
        closedir(d);
        for (const auto& n : old)
            if (!remove_if_exists(R + "/apex/" + n, error)) return false;
    }
    if (!remove_if_exists(R + "/dev/.vine_apexd", error)) return false; // apexd_shim.c's notes
    // init binds the early modules' directory over /apex for the first services: the same one here
    if (!remove_if_exists(R + "/bootstrap-apex", error) || !symlink_over("apex", R + "/bootstrap-apex", error)) return false;
    if (!mkdirs_or_fail(R + "/dev/block", error)) return false;
    std::vector<std::string> nodes = {"/dev/loop-control"};
    for (int i = 0; i < 256; ++i) nodes.push_back("/dev/block/loop" + std::to_string(i));
    for (const auto& n : nodes) {
        if (!is_regular_file(R + n) && !write_file(R + n, "")) return fail(error, "could not create " + n);
        chmod((R + n).c_str(), 0660);
    }
    if (!mkdirs_or_fail(R + "/system/lib64", error) ||
        !copy_mode(o.lib_dir + "/libvine_apexd_shim.so", R + kApexShim, 0644, error)) return false;
    const std::string rc_path = R + "/system/etc/init/apexd.rc";
    const auto rc = read_file(rc_path);
    if (!rc) return fail(error, "the image has no /system/etc/init/apexd.rc");
    if (rc->find("libvine_apexd_shim") == std::string::npos) {
        std::string edited = *rc;
        for (const char* svc : {"apexd", "apexd-bootstrap", "apexd-snapshotde"})
            edited = with_service_option(edited, svc, std::string("setenv LD_PRELOAD ") + kApexShim);
        if (!write_mode(rc_path, edited, 0644, error)) return false;
    }
    return nb_bpf_maps(l, error) && nb_adapt_services(R, o, error);
}

} // namespace

// ---- Android 10 images. From NestBox (scripts/patch_helper_q.py), with VOS's own libvine_vold_q_shim ----
namespace {

// Its init.rc is in the root directory

bool nb_q_image(const std::string& R) {
    return is_regular_file(R + "/init.rc") && !is_regular_file(R + "/system/etc/init/hw/init.rc");
}

uint32_t nb_q_num(const std::string& s, size_t at, int bytes) {
    uint32_t v = 0;
    for (int i = 0; i < bytes; ++i) v |= static_cast<uint32_t>(static_cast<unsigned char>(s[at + static_cast<size_t>(i)])) << (8 * i);
    return v;
}

void nb_q_put(std::string& s, uint32_t v, int bytes) {
    for (int i = 0; i < bytes; ++i) s += static_cast<char>((v >> (8 * i)) & 0xff);
}

bool nb_q_add_lib64(const std::string& apk, std::string* error) {
    std::string z = read_file(apk).value_or("");
    const std::string name = "lib/arm64-v8a/libempty_arm64.so";
    const size_t end = z.rfind(std::string("PK\x05\x06", 4));
    if (end == std::string::npos || z.size() - end < 22 || z.find("lib/arm64-v8a/") != std::string::npos) return true;
    const uint32_t count = nb_q_num(z, end + 10, 2), size = nb_q_num(z, end + 12, 4), dir = nb_q_num(z, end + 16, 4);
    if (dir < 16 || static_cast<size_t>(dir) + size != end || count >= 0xffff || z.compare(dir - 16, 16, "APK Sig Block 42") == 0) return true;
    std::string same;
    nb_q_put(same, 10, 2); nb_q_put(same, 0, 2); nb_q_put(same, 0, 2); nb_q_put(same, 0, 2); nb_q_put(same, 0x3a21, 2);
    nb_q_put(same, 0, 4); nb_q_put(same, 0, 4); nb_q_put(same, 0, 4);
    nb_q_put(same, static_cast<uint32_t>(name.size()), 2); nb_q_put(same, 0, 2);
    const std::string local = std::string("PK\x03\x04", 4) + same + name;
    std::string entry("PK\x01\x02\x0a\x00", 6);
    entry += same;
    nb_q_put(entry, 0, 2); nb_q_put(entry, 0, 2); nb_q_put(entry, 0, 2); nb_q_put(entry, 0, 4); nb_q_put(entry, dir, 4);
    entry += name;
    std::string tail("PK\x05\x06\x00\x00\x00\x00", 8);
    nb_q_put(tail, count + 1, 2); nb_q_put(tail, count + 1, 2);
    nb_q_put(tail, size + static_cast<uint32_t>(entry.size()), 4); nb_q_put(tail, dir + static_cast<uint32_t>(local.size()), 4);
    nb_q_put(tail, 0, 2);
    const std::string list = z.substr(dir, size);
    z.resize(dir);
    return write_mode(apk, z + local + list + entry + tail, 0644, error);
}

bool nb_q_prepare(const Layout& l, const PrepOptions& o, std::string* error) {
    const std::string& R = l.rootfs;
    if (!nb_q_image(R)) return true;
    if (!remove_if_exists(R + "/apex", error) || !mkdirs_or_fail(R + "/apex", error)) return false;
    chmod((R + "/apex").c_str(), 0755);
    for (const char* kind : {"conf", "ctl", "pcm"}) {
        const std::string file = std::string("/hw/libasound_module_") + kind + "_pulse.so";
        const std::string from = R + "/vendor/lib64" + file, to = R + "/vendor/lib" + file;
        if (is_regular_file(from) && is_regular_file(to) && !copy_mode(from, to, 0644, error)) return false;
    }
    if (o.host_has_32bit) return true;
    if (!is_regular_file(R + "/init.zygote64.rc")) {
        const auto z = read_file(R + "/init.zygote64_32.rc");
        if (!z) return fail(error, "the image has neither init.zygote64.rc nor init.zygote64_32.rc");
        if (!write_mode(R + "/init.zygote64.rc", zygote64_rc(*z), 0644, error)) return false;
    }
    const std::string hw = R + "/system/etc/init/hw";
    if (!mkdirs_or_fail(hw, error) || !copy_mode(R + "/init.zygote64.rc", hw + "/init.zygote64.rc", 0644, error)) return false;
    const std::string defaults = R + "/system/etc/prop.default";
    for (const std::string& f : {defaults, R + "/vendor/default.prop"}) {
        const auto text = read_file(f);
        if (!text) continue;
        const std::string edited = props_64bit_only(*text);
        if (edited != *text && !write_mode(f, edited, 0644, error)) return false;
    }
    const std::string build = R + "/system/build.prop";
    const std::string before = read_file(build).value_or("");
    std::string after;
    for (const std::string& line : split_lines(before)) {
        if (line.compare(0, 23, "ro.product.cpu.abilist=") == 0) after += "ro.product.cpu.abilist=" + std::string(kAbi64) + "\n";
        else if (line.compare(0, 25, "ro.product.cpu.abilist32=") == 0) after += "ro.product.cpu.abilist32=\n";
        else after += line + "\n";
    }
    if (!nb_q_add_lib64(R + "/system/product/priv-app/Phonesky/Phonesky.apk", error)) return false;
    return before.empty() || after == before || write_mode(build, after, 0644, error);
}

bool nb_q_finish(const Layout& l, const PrepOptions& o, bool audio, std::string* error) {
    const std::string& R = l.rootfs;
    if (!nb_q_image(R)) return true;
    const std::string init_dir = R + "/system/product/etc/init";
    std::string rc;
    for (std::string line : split_lines(read_file(init_dir + "/vine-rootless.rc").value_or(""))) {
        if (line.find("task_profiles") != std::string::npos) continue;
        const std::string bind = "mount none /mnt/user/0 /storage ";
        const size_t user = line.find(bind);
        if (user != std::string::npos) line.replace(user, bind.size(), "mount none /mnt/runtime/default /storage ");
        const size_t hub = line.find(" context_hub");
        if (hub != std::string::npos) line.erase(hub, 12);
        const std::string own = "service vendor.audio-hal ";
        if (line.compare(0, own.size(), own) == 0) line = "service vendor.audio-hal-2-0 " + line.substr(own.size());
        rc += line + "\n";
    }
    rc += "\nservice vendor.camera-provider-2-4 /system/bin/true\n"
              "    class hal\n    disabled\n    oneshot\n    override\n";
    if (!write_mode(init_dir + "/vine-rootless.rc", rc, 0644, error)) return false;
    if (audio && !remove_if_exists(R + "/vendor/etc/init/android.hardware.audio@2.0-service.rc", error)) return false;

    const std::string vk = R + "/vendor/lib64/hw/vulkan.gfxstream.so";
    if (o.gpu) {
        std::string so = read_file(vk).value_or("");
        const std::string sync("\0libsync.so", 12), q("\0libnbq.so\0", 12);
        const size_t at = so.find(sync);
        if (at == std::string::npos) return fail(error, "Android 10's GPU driver could not be set up");
        so.replace(at, sync.size(), q);
        if (!write_mode(vk, so, 0644, error) ||
            !copy_mode(o.lib_dir + "/libvine_q_gpu.so", R + "/vendor/lib64/libnbq.so", 0644, error) ||
            !symlink_over("egl/libGLESv2_angle.so", R + "/vendor/lib64/libGLESv2_angle.so", error)) return false;
        const std::string prop = R + "/vendor/waydroid.prop";
        if (!write_mode(prop, read_file(prop).value_or("") + "service.sf.present_timestamp=0\n"
                "debug.angle.feature_overrides_enabled=disableProgramBinary\n", 0644, error)) return false;
    }

    const std::string stagefright = R + "/system/lib64/libstagefright.so";
    std::string code = read_file(stagefright).value_or("");
    const std::string no_init("\x53\x02\x80\x12\xe8\x43\x40\xf9\x88\x04\x00\xb5\x35\x00\x00\x14", 16);
    const size_t place = code.find(no_init);
    if (place != std::string::npos && code.find(no_init, place + 4) == std::string::npos) {
        code.replace(place, 4, std::string("\x13\x00\x80\x52", 4));
        if (!write_mode(stagefright, code, 0644, error)) return false;
    }

    const std::string prop = R + "/system/product/build.prop";
    const std::string props = read_file(l.instance + "/vos.prop").value_or("");
    std::string text = read_file(prop).value_or("");
    const size_t b = text.find("\n# vos-begin");
    if (b != std::string::npos) text.erase(b);
    while (!text.empty() && text.back() == '\n') text.pop_back();
    text += std::string("\n# vos-begin\nro.apex.updatable=false\n") + "config.disable_cameraservice=true\n"
            "waydroid.active_apps=Waydroid\n" + props + "\n# vos-end\n";
    if (!write_mode(prop, text, 0644, error)) return false;

    std::string q = "# emulated storage without sdcardfs or FUSE\n"
                    "on post-fs-data\n"
                    "    mkdir /data/media/0 0770 media_rw media_rw\n"
                    "    mkdir /mnt/user/0 0755 root root\n"
                    "    symlink /storage/emulated/0 /mnt/user/0/primary\n";
    for (const char* view : {"default", "read", "write", "full"}) {
        const std::string dir = std::string("/mnt/runtime/") + view;
        q += "    mkdir " + dir + "/emulated 0755 root root\n"
             "    mount none /data/media " + dir + "/emulated bind rec\n";
    }
    if (!write_mode(init_dir + "/vine-storage-q.rc", q, 0644, error)) return false;
    const std::string shim = o.lib_dir + "/libvine_vold_q_shim.so", vold = R + "/system/etc/init/vold.rc";
    const std::string first = "LD_PRELOAD /system/lib64/libvine_vold_shim.so";
    std::string v = read_file(vold).value_or("");
    const size_t at = v.find(first);
    if (at == std::string::npos || !is_regular_file(shim)) return fail(error, "Android 10's vold could not be set up");
    if (!copy_mode(shim, R + "/system/lib64/libvine_vold_q_shim.so", 0644, error)) return false;
    if (v.find("libvine_vold_q_shim") == std::string::npos) {
        v.insert(at + first.size(), ":/system/lib64/libvine_vold_q_shim.so");
        if (!write_mode(vold, v, 0644, error)) return false;
    }
    return true;
}

} // namespace

bool prepare_rootfs(const Layout& l, const PrepOptions& o, std::string* error) {
    const std::string& R = l.rootfs;
    if (!o.gpu && !nb_llvm_cpu(R, error)) return false;

    // Flattened APEXes, where /apex/<name> is expected
    if (DIR* d = opendir((R + "/system/apex").c_str())) {
        while (dirent* e = readdir(d)) {
            const std::string n = e->d_name;
            if (n == "." || n == "..") continue;
            struct stat st{};
            if (stat((R + "/system/apex/" + n).c_str(), &st) == 0 && !S_ISDIR(st.st_mode)) continue; // sealed, see below
            const std::string link = R + "/apex/" + n;
            if (lstat(link.c_str(), &st) != 0 && symlink(("/system/apex/" + n).c_str(), link.c_str()) != 0) {
                closedir(d);
                return fail_errno(error, "symlink " + link);
            }
        }
        closedir(d);
    }

    if (!prepare_sealed_apexes(l, o, error) || !nb_q_prepare(l, o, error)) return false;

    if (!remove_if_exists(l.binderfs, error)) return false;
    for (const auto& dir : {l.binderfs, l.data, l.run, l.logs, l.instance + "/shared"}) {
        if (!mkdirs_or_fail(dir, error)) return false;
    }

    // The previous boot's runtime state: the guest's /dev, tawcroot's
    // per-session store files (the ownership table stays), the boot signal
    for (const char* n : {"null", "zero", "random", "urandom", "kmsg"}) {
        const std::string p = R + "/dev/" + n;
        if (is_regular_file(p)) unlink(p.c_str());
    }
    for (const char* n : {"__properties__", "cgroup_info", ".booting", "socket", "pts", "input"}) {
        if (!remove_if_exists(R + "/dev/" + n, error)) return false;
    }
    for (const char* n : {"mounts", "mounts.event", "mnt", "cgroup", "cgroup.registry", "uts", "ids"}) {
        if (!remove_if_exists(l.store + "/" + n, error)) return false;
    }
    unlink((l.run + "/boot_completed").c_str());
    if (!write_file(R + "/dev/kmsg", "")) return fail(error, "could not create /dev/kmsg");

    // A host without AArch32 can't run the ROM's 32-bit ABIs: present it
    // as 64-bit only, like the host
    const std::string hal_service = o.lib_dir + "/libvine_hal_service.so";
    // Only for images whose audio HAL service is 32-bit (64_32 builds;
    // waydroid_arm64_only ships a 64-bit one)
    const bool own_audio_hal = !o.host_has_32bit && is_regular_file(hal_service) &&
                               (is_elf32(R + "/vendor/bin/hw/android.hardware.audio.service") ||
                                is_elf32(R + "/vendor/bin/hw/android.hardware.audio@2.0-service"));
    if (!o.host_has_32bit) {
        for (const char* f : {"/system/build.prop", "/vendor/build.prop", "/vendor/odm/etc/build.prop"}) {
            const auto text = read_file(R + f);
            if (!text) continue;
            const std::string edited = props_64bit_only(*text);
            if (edited != *text && !write_mode(R + f, edited, 0644, error)) return false;
        }
        const std::string z = R + "/system/etc/init/hw";
        if (!is_regular_file(z + "/init.zygote64.rc")) {
            const auto z6432 = read_file(z + "/init.zygote64_32.rc");
            if (!z6432) return fail(error, "the image has neither init.zygote64.rc nor init.zygote64_32.rc");
            if (!write_mode(z + "/init.zygote64.rc", zygote64_rc(*z6432), 0644, error)) return false;
        }
        if (own_audio_hal && !copy_mode(hal_service, R + "/vendor/bin/hw/vine_hal_service", 0755, error)) return false;
        if (!drop_32bit_services(R, !own_audio_hal ? "" : nb_q_image(R) ? "android.hardware.audio" : "android.hardware.audio.service", error)) return false;
    }
    // waydroid_arm64_only declares the omx HAL but has no service for it:
    // mediaserver then waits for IOmx forever, and with it everything that
    // lists codecs (MediaProvider never comes up, ringtones hang Settings)
    if (!is_regular_file(R + "/vendor/bin/hw/android.hardware.media.omx@1.0-service") &&
        !drop_vendor_hals(R, {"android.hardware.media.omx"}, error))
        return false;
    if (!copy_mode(o.lib_dir + "/libvine_lmkd.so", R + "/system/bin/vine_lmkd", 0755, error) ||
        !copy_mode(o.lib_dir + "/libvine_mediascan.so", R + "/system/bin/vine_mediascan", 0755, error))
        return false;
    // vold mounts emulated storage only through FUSE: the shim fakes that
    // part over the binds vine-rootless.rc makes
    const std::string vold_rc = R + "/system/etc/init/vold.rc";
    if (const auto text = read_file(vold_rc)) {
        if (!mkdirs_or_fail(R + "/system/lib64", error) ||
            !copy_mode(o.lib_dir + "/libvine_vold_shim.so", R + "/system/lib64/libvine_vold_shim.so", 0644, error) ||
            (text->find("libvine_vold_shim") == std::string::npos &&
             !write_mode(vold_rc, with_service_option(*text, "vold", "setenv LD_PRELOAD /system/lib64/libvine_vold_shim.so"), 0644, error)))
            return false;
    }
    // The padded gralloc takes gralloc.default's place (the hwcomposer and
    // Mesa tell gralloc kinds apart by ro.hardware.gralloc) and loads it
    // under another name
    const std::string hw = R + "/vendor/lib64/hw";
    if (is_regular_file(hw + "/gralloc.default.so") && !is_regular_file(hw + "/gralloc.default_real.so") &&
        rename((hw + "/gralloc.default.so").c_str(), (hw + "/gralloc.default_real.so").c_str()) != 0)
        return fail_errno(error, "rename gralloc.default.so");
    if (is_regular_file(hw + "/gralloc.default_real.so") &&
        !copy_mode(o.lib_dir + "/libvine_gralloc.so", hw + "/gralloc.default.so", 0644, error))
        return false;
    // $R/product is an absolute symlink, its files are in system/product
    const std::string product_init = R + "/system/product/etc/init";
    if (!mkdirs_or_fail(product_init, error) || !write_mode(product_init + "/vine-rootless.rc", nb_audio_hals(R, rootless_rc(own_audio_hal, o.gpu, o.ram_mb)), 0644, error)) return false;
    if (!write_mode(R + "/vendor/waydroid.prop", waydroid_prop(o.dpi, o.gpu, o.gpu || !is_regular_file(R + "/vendor/lib64/egl/libEGL_swiftshader.so")), 0644, error)) return false;
    if (o.gpu && (!copy_mode(o.lib_dir + "/libvine_vk_gfxstream.so", hw + "/vulkan.gfxstream.so", 0644, error) ||
                  !copy_mode(o.lib_dir + "/libvine_gralloc.so", hw + "/gralloc.vine.so", 0644, error)))
        return false;

    // A first boot has no app ops recorded, and LineageOS 20's SystemUI
    // then crashes on getPackagesForOps() returning null. Seed one that
    // persists: SYSTEM_ALERT_WINDOW allowed for the system package.
    const std::string appops = l.data + "/system/appops.xml";
    if (!path_exists(appops)) {
        if (!mkdirs_or_fail(l.data + "/system", error)) return false;
        if (!write_file(appops,
                        "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<app-ops v=\"1\">\n<pkg n=\"android\">\n"
                        "<uid n=\"1000\">\n<op n=\"24\" m=\"0\" />\n</uid>\n</pkg>\n</app-ops>\n")) {
            return fail(error, "could not write " + appops);
        }
    }

    // Read from the tethering apex's dir, migrated from the legacy one
    for (const char* dir : {"/misc/ethernet", "/misc/apexdata/com.android.tethering/misc/ethernet"}) {
        const std::string d = l.data + dir;
        if (!mkdirs_or_fail(d, error) || !write_mode(d + "/ipconfig.txt", ethernet_ipconfig(), 0644, error)) return false;
    }

    // libbinder access()es the driver before opening it
    for (const char* b : {"binder", "hwbinder", "vndbinder"}) {
        if (!symlink_over(std::string("binderfs/") + b, R + "/dev/" + b, error)) return false;
    }
    // What first-stage init would have created; /dev/input empty for the
    // hwcomposer's FIFOs
    for (const char* d : {"/dev/socket", "/dev/pts", "/dev/input", "/mnt/vendor", "/mnt/product", "/run/user/1000"}) {
        if (!mkdirs_or_fail(R + d, error)) return false;
    }
    if (!mkdirs_or_fail(l.run + "/pulse", error)) return false;
    return nb_apply_overlay(l, error) && nb_q_finish(l, o, own_audio_hal, error);
}

} // namespace vine::rootless
