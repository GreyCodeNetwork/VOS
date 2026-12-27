/* vos-camera: Android's camera provider interface (AIDL, Android 13 and later) in front of the phone's
 * cameras. From NestBox 0.8.9 (scripts/guest_camera/camera.cpp, GPL-3.0).
 *
 * What the phone has is in /system/etc/vos-cameras, written by VOS before the machine starts.
 * Pictures come over the socket /data/local/vos-cam from bridge/hw/GuestCamera.kt, one connection
 * per open camera:
 *   to VOS     "open <id>", "config <w> <h> <jpeg w> <jpeg h> <fps>", "set <flash> <zoom in 1/1000>",
 *              "frame", "still <quality> <rotation>"; one line each
 *   from VOS   a Head and its data, one for each "frame" and "still"
 * Frames are scaled and converted here; a still is a finished JPEG. While there is no picture (the
 * permission is still asked for, another app has the camera) frames are black.
 */
#include <aidl/android/hardware/camera/device/BnCameraDevice.h>
#include <aidl/android/hardware/camera/device/BnCameraDeviceSession.h>
#include <aidl/android/hardware/camera/provider/BnCameraProvider.h>
#include <aidl/android/hardware/camera/common/Status.h>
#include <android/hardware_buffer.h>
#include <android/log.h>
#include <system/camera_metadata.h>

#include <condition_variable>
#include <deque>
#include <fstream>
#include <map>
#include <mutex>
#include <sstream>
#include <string>
#include <thread>
#include <vector>

#include <errno.h>
#include <poll.h>
#include <signal.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#define LOG(...) __android_log_print(ANDROID_LOG_INFO, "vos-camera", __VA_ARGS__)

using namespace aidl::android::hardware::camera::device;
using namespace aidl::android::hardware::camera::common;
using namespace aidl::android::hardware::camera::provider;
using aidl::android::hardware::common::NativeHandle;
using aidl::android::hardware::common::fmq::GrantorDescriptor;
using aidl::android::hardware::common::fmq::MQDescriptor;
using aidl::android::hardware::common::fmq::SynchronizedReadWrite;
using aidl::android::hardware::graphics::common::BufferUsage;
using aidl::android::hardware::graphics::common::PixelFormat;
using ndk::ScopedAStatus;

extern "C" {
int AServiceManager_addService(AIBinder* binder, const char* instance);
bool ABinderProcess_setThreadPoolMaxThreadCount(uint32_t n);
void ABinderProcess_startThreadPool();
void ABinderProcess_joinThreadPool();
typedef struct native_handle {
    int version, numFds, numInts;
    int data[0];
} native_handle_t;
int AHardwareBuffer_createFromHandle(const AHardwareBuffer_Desc* desc, const native_handle_t* handle, int32_t method,
                                     AHardwareBuffer** out);
}

static ScopedAStatus fail(Status s) { return ScopedAStatus::fromServiceSpecificError(static_cast<int32_t>(s)); }

static int64_t now_ns() {
    timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec * 1000000000LL + t.tv_nsec;
}

/* ---- metadata ---- */

struct Entry {
    size_t count;
    std::vector<uint8_t> data;
};

struct Meta {
    std::map<uint32_t, Entry> all;

    template <typename T>
    void put(uint32_t tag, const std::vector<T>& v) {
        const uint8_t* p = reinterpret_cast<const uint8_t*>(v.data());
        all[tag] = {v.size(), std::vector<uint8_t>(p, p + v.size() * sizeof(T))};
    }
    void u8(uint32_t tag, std::vector<uint8_t> v) { put(tag, v); }
    void i32(uint32_t tag, std::vector<int32_t> v) { put(tag, v); }
    void i64(uint32_t tag, std::vector<int64_t> v) { put(tag, v); }
    void f32(uint32_t tag, std::vector<float> v) { put(tag, v); }

    template <typename T>
    T get(uint32_t tag, T otherwise, size_t at = 0) const {
        auto i = all.find(tag);
        if (i == all.end() || i->second.count <= at) return otherwise;
        T v;
        memcpy(&v, i->second.data.data() + at * sizeof(T), sizeof v);
        return v;
    }

    CameraMetadata pack() const {
        size_t bytes = 0;
        for (auto& e : all) bytes += (e.second.data.size() + 7) & ~size_t(7);
        camera_metadata_t* m = allocate_camera_metadata(all.size() + 1, bytes + 64);
        CameraMetadata out;
        if (!m) return out;
        for (auto& e : all) {
            if (add_camera_metadata_entry(m, e.first, e.second.data.data(), e.second.count)) LOG("metadata tag %x refused", e.first);
        }
        sort_camera_metadata(m);
        const uint8_t* p = reinterpret_cast<const uint8_t*>(m);
        out.metadata.assign(p, p + get_camera_metadata_size(m));
        free_camera_metadata(m);
        return out;
    }

    static bool unpack(const CameraMetadata& in, Meta* out) {
        static const size_t sizes[] = {1, 4, 4, 8, 8, 8};
        /* aligned, unlike a vector's bytes may be */
        std::vector<uint64_t> copy((in.metadata.size() + 7) / 8);
        if (copy.empty()) return false;
        memcpy(copy.data(), in.metadata.data(), in.metadata.size());
        const camera_metadata_t* m = reinterpret_cast<const camera_metadata_t*>(copy.data());
        size_t expected = in.metadata.size();
        if (validate_camera_metadata_structure(m, &expected)) return false;
        out->all.clear();
        for (size_t i = 0, n = get_camera_metadata_entry_count(m); i < n; i++) {
            camera_metadata_ro_entry_t e;
            if (get_camera_metadata_ro_entry(m, i, &e) || e.type >= 6) continue;
            out->all[e.tag] = {e.count, std::vector<uint8_t>(e.data.u8, e.data.u8 + e.count * sizes[e.type])};
        }
        return true;
    }
};

/* ---- what the phone has ---- */

struct Size {
    int w, h;
};

struct Phone {
    std::string id;
    int front = 0, orientation = 90, flash = 0;
    float focal = 4, sensorW = 5, sensorH = 4;
    std::vector<Size> frames, stills; /* largest first */
};

static std::vector<Size> sizes(const std::string& s) {
    std::vector<Size> r;
    std::istringstream in(s);
    std::string one;
    Size z;
    while (std::getline(in, one, ',')) if (sscanf(one.c_str(), "%dx%d", &z.w, &z.h) == 2) r.push_back(z);
    return r;
}

static std::vector<Phone> phones() {
    std::vector<Phone> r;
    std::ifstream f("/system/etc/vos-cameras");
    std::string line;
    while (std::getline(f, line)) {
        std::istringstream in(line);
        Phone p;
        std::string frames, stills;
        if (!(in >> p.id >> p.front >> p.orientation >> p.flash >> p.focal >> p.sensorW >> p.sensorH >> frames >> stills)) continue;
        p.frames = sizes(frames);
        p.stills = sizes(stills);
        if (!p.frames.empty() && !p.stills.empty()) r.push_back(p);
    }
    return r;
}

static constexpr float MAX_ZOOM = 4;

static Meta characteristics(const Phone& p) {
    Meta m;
    const Size big = p.stills[0];
    m.u8(ANDROID_INFO_SUPPORTED_HARDWARE_LEVEL, {ANDROID_INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED});
    m.u8(ANDROID_COLOR_CORRECTION_AVAILABLE_ABERRATION_MODES, {ANDROID_COLOR_CORRECTION_ABERRATION_MODE_OFF});
    m.u8(ANDROID_CONTROL_AE_AVAILABLE_ANTIBANDING_MODES, {ANDROID_CONTROL_AE_ANTIBANDING_MODE_AUTO});
    m.u8(ANDROID_CONTROL_AE_AVAILABLE_MODES, p.flash ? std::vector<uint8_t>{ANDROID_CONTROL_AE_MODE_ON, ANDROID_CONTROL_AE_MODE_ON_AUTO_FLASH, ANDROID_CONTROL_AE_MODE_ON_ALWAYS_FLASH}
                                                     : std::vector<uint8_t>{ANDROID_CONTROL_AE_MODE_ON});
    m.i32(ANDROID_CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES, {15, 30, 30, 30});
    m.i32(ANDROID_CONTROL_AE_COMPENSATION_RANGE, {0, 0});
    m.put<camera_metadata_rational_t>(ANDROID_CONTROL_AE_COMPENSATION_STEP, {{0, 1}});
    m.u8(ANDROID_CONTROL_AE_LOCK_AVAILABLE, {ANDROID_CONTROL_AE_LOCK_AVAILABLE_FALSE});
    m.u8(ANDROID_CONTROL_AWB_LOCK_AVAILABLE, {ANDROID_CONTROL_AWB_LOCK_AVAILABLE_FALSE});
    m.u8(ANDROID_CONTROL_AF_AVAILABLE_MODES, {ANDROID_CONTROL_AF_MODE_OFF, ANDROID_CONTROL_AF_MODE_AUTO, ANDROID_CONTROL_AF_MODE_CONTINUOUS_VIDEO, ANDROID_CONTROL_AF_MODE_CONTINUOUS_PICTURE});
    m.u8(ANDROID_CONTROL_AVAILABLE_EFFECTS, {ANDROID_CONTROL_EFFECT_MODE_OFF});
    m.u8(ANDROID_CONTROL_AVAILABLE_MODES, {ANDROID_CONTROL_MODE_AUTO});
    m.u8(ANDROID_CONTROL_AVAILABLE_SCENE_MODES, {ANDROID_CONTROL_SCENE_MODE_DISABLED});
    m.u8(ANDROID_CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES, {ANDROID_CONTROL_VIDEO_STABILIZATION_MODE_OFF});
    m.u8(ANDROID_CONTROL_AWB_AVAILABLE_MODES, {ANDROID_CONTROL_AWB_MODE_AUTO});
    m.i32(ANDROID_CONTROL_MAX_REGIONS, {0, 0, 0});
    m.f32(ANDROID_CONTROL_ZOOM_RATIO_RANGE, {1, MAX_ZOOM});
    m.u8(ANDROID_EDGE_AVAILABLE_EDGE_MODES, {ANDROID_EDGE_MODE_OFF});
    m.u8(ANDROID_FLASH_INFO_AVAILABLE, {uint8_t(p.flash ? ANDROID_FLASH_INFO_AVAILABLE_TRUE : ANDROID_FLASH_INFO_AVAILABLE_FALSE)});
    m.u8(ANDROID_HOT_PIXEL_AVAILABLE_HOT_PIXEL_MODES, {ANDROID_HOT_PIXEL_MODE_OFF});
    m.i32(ANDROID_JPEG_AVAILABLE_THUMBNAIL_SIZES, {0, 0, 160, 120, 176, 144, 240, 144, 256, 144, 240, 160, 256, 154, 240, 180, 320, 240});
    m.i32(ANDROID_JPEG_MAX_SIZE, {big.w * big.h + 65536});
    m.u8(ANDROID_LENS_FACING, {uint8_t(p.front ? ANDROID_LENS_FACING_FRONT : ANDROID_LENS_FACING_BACK)});
    m.f32(ANDROID_LENS_INFO_AVAILABLE_FOCAL_LENGTHS, {p.focal});
    m.f32(ANDROID_LENS_INFO_AVAILABLE_APERTURES, {2.0f});
    m.f32(ANDROID_LENS_INFO_AVAILABLE_FILTER_DENSITIES, {0});
    m.u8(ANDROID_LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION, {ANDROID_LENS_OPTICAL_STABILIZATION_MODE_OFF});
    m.u8(ANDROID_LENS_INFO_FOCUS_DISTANCE_CALIBRATION, {ANDROID_LENS_INFO_FOCUS_DISTANCE_CALIBRATION_UNCALIBRATED});
    m.f32(ANDROID_LENS_INFO_MINIMUM_FOCUS_DISTANCE, {p.front ? 0.0f : 10.0f});
    m.f32(ANDROID_LENS_INFO_HYPERFOCAL_DISTANCE, {p.front ? 0.0f : 0.2f});
    m.u8(ANDROID_NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES, {ANDROID_NOISE_REDUCTION_MODE_OFF});
    m.u8(ANDROID_REQUEST_AVAILABLE_CAPABILITIES, {ANDROID_REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE});
    m.i32(ANDROID_REQUEST_PARTIAL_RESULT_COUNT, {1});
    m.u8(ANDROID_REQUEST_PIPELINE_MAX_DEPTH, {4});
    m.i32(ANDROID_REQUEST_MAX_NUM_OUTPUT_STREAMS, {0, 3, 1});
    m.i32(ANDROID_REQUEST_MAX_NUM_INPUT_STREAMS, {0});
    m.f32(ANDROID_SCALER_AVAILABLE_MAX_DIGITAL_ZOOM, {MAX_ZOOM});
    m.u8(ANDROID_SCALER_CROPPING_TYPE, {ANDROID_SCALER_CROPPING_TYPE_CENTER_ONLY});
    m.i32(ANDROID_SENSOR_AVAILABLE_TEST_PATTERN_MODES, {ANDROID_SENSOR_TEST_PATTERN_MODE_OFF});
    m.u8(ANDROID_SENSOR_INFO_TIMESTAMP_SOURCE, {ANDROID_SENSOR_INFO_TIMESTAMP_SOURCE_UNKNOWN});
    m.i32(ANDROID_SENSOR_ORIENTATION, {p.orientation});
    m.i32(ANDROID_SENSOR_INFO_ACTIVE_ARRAY_SIZE, {0, 0, big.w, big.h});
    m.i32(ANDROID_SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE, {0, 0, big.w, big.h});
    m.i32(ANDROID_SENSOR_INFO_PIXEL_ARRAY_SIZE, {big.w, big.h});
    m.f32(ANDROID_SENSOR_INFO_PHYSICAL_SIZE, {p.sensorW, p.sensorH});
    m.i64(ANDROID_SENSOR_INFO_MAX_FRAME_DURATION, {200000000});
    m.u8(ANDROID_SHADING_AVAILABLE_MODES, {ANDROID_SHADING_MODE_OFF});
    m.u8(ANDROID_STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES, {ANDROID_STATISTICS_FACE_DETECT_MODE_OFF});
    m.i32(ANDROID_STATISTICS_INFO_MAX_FACE_COUNT, {0});
    m.u8(ANDROID_STATISTICS_INFO_AVAILABLE_HOT_PIXEL_MAP_MODES, {ANDROID_STATISTICS_HOT_PIXEL_MAP_MODE_OFF});
    m.u8(ANDROID_STATISTICS_INFO_AVAILABLE_LENS_SHADING_MAP_MODES, {ANDROID_STATISTICS_LENS_SHADING_MAP_MODE_OFF});
    m.i32(ANDROID_SYNC_MAX_LATENCY, {ANDROID_SYNC_MAX_LATENCY_UNKNOWN});
    m.i32(ANDROID_TONEMAP_MAX_CURVE_POINTS, {0});
    m.u8(ANDROID_TONEMAP_AVAILABLE_TONE_MAP_MODES, {ANDROID_TONEMAP_MODE_FAST});

    std::vector<int32_t> configs;
    std::vector<int64_t> frame, stall;
    auto add = [&](int format, const std::vector<Size>& list, int64_t stallNs) {
        for (Size s : list) {
            configs.insert(configs.end(), {format, s.w, s.h, ANDROID_SCALER_AVAILABLE_STREAM_CONFIGURATIONS_OUTPUT});
            frame.insert(frame.end(), {format, s.w, s.h, 33333333});
            stall.insert(stall.end(), {format, s.w, s.h, stallNs});
        }
    };
    add(int(PixelFormat::IMPLEMENTATION_DEFINED), p.frames, 0);
    add(int(PixelFormat::YCBCR_420_888), p.frames, 0);
    add(int(PixelFormat::BLOB), p.stills, 300000000);
    m.i32(ANDROID_SCALER_AVAILABLE_STREAM_CONFIGURATIONS, configs);
    m.i64(ANDROID_SCALER_AVAILABLE_MIN_FRAME_DURATIONS, frame);
    m.i64(ANDROID_SCALER_AVAILABLE_STALL_DURATIONS, stall);

    std::vector<int32_t> request = {
        ANDROID_COLOR_CORRECTION_ABERRATION_MODE, ANDROID_CONTROL_AE_ANTIBANDING_MODE, ANDROID_CONTROL_AE_EXPOSURE_COMPENSATION,
        ANDROID_CONTROL_AE_LOCK, ANDROID_CONTROL_AE_MODE, ANDROID_CONTROL_AE_PRECAPTURE_TRIGGER, ANDROID_CONTROL_AE_TARGET_FPS_RANGE,
        ANDROID_CONTROL_AF_MODE, ANDROID_CONTROL_AF_TRIGGER, ANDROID_CONTROL_AWB_LOCK, ANDROID_CONTROL_AWB_MODE,
        ANDROID_CONTROL_CAPTURE_INTENT, ANDROID_CONTROL_EFFECT_MODE, ANDROID_CONTROL_MODE, ANDROID_CONTROL_SCENE_MODE,
        ANDROID_CONTROL_VIDEO_STABILIZATION_MODE, ANDROID_CONTROL_ZOOM_RATIO, ANDROID_FLASH_MODE, ANDROID_JPEG_ORIENTATION,
        ANDROID_JPEG_QUALITY, ANDROID_JPEG_THUMBNAIL_QUALITY, ANDROID_JPEG_THUMBNAIL_SIZE, ANDROID_LENS_FOCAL_LENGTH,
        ANDROID_LENS_OPTICAL_STABILIZATION_MODE, ANDROID_NOISE_REDUCTION_MODE, ANDROID_SCALER_CROP_REGION,
        ANDROID_SENSOR_TEST_PATTERN_MODE, ANDROID_STATISTICS_FACE_DETECT_MODE, ANDROID_STATISTICS_HOT_PIXEL_MAP_MODE};
    m.i32(ANDROID_REQUEST_AVAILABLE_REQUEST_KEYS, request);
    request.insert(request.end(), {ANDROID_CONTROL_AE_STATE, ANDROID_CONTROL_AF_STATE, ANDROID_CONTROL_AWB_STATE, ANDROID_FLASH_STATE,
                                   ANDROID_LENS_STATE, ANDROID_REQUEST_PIPELINE_DEPTH, ANDROID_SENSOR_TIMESTAMP,
                                   ANDROID_STATISTICS_LENS_SHADING_MAP_MODE, ANDROID_STATISTICS_SCENE_FLICKER});
    m.i32(ANDROID_REQUEST_AVAILABLE_RESULT_KEYS, request);
    std::vector<int32_t> keys;
    for (auto& e : m.all) keys.push_back(int32_t(e.first));
    keys.push_back(ANDROID_REQUEST_AVAILABLE_CHARACTERISTICS_KEYS);
    m.i32(ANDROID_REQUEST_AVAILABLE_CHARACTERISTICS_KEYS, keys);
    return m;
}

static Meta defaults(const Phone& p, RequestTemplate type) {
    const Size big = p.stills[0];
    Meta m;
    const bool video = type == RequestTemplate::VIDEO_RECORD || type == RequestTemplate::VIDEO_SNAPSHOT;
    m.u8(ANDROID_COLOR_CORRECTION_ABERRATION_MODE, {ANDROID_COLOR_CORRECTION_ABERRATION_MODE_OFF});
    m.u8(ANDROID_CONTROL_AE_ANTIBANDING_MODE, {ANDROID_CONTROL_AE_ANTIBANDING_MODE_AUTO});
    m.i32(ANDROID_CONTROL_AE_EXPOSURE_COMPENSATION, {0});
    m.u8(ANDROID_CONTROL_AE_LOCK, {ANDROID_CONTROL_AE_LOCK_OFF});
    m.u8(ANDROID_CONTROL_AE_MODE, {ANDROID_CONTROL_AE_MODE_ON});
    m.u8(ANDROID_CONTROL_AE_PRECAPTURE_TRIGGER, {ANDROID_CONTROL_AE_PRECAPTURE_TRIGGER_IDLE});
    m.i32(ANDROID_CONTROL_AE_TARGET_FPS_RANGE, {video ? 30 : 15, 30});
    m.u8(ANDROID_CONTROL_AF_MODE, {uint8_t(video ? ANDROID_CONTROL_AF_MODE_CONTINUOUS_VIDEO : ANDROID_CONTROL_AF_MODE_CONTINUOUS_PICTURE)});
    m.u8(ANDROID_CONTROL_AF_TRIGGER, {ANDROID_CONTROL_AF_TRIGGER_IDLE});
    m.u8(ANDROID_CONTROL_AWB_LOCK, {ANDROID_CONTROL_AWB_LOCK_OFF});
    m.u8(ANDROID_CONTROL_AWB_MODE, {ANDROID_CONTROL_AWB_MODE_AUTO});
    m.u8(ANDROID_CONTROL_EFFECT_MODE, {ANDROID_CONTROL_EFFECT_MODE_OFF});
    m.u8(ANDROID_CONTROL_MODE, {ANDROID_CONTROL_MODE_AUTO});
    m.u8(ANDROID_CONTROL_SCENE_MODE, {ANDROID_CONTROL_SCENE_MODE_DISABLED});
    m.u8(ANDROID_CONTROL_VIDEO_STABILIZATION_MODE, {ANDROID_CONTROL_VIDEO_STABILIZATION_MODE_OFF});
    m.f32(ANDROID_CONTROL_ZOOM_RATIO, {1});
    m.u8(ANDROID_FLASH_MODE, {ANDROID_FLASH_MODE_OFF});
    m.i32(ANDROID_JPEG_ORIENTATION, {0});
    m.u8(ANDROID_JPEG_QUALITY, {95});
    m.u8(ANDROID_JPEG_THUMBNAIL_QUALITY, {90});
    m.i32(ANDROID_JPEG_THUMBNAIL_SIZE, {240, 180});
    m.f32(ANDROID_LENS_FOCAL_LENGTH, {p.focal});
    m.u8(ANDROID_LENS_OPTICAL_STABILIZATION_MODE, {ANDROID_LENS_OPTICAL_STABILIZATION_MODE_OFF});
    m.u8(ANDROID_NOISE_REDUCTION_MODE, {ANDROID_NOISE_REDUCTION_MODE_OFF});
    m.i32(ANDROID_SCALER_CROP_REGION, {0, 0, big.w, big.h});
    m.i32(ANDROID_SENSOR_TEST_PATTERN_MODE, {ANDROID_SENSOR_TEST_PATTERN_MODE_OFF});
    m.u8(ANDROID_STATISTICS_FACE_DETECT_MODE, {ANDROID_STATISTICS_FACE_DETECT_MODE_OFF});
    m.u8(ANDROID_STATISTICS_HOT_PIXEL_MAP_MODE, {ANDROID_STATISTICS_HOT_PIXEL_MAP_MODE_OFF});
    uint8_t intent = ANDROID_CONTROL_CAPTURE_INTENT_PREVIEW;
    if (type == RequestTemplate::STILL_CAPTURE) intent = ANDROID_CONTROL_CAPTURE_INTENT_STILL_CAPTURE;
    if (type == RequestTemplate::VIDEO_RECORD) intent = ANDROID_CONTROL_CAPTURE_INTENT_VIDEO_RECORD;
    if (type == RequestTemplate::VIDEO_SNAPSHOT) intent = ANDROID_CONTROL_CAPTURE_INTENT_VIDEO_SNAPSHOT;
    m.u8(ANDROID_CONTROL_CAPTURE_INTENT, {intent});
    return m;
}

/* ---- the connection to VOS ---- */

struct Head {
    uint32_t kind; /* 0 nothing, 1 frame: Y then interleaved chroma, 2 JPEG */
    uint32_t w, h;
    uint32_t crFirst;
    uint32_t bytes;
};

class Link {
    int fd = -1;

public:
    std::vector<uint8_t> data;
    ~Link() { drop(); }

    void drop() {
        if (fd >= 0) close(fd);
        fd = -1;
    }

    bool connect() {
        sockaddr_un a = {};
        a.sun_family = AF_UNIX;
        strcpy(a.sun_path, "/data/local/vos-cam");
        fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
        if (fd < 0) return false;
        if (::connect(fd, reinterpret_cast<sockaddr*>(&a), sizeof a)) {
            LOG("no connection to VOS: %s", strerror(errno));
            drop();
            return false;
        }
        timeval t = {8, 0};
        setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &t, sizeof t);
        return true;
    }

    bool say(const std::string& line) {
        std::string s = line + "\n";
        if (fd < 0 || send(fd, s.data(), s.size(), MSG_NOSIGNAL) != ssize_t(s.size())) {
            drop();
            return false;
        }
        return true;
    }

    /* Asks and takes the answer; kind 0 when there is none */
    Head ask(const std::string& line) {
        Head h = {};
        if (!say(line) || !take(&h, sizeof h) || h.bytes > 64u << 20) {
            drop();
            return {};
        }
        data.resize(h.bytes);
        if (!take(data.data(), h.bytes)) {
            drop();
            return {};
        }
        if (h.kind == 1 && (!h.w || !h.h || size_t(h.w) * h.h * 3 / 2 > h.bytes)) h.kind = 0;
        return h;
    }

private:
    bool take(void* to, size_t n) {
        uint8_t* p = static_cast<uint8_t*>(to);
        while (n) {
            ssize_t r = recv(fd, p, n, 0);
            if (r < 0 && errno == EINTR) continue;
            if (r <= 0) return false;
            p += r;
            n -= size_t(r);
        }
        return true;
    }
};

/* ---- drawing a frame into a buffer ---- */

struct Frame {
    const uint8_t *y, *c; /* null: black */
    int w, h, crFirst;
};

/* For each output column or row the source one, the middle of the source in the output's shape */
static std::vector<int> map_axis(int out, int from, int span) {
    std::vector<int> r(size_t(out), 0);
    for (int i = 0; i < out; i++) r[size_t(i)] = std::min(from + span - 1, from + int((int64_t(i) * 2 + 1) * span / (2 * out)));
    return r;
}

struct Maps {
    int w, h, sw, sh;
    std::vector<int> x, y;
    Maps(int w, int h, const Frame& f) : w(w), h(h), sw(f.w), sh(f.h) {
        int cw = f.w, ch = f.h;
        if (int64_t(cw) * h > int64_t(ch) * w) cw = int(int64_t(ch) * w / h);
        else ch = int(int64_t(cw) * h / w);
        x = map_axis(w, (f.w - cw) / 2, cw);
        y = map_axis(h, (f.h - ch) / 2, ch);
    }
};

static inline uint8_t clamp8(int v) { return v < 0 ? 0 : v > 255 ? 255 : uint8_t(v); }

static void draw_rgba(uint8_t* out, int stride, int w, int h, const Frame& f) {
    if (!f.y) {
        for (int y = 0; y < h; y++) {
            uint32_t* p = reinterpret_cast<uint32_t*>(out + size_t(y) * stride);
            for (int x = 0; x < w; x++) p[x] = 0xff000000u;
        }
        return;
    }
    Maps m(w, h, f);
    const int cb = f.crFirst ? 1 : 0, cr = 1 - cb;
    for (int y = 0; y < h; y++) {
        const uint8_t* ys = f.y + size_t(m.y[size_t(y)]) * f.w;
        const uint8_t* cs = f.c + size_t(m.y[size_t(y)] / 2) * f.w;
        uint8_t* p = out + size_t(y) * stride;
        for (int x = 0; x < w; x++, p += 4) {
            const int sx = m.x[size_t(x)], ci = sx & ~1;
            /* full range BT.601, as Android's cameras deliver */
            const int l = ys[sx] << 10, u = cs[ci + cb] - 128, v = cs[ci + cr] - 128;
            p[0] = clamp8((l + 1436 * v) >> 10);
            p[1] = clamp8((l - 352 * u - 731 * v) >> 10);
            p[2] = clamp8((l + 1815 * u) >> 10);
            p[3] = 255;
        }
    }
}

static void draw_yuv(const AHardwareBuffer_Planes& pl, int w, int h, const Frame& f) {
    uint8_t* yo = static_cast<uint8_t*>(pl.planes[0].data);
    if (!f.y) {
        for (int y = 0; y < h; y++) memset(yo + size_t(y) * pl.planes[0].rowStride, 0, size_t(w));
        for (int k = 1; k < 3; k++)
            for (int y = 0; y < h / 2; y++)
                for (int x = 0; x < w / 2; x++)
                    static_cast<uint8_t*>(pl.planes[k].data)[size_t(y) * pl.planes[k].rowStride + size_t(x) * pl.planes[k].pixelStride] = 128;
        return;
    }
    Maps m(w, h, f);
    const bool same = w == f.w && h == f.h;
    for (int y = 0; y < h; y++) {
        const uint8_t* s = f.y + size_t(m.y[size_t(y)]) * f.w;
        uint8_t* d = yo + size_t(y) * pl.planes[0].rowStride;
        if (same) memcpy(d, s, size_t(w));
        else for (int x = 0; x < w; x++) d[x] = s[m.x[size_t(x)]];
    }
    const int cb = f.crFirst ? 1 : 0;
    for (int y = 0; y < h / 2; y++) {
        const uint8_t* s = f.c + size_t(m.y[size_t(y) * 2] / 2) * f.w;
        uint8_t* u = static_cast<uint8_t*>(pl.planes[1].data) + size_t(y) * pl.planes[1].rowStride;
        uint8_t* v = static_cast<uint8_t*>(pl.planes[2].data) + size_t(y) * pl.planes[2].rowStride;
        const size_t us = pl.planes[1].pixelStride, vs = pl.planes[2].pixelStride;
        for (int x = 0; x < w / 2; x++) {
            const int c = m.x[size_t(x) * 2] & ~1;
            u[size_t(x) * us] = s[c + cb];
            v[size_t(x) * vs] = s[c + 1 - cb];
        }
    }
}

/* ---- an open camera ---- */

struct Job {
    int frame;
    std::vector<StreamBuffer> out;
    Meta settings;
};

static NativeHandle no_handle() { return NativeHandle(); }

class Session : public BnCameraDeviceSession {
    const Phone phone;
    std::shared_ptr<ICameraDeviceCallback> cb;
    Link link;

    std::mutex mu;
    std::condition_variable changed;
    std::deque<Job> jobs;
    bool busy = false, closed = false, flushing = false;
    std::map<int, Stream> streams;
    std::map<std::pair<int, int64_t>, AHardwareBuffer*> buffers;
    Meta last;
    std::string config, told;
    std::thread worker;

public:
    Session(const Phone& p, std::shared_ptr<ICameraDeviceCallback> cb) : phone(p), cb(std::move(cb)) {
        link.connect() && link.say("open " + p.id);
    }
    ~Session() override { stop(); }
    /* After construction: the thread keeps the session alive while it runs a job */
    void start() { worker = std::thread([this] { run(); }); }

    void stop() {
        {
            std::lock_guard<std::mutex> l(mu);
            if (closed) return;
            closed = true;
            flushing = true;
        }
        changed.notify_all();
        if (worker.joinable()) worker.join();
        for (auto& b : buffers) AHardwareBuffer_release(b.second);
        buffers.clear();
        link.drop();
    }

    ScopedAStatus close() override {
        stop();
        return ScopedAStatus::ok();
    }

    ScopedAStatus configureStreams(const StreamConfiguration& in, std::vector<HalStream>* out) override {
        wait_idle();
        std::lock_guard<std::mutex> l(mu);
        if (in.streams.empty()) return fail(Status::ILLEGAL_ARGUMENT);
        Size frame = {0, 0}, still = {0, 0};
        streams.clear();
        out->clear();
        for (const Stream& s : in.streams) {
            HalStream h;
            h.id = s.id;
            h.overrideFormat = s.format;
            h.producerUsage = BufferUsage(int64_t(BufferUsage::CPU_WRITE_OFTEN) | int64_t(BufferUsage::CAMERA_OUTPUT));
            h.consumerUsage = BufferUsage(0);
            h.maxBuffers = 4;
            h.overrideDataSpace = s.dataSpace;
            h.supportOffline = false;
            if (s.streamType != StreamType::OUTPUT) return fail(Status::ILLEGAL_ARGUMENT);
            if (s.format == PixelFormat::BLOB) {
                still = {s.width, s.height};
            } else if (s.format == PixelFormat::IMPLEMENTATION_DEFINED || s.format == PixelFormat::YCBCR_420_888 || s.format == PixelFormat::YV12 || s.format == PixelFormat::RGBA_8888) {
                if (s.format == PixelFormat::IMPLEMENTATION_DEFINED) h.overrideFormat = PixelFormat::RGBA_8888;
                if (int64_t(s.width) * s.height > int64_t(frame.w) * frame.h) frame = {s.width, s.height};
            } else {
                return fail(Status::ILLEGAL_ARGUMENT);
            }
            Stream mine = s;
            mine.format = h.overrideFormat;
            mine.usage = BufferUsage(int64_t(s.usage) | int64_t(h.producerUsage));
            streams[s.id] = mine;
            out->push_back(h);
        }
        for (auto i = buffers.begin(); i != buffers.end();) {
            AHardwareBuffer_release(i->second);
            i = buffers.erase(i);
        }
        if (!frame.w) frame = phone.frames.back();
        if (!still.w) still = {0, 0};
        std::ostringstream c;
        c << "config " << frame.w << ' ' << frame.h << ' ' << still.w << ' ' << still.h << " 30";
        if (c.str() != config) {
            config = c.str();
            link.say(config);
        }
        LOG("camera %s: %s, %zu streams", phone.id.c_str(), config.c_str(), streams.size());
        return ScopedAStatus::ok();
    }

    ScopedAStatus constructDefaultRequestSettings(RequestTemplate type, CameraMetadata* out) override {
        if (type == RequestTemplate::MANUAL || type == RequestTemplate::ZERO_SHUTTER_LAG) return fail(Status::ILLEGAL_ARGUMENT);
        *out = defaults(phone, type).pack();
        return ScopedAStatus::ok();
    }

    ScopedAStatus flush() override {
        {
            std::lock_guard<std::mutex> l(mu);
            flushing = true;
        }
        changed.notify_all();
        wait_idle();
        std::lock_guard<std::mutex> l(mu);
        if (!closed) flushing = false;
        return ScopedAStatus::ok();
    }

    /* Metadata always goes inside the calls: a queue without room says so */
    ScopedAStatus queue(MQDescriptor<int8_t, SynchronizedReadWrite>* out) {
        int fd = int(syscall(__NR_memfd_create, "vos-camera", 1u));
        if (fd < 0 || ftruncate(fd, 4096)) {
            if (fd >= 0) ::close(fd);
            return fail(Status::INTERNAL_ERROR);
        }
        const int64_t part[4][2] = {{0, 8}, {8, 8}, {16, 0}, {24, 4}};
        for (auto& p : part) {
            GrantorDescriptor g;
            g.fdIndex = 0;
            g.offset = int32_t(p[0]);
            g.extent = p[1];
            out->grantors.push_back(g);
        }
        out->handle.fds.emplace_back(ndk::ScopedFileDescriptor(fd));
        out->quantum = 1;
        out->flags = 1; /* synchronized read and write */
        return ScopedAStatus::ok();
    }
    ScopedAStatus getCaptureRequestMetadataQueue(MQDescriptor<int8_t, SynchronizedReadWrite>* out) override { return queue(out); }
    ScopedAStatus getCaptureResultMetadataQueue(MQDescriptor<int8_t, SynchronizedReadWrite>* out) override { return queue(out); }

    ScopedAStatus isReconfigurationRequired(const CameraMetadata&, const CameraMetadata&, bool* out) override {
        *out = false;
        return ScopedAStatus::ok();
    }

    ScopedAStatus processCaptureRequest(const std::vector<CaptureRequest>& in, const std::vector<BufferCache>& gone, int32_t* done) override {
        *done = 0;
        std::unique_lock<std::mutex> l(mu);
        for (const BufferCache& b : gone) {
            auto i = buffers.find({b.streamId, b.bufferId});
            if (i == buffers.end()) continue;
            AHardwareBuffer_release(i->second); /* a job holds its own reference */
            buffers.erase(i);
        }
        for (const CaptureRequest& r : in) {
            changed.wait(l, [&] { return jobs.size() < 4 || closed; });
            if (closed) return fail(Status::INTERNAL_ERROR);
            if (!r.settings.metadata.empty() && !Meta::unpack(r.settings, &last)) return fail(Status::ILLEGAL_ARGUMENT);
            if (last.all.empty() || r.outputBuffers.empty()) return fail(Status::ILLEGAL_ARGUMENT);
            Job j;
            j.frame = r.frameNumber;
            j.settings = last;
            for (const StreamBuffer& b : r.outputBuffers) {
                StreamBuffer mine;
                mine.streamId = b.streamId;
                mine.bufferId = b.bufferId;
                mine.status = BufferStatus::OK;
                if (!b.acquireFence.fds.empty()) mine.acquireFence.fds.push_back(b.acquireFence.fds[0].dup());
                auto s = streams.find(b.streamId);
                if (s == streams.end()) return fail(Status::ILLEGAL_ARGUMENT);
                if (!buffers.count({b.streamId, b.bufferId})) {
                    AHardwareBuffer* hb = import(s->second, b.buffer);
                    if (!hb) return fail(Status::INTERNAL_ERROR);
                    buffers[{b.streamId, b.bufferId}] = hb;
                }
                j.out.push_back(std::move(mine));
            }
            jobs.push_back(std::move(j));
            changed.notify_all();
            ++*done;
        }
        return ScopedAStatus::ok();
    }

    ScopedAStatus signalStreamFlush(const std::vector<int32_t>&, int32_t) override { return ScopedAStatus::ok(); }
    ScopedAStatus switchToOffline(const std::vector<int32_t>&, CameraOfflineSessionInfo*, std::shared_ptr<ICameraOfflineSession>*) override {
        return fail(Status::ILLEGAL_ARGUMENT);
    }
    ScopedAStatus repeatingRequestEnd(int32_t, const std::vector<int32_t>&) override { return ScopedAStatus::ok(); }

private:
    void wait_idle() {
        std::unique_lock<std::mutex> l(mu);
        changed.wait(l, [&] { return closed || (jobs.empty() && !busy); });
    }

    static AHardwareBuffer* import(const Stream& s, const NativeHandle& in) {
        const size_t nf = in.fds.size(), ni = in.ints.size();
        if (!nf && !ni) return nullptr;
        std::vector<int> raw(3 + nf + ni);
        native_handle_t* h = reinterpret_cast<native_handle_t*>(raw.data());
        h->version = sizeof(native_handle_t);
        h->numFds = int(nf);
        h->numInts = int(ni);
        for (size_t i = 0; i < nf; i++) h->data[i] = in.fds[i].get();
        for (size_t i = 0; i < ni; i++) h->data[nf + i] = in.ints[i];
        AHardwareBuffer_Desc d = {};
        const bool blob = s.format == PixelFormat::BLOB;
        d.width = uint32_t(blob ? s.bufferSize : s.width);
        d.height = uint32_t(blob ? 1 : s.height);
        d.layers = 1;
        d.format = uint32_t(s.format);
        d.usage = AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN;
        d.stride = d.width;
        AHardwareBuffer* out = nullptr;
        int r = AHardwareBuffer_createFromHandle(&d, h, 3 /* clone */, &out);
        if (r) LOG("buffer %ux%u format %x refused: %d", d.width, d.height, d.format, r);
        return r ? nullptr : out;
    }

    void run() {
        for (;;) {
            Job j;
            {
                std::unique_lock<std::mutex> l(mu);
                changed.wait(l, [&] { return closed || !jobs.empty(); });
                if (jobs.empty()) return; /* closed, and every job answered */
                j = std::move(jobs.front());
                jobs.pop_front();
                busy = true;
            }
            work(j);
            {
                std::lock_guard<std::mutex> l(mu);
                busy = false;
            }
            changed.notify_all();
        }
    }

    bool dropping() {
        std::lock_guard<std::mutex> l(mu);
        return flushing;
    }

    void tell_settings(const Meta& s) {
        const Size big = phone.stills[0];
        const int mode = s.get<uint8_t>(ANDROID_CONTROL_AE_MODE, 1);
        int flash = 0; /* off, torch, automatic, on */
        if (s.get<uint8_t>(ANDROID_FLASH_MODE, 0) == ANDROID_FLASH_MODE_TORCH) flash = 1;
        else if (mode == ANDROID_CONTROL_AE_MODE_ON_AUTO_FLASH) flash = 2;
        else if (mode == ANDROID_CONTROL_AE_MODE_ON_ALWAYS_FLASH || s.get<uint8_t>(ANDROID_FLASH_MODE, 0) == ANDROID_FLASH_MODE_SINGLE) flash = 3;
        const int crop = std::max(1, s.get<int32_t>(ANDROID_SCALER_CROP_REGION, big.w, 2));
        const float zoom = std::min(MAX_ZOOM, std::max(1.0f, s.get<float>(ANDROID_CONTROL_ZOOM_RATIO, 1) * float(big.w) / float(crop)));
        const std::string line = "set " + std::to_string(flash) + " " + std::to_string(int(zoom * 1000));
        if (line != told && link.say(line)) told = line;
    }

    void work(Job& j) {
        if (dropping()) return give_up(j);
        bool blob = false, picture = false;
        {
            std::lock_guard<std::mutex> l(mu);
            for (auto& b : j.out) (streams[b.streamId].format == PixelFormat::BLOB ? blob : picture) = true;
        }
        tell_settings(j.settings);
        const int64_t asked = now_ns();
        std::vector<uint8_t> frame;
        Frame f = {};
        if (picture || !blob) {
            Head h = link.ask("frame");
            if (h.kind == 1) {
                frame.swap(link.data);
                f = {frame.data(), frame.data() + size_t(h.w) * h.h, int(h.w), int(h.h), int(h.crFirst)};
            } else {
                /* keep a steady rate without the phone's */
                const int64_t rest = 33000000 - (now_ns() - asked);
                if (rest > 0) usleep(useconds_t(rest / 1000));
            }
        }
        const int64_t at = now_ns();
        NotifyMsg shutter;
        ShutterMsg sm;
        sm.frameNumber = j.frame;
        sm.timestamp = at;
        sm.readoutTimestamp = at;
        shutter.set<NotifyMsg::shutter>(sm);
        cb->notify({shutter});

        std::vector<NotifyMsg> errors;
        for (StreamBuffer& b : j.out) {
            if (!b.acquireFence.fds.empty()) {
                pollfd p = {b.acquireFence.fds[0].get(), POLLIN, 0};
                poll(&p, 1, 1000);
                b.acquireFence = no_handle();
            }
            Stream s;
            AHardwareBuffer* hb = nullptr;
            {
                std::lock_guard<std::mutex> l(mu);
                s = clone(streams[b.streamId]);
                auto i = buffers.find({b.streamId, b.bufferId});
                if (i != buffers.end()) AHardwareBuffer_acquire(hb = i->second);
            }
            bool ok = false;
            if (hb) {
                ok = s.format == PixelFormat::BLOB ? still(hb, s, j.settings) : draw(hb, s, f);
                AHardwareBuffer_release(hb);
            }
            if (!ok) {
                b.status = BufferStatus::ERROR;
                errors.push_back(error(j.frame, b.streamId, ErrorCode::ERROR_BUFFER));
            }
        }
        if (!errors.empty()) cb->notify(errors);

        Meta r = j.settings;
        const uint8_t trigger = r.get<uint8_t>(ANDROID_CONTROL_AF_TRIGGER, 0), af = r.get<uint8_t>(ANDROID_CONTROL_AF_MODE, 0);
        if (trigger == ANDROID_CONTROL_AF_TRIGGER_START) locked = true;
        if (trigger == ANDROID_CONTROL_AF_TRIGGER_CANCEL) locked = false;
        r.u8(ANDROID_CONTROL_AF_STATE, {uint8_t(af == ANDROID_CONTROL_AF_MODE_OFF ? ANDROID_CONTROL_AF_STATE_INACTIVE : locked ? ANDROID_CONTROL_AF_STATE_FOCUSED_LOCKED
                : af == ANDROID_CONTROL_AF_MODE_AUTO ? ANDROID_CONTROL_AF_STATE_INACTIVE : ANDROID_CONTROL_AF_STATE_PASSIVE_FOCUSED)});
        r.u8(ANDROID_CONTROL_AE_STATE, {ANDROID_CONTROL_AE_STATE_CONVERGED});
        r.u8(ANDROID_CONTROL_AWB_STATE, {ANDROID_CONTROL_AWB_STATE_CONVERGED});
        r.u8(ANDROID_FLASH_STATE, {uint8_t(!phone.flash ? ANDROID_FLASH_STATE_UNAVAILABLE
                : r.get<uint8_t>(ANDROID_FLASH_MODE, 0) == ANDROID_FLASH_MODE_TORCH ? ANDROID_FLASH_STATE_FIRED : ANDROID_FLASH_STATE_READY)});
        r.u8(ANDROID_LENS_STATE, {ANDROID_LENS_STATE_STATIONARY});
        r.u8(ANDROID_REQUEST_PIPELINE_DEPTH, {4});
        r.i64(ANDROID_SENSOR_TIMESTAMP, {at});
        r.u8(ANDROID_STATISTICS_LENS_SHADING_MAP_MODE, {ANDROID_STATISTICS_LENS_SHADING_MAP_MODE_OFF});
        r.u8(ANDROID_STATISTICS_SCENE_FLICKER, {ANDROID_STATISTICS_SCENE_FLICKER_NONE});
        finish(j, r.pack(), 1);
    }

    bool locked = false;

    static Stream clone(const Stream& s) { return s; }

    static NotifyMsg error(int frame, int stream, ErrorCode code) {
        ErrorMsg e;
        e.frameNumber = frame;
        e.errorStreamId = stream;
        e.errorCode = code;
        NotifyMsg m;
        m.set<NotifyMsg::error>(e);
        return m;
    }

    void finish(Job& j, CameraMetadata meta, int partial) {
        CaptureResult r;
        r.frameNumber = j.frame;
        r.fmqResultSize = 0;
        r.result = std::move(meta);
        r.outputBuffers = std::move(j.out);
        r.inputBuffer.streamId = -1;
        r.inputBuffer.bufferId = 0;
        r.partialResult = partial;
        std::vector<CaptureResult> all;
        all.push_back(std::move(r));
        cb->processCaptureResult(all);
    }

    void give_up(Job& j) {
        cb->notify({error(j.frame, -1, ErrorCode::ERROR_REQUEST)});
        for (StreamBuffer& b : j.out) {
            b.status = BufferStatus::ERROR;
            b.releaseFence = std::move(b.acquireFence);
            b.acquireFence = no_handle();
        }
        finish(j, CameraMetadata(), 0);
    }

    static bool draw(AHardwareBuffer* hb, const Stream& s, const Frame& f) {
        if (s.format == PixelFormat::RGBA_8888) {
            void* p = nullptr;
            int32_t bpp = 0, bps = 0;
            int r = AHardwareBuffer_lockAndGetInfo(hb, AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN, -1, nullptr, &p, &bpp, &bps);
            if (r) r = AHardwareBuffer_lock(hb, AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN, -1, nullptr, &p);
            if (r || !p) return false;
            draw_rgba(static_cast<uint8_t*>(p), bps > 0 ? bps : s.width * 4, s.width, s.height, f);
        } else {
            AHardwareBuffer_Planes pl = {};
            if (AHardwareBuffer_lockPlanes(hb, AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN, -1, nullptr, &pl)) return false;
            if (pl.planeCount == 3) draw_yuv(pl, s.width, s.height, f);
        }
        return AHardwareBuffer_unlock(hb, nullptr) == 0;
    }

    bool still(AHardwareBuffer* hb, const Stream& s, const Meta& m) {
        const Head h = link.ask("still " + std::to_string(m.get<uint8_t>(ANDROID_JPEG_QUALITY, 95)) + " " + std::to_string(m.get<int32_t>(ANDROID_JPEG_ORIENTATION, 0)));
        struct { /* CameraBlob, at the buffer's end */
            int32_t id = 0xff;
            int32_t size = 0;
        } tail;
        if (h.kind != 2 || !h.bytes || size_t(h.bytes) + sizeof tail > size_t(s.bufferSize)) {
            LOG("no photo: kind %u, %u bytes for %d", h.kind, h.bytes, s.bufferSize);
            return false;
        }
        void* p = nullptr;
        if (AHardwareBuffer_lock(hb, AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN, -1, nullptr, &p) || !p) return false;
        tail.size = int32_t(h.bytes);
        memcpy(p, link.data.data(), h.bytes);
        memcpy(static_cast<uint8_t*>(p) + s.bufferSize - sizeof tail, &tail, sizeof tail);
        return AHardwareBuffer_unlock(hb, nullptr) == 0;
    }
};

class Device : public BnCameraDevice {
    const Phone phone;
    std::mutex mu;
    std::weak_ptr<Session> open_;

public:
    explicit Device(const Phone& p) : phone(p) {}

    ScopedAStatus getCameraCharacteristics(CameraMetadata* out) override {
        *out = characteristics(phone).pack();
        return ScopedAStatus::ok();
    }
    ScopedAStatus getPhysicalCameraCharacteristics(const std::string&, CameraMetadata*) override { return fail(Status::ILLEGAL_ARGUMENT); }
    ScopedAStatus getResourceCost(CameraResourceCost* out) override {
        out->resourceCost = 100; /* one camera at a time, as on most phones */
        return ScopedAStatus::ok();
    }
    ScopedAStatus isStreamCombinationSupported(const StreamConfiguration& in, bool* out) override {
        int stills = 0, frames = 0;
        *out = true;
        for (auto& s : in.streams) {
            if (s.streamType != StreamType::OUTPUT) *out = false;
            const bool blob = s.format == PixelFormat::BLOB;
            ++(blob ? stills : frames);
            bool known = false;
            for (Size z : blob ? phone.stills : phone.frames) known = known || (z.w == s.width && z.h == s.height);
            if (!known || !(blob || s.format == PixelFormat::IMPLEMENTATION_DEFINED || s.format == PixelFormat::YCBCR_420_888)) *out = false;
        }
        if (stills > 1 || frames > 3 || in.streams.empty()) *out = false;
        return ScopedAStatus::ok();
    }
    ScopedAStatus open(const std::shared_ptr<ICameraDeviceCallback>& cb, std::shared_ptr<ICameraDeviceSession>* out) override {
        if (!cb) return fail(Status::ILLEGAL_ARGUMENT);
        std::lock_guard<std::mutex> l(mu);
        if (auto old = open_.lock()) old->stop();
        auto s = ndk::SharedRefBase::make<Session>(phone, cb);
        s->start();
        open_ = s;
        *out = s;
        return ScopedAStatus::ok();
    }
    ScopedAStatus openInjectionSession(const std::shared_ptr<ICameraDeviceCallback>&, std::shared_ptr<ICameraInjectionSession>*) override {
        return fail(Status::OPERATION_NOT_SUPPORTED);
    }
    ScopedAStatus setTorchMode(bool) override { return fail(Status::OPERATION_NOT_SUPPORTED); }
    ScopedAStatus turnOnTorchWithStrengthLevel(int32_t) override { return fail(Status::OPERATION_NOT_SUPPORTED); }
    ScopedAStatus getTorchStrengthLevel(int32_t*) override { return fail(Status::OPERATION_NOT_SUPPORTED); }
};

class Provider : public BnCameraProvider {
    std::map<std::string, std::shared_ptr<Device>> devices;

public:
    Provider() {
        int n = 0;
        for (auto& p : phones()) devices["device@1.1/internal/" + std::to_string(n++)] = ndk::SharedRefBase::make<Device>(p);
        LOG("%d cameras", n);
    }
    ScopedAStatus setCallback(const std::shared_ptr<ICameraProviderCallback>&) override { return ScopedAStatus::ok(); }
    ScopedAStatus getVendorTags(std::vector<VendorTagSection>* out) override {
        out->clear();
        return ScopedAStatus::ok();
    }
    ScopedAStatus getCameraIdList(std::vector<std::string>* out) override {
        for (auto& d : devices) out->push_back(d.first);
        return ScopedAStatus::ok();
    }
    ScopedAStatus getCameraDeviceInterface(const std::string& name, std::shared_ptr<ICameraDevice>* out) override {
        auto d = devices.find(name);
        if (d == devices.end()) return fail(Status::ILLEGAL_ARGUMENT);
        *out = d->second;
        return ScopedAStatus::ok();
    }
    ScopedAStatus notifyDeviceStateChange(int64_t) override { return ScopedAStatus::ok(); }
    ScopedAStatus getConcurrentCameraIds(std::vector<ConcurrentCameraIdCombination>* out) override {
        out->clear();
        return ScopedAStatus::ok();
    }
    ScopedAStatus isConcurrentStreamCombinationSupported(const std::vector<CameraIdAndStreamCombination>&, bool* out) override {
        *out = false;
        return ScopedAStatus::ok();
    }
};

int main() {
    signal(SIGPIPE, SIG_IGN);
    ABinderProcess_setThreadPoolMaxThreadCount(6);
    ABinderProcess_startThreadPool();
    auto p = ndk::SharedRefBase::make<Provider>();
    const std::string name = std::string(ICameraProvider::descriptor) + "/internal/0";
    const int r = AServiceManager_addService(p->asBinder().get(), name.c_str());
    LOG("%s: %d", name.c_str(), r);
    if (r) return 1;
    ABinderProcess_joinThreadPool();
    return 1;
}
