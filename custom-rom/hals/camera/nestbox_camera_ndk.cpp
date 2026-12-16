/*
 * nestbox-camera: Standalone NDK AIDL ICameraProvider v1 HAL
 * ("android.hardware.camera.provider.ICameraProvider/internal/0")
 *
 * Bridges Android 13's cameraserver (ICameraProvider / ICameraDevice / ICameraDeviceSession)
 * to NestBox's CameraBridge (NB_CH_CAMERA): host back/front Camera2 passthrough, stream, and test pattern.
 */

#include "../common/nb_aidl_util.h"
#include "../common/nb_hw_client.h"
#include "../common/nb_json.h"
#include "nb_jpeg.h"

#include <android/hardware_buffer.h>
#include <android/log.h>
#include <camera/NdkCameraMetadataTags.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <csignal>
#include <cstdint>
#include <cstring>
#include <dlfcn.h>
#include <mutex>
#include <string>
#include <thread>
#include <time.h>
#include <unistd.h>
#include <unordered_map>
#include <vector>

#define ALOGI(...) __android_log_print(ANDROID_LOG_INFO, "nestbox-camera", __VA_ARGS__)
#define ALOGW(...) __android_log_print(ANDROID_LOG_WARN, "nestbox-camera", __VA_ARGS__)

namespace {

constexpr const char* kProviderDesc = "android.hardware.camera.provider.ICameraProvider";
constexpr const char* kProviderCbDesc = "android.hardware.camera.provider.ICameraProviderCallback";
constexpr const char* kDeviceDesc = "android.hardware.camera.device.ICameraDevice";
constexpr const char* kDeviceCbDesc = "android.hardware.camera.device.ICameraDeviceCallback";
constexpr const char* kSessionDesc = "android.hardware.camera.device.ICameraDeviceSession";

constexpr const char* kProviderHash = "5904a53ea55472ca9b45b731cb148c65d1090ba5";
constexpr const char* kDeviceHash = "ef5889d8da1473ff5dfc481b9ce32a3f173ea048";
constexpr int32_t kCamVersion = 1;

constexpr const char* kCamBackName = "device@1.1/internal/0";
constexpr const char* kCamFrontName = "device@1.1/internal/1";

struct native_handle_t {
    int version;
    int numFds;
    int numInts;
    int data[];
};

extern "C" int AHardwareBuffer_createFromHandle(const AHardwareBuffer_Desc* desc,
                                                const native_handle_t* handle,
                                                int32_t method,
                                                AHardwareBuffer** outBuffer);

using CreateFromHandleFn = int (*)(const AHardwareBuffer_Desc*, const native_handle_t*, int32_t, AHardwareBuffer**);
using LockPlanesFn = int (*)(AHardwareBuffer*, uint64_t, int32_t, const ARect*, AHardwareBuffer_Planes*);
using UnlockFn = int (*)(AHardwareBuffer*, int32_t*);
using ReleaseFn = void (*)(AHardwareBuffer*);

using MetaAllocFn = void* (*)(size_t entry_capacity, size_t data_capacity);
using MetaFreeFn = void (*)(void*);
using MetaAddFn = int (*)(void*, uint32_t tag, const void* data, size_t data_count);
using MetaSortFn = int (*)(void*);
using MetaSizeFn = size_t (*)(const void*);

struct CamMetaApi {
    MetaAllocFn alloc = nullptr;
    MetaFreeFn free_fn = nullptr;
    MetaAddFn add = nullptr;
    MetaSortFn sort = nullptr;
    MetaSizeFn size = nullptr;
    bool loaded = false;
};

CamMetaApi& meta_api() {
    static CamMetaApi api = [] {
        CamMetaApi a;
        void* h = dlopen("libcamera_metadata.so", RTLD_NOW | RTLD_GLOBAL);
        if (h) {
            a.alloc = reinterpret_cast<MetaAllocFn>(dlsym(h, "allocate_camera_metadata"));
            a.free_fn = reinterpret_cast<MetaFreeFn>(dlsym(h, "free_camera_metadata"));
            a.add = reinterpret_cast<MetaAddFn>(dlsym(h, "add_camera_metadata_entry"));
            a.sort = reinterpret_cast<MetaSortFn>(dlsym(h, "sort_camera_metadata"));
            a.size = reinterpret_cast<MetaSizeFn>(dlsym(h, "get_camera_metadata_size"));
            a.loaded = a.alloc && a.free_fn && a.add && a.sort && a.size;
        }
        return a;
    }();
    return api;
}

struct NativeWinApi {
    CreateFromHandleFn create_from_handle = nullptr;
    LockPlanesFn lock_planes = nullptr;
    UnlockFn unlock = nullptr;
    ReleaseFn release = nullptr;
};

NativeWinApi& win_api() {
    static NativeWinApi api = [] {
        NativeWinApi a;
        void* h = dlopen("libnativewindow.so", RTLD_NOW | RTLD_GLOBAL);
        if (h) {
            a.create_from_handle = reinterpret_cast<CreateFromHandleFn>(dlsym(h, "AHardwareBuffer_createFromHandle"));
            a.lock_planes = reinterpret_cast<LockPlanesFn>(dlsym(h, "AHardwareBuffer_lockPlanes"));
            a.unlock = reinterpret_cast<UnlockFn>(dlsym(h, "AHardwareBuffer_unlock"));
            a.release = reinterpret_cast<ReleaseFn>(dlsym(h, "AHardwareBuffer_release"));
        }
        return a;
    }();
    return api;
}

std::vector<uint8_t> build_characteristics_blob(bool is_front) {
    auto& m = meta_api();
    if (!m.loaded) return {};
    void* md = m.alloc(64, 4096);
    if (!md) return {};

    auto add_u8 = [&](uint32_t tag, std::initializer_list<uint8_t> vals) {
        std::vector<uint8_t> v(vals);
        m.add(md, tag, v.data(), v.size());
    };
    auto add_i32 = [&](uint32_t tag, std::initializer_list<int32_t> vals) {
        std::vector<int32_t> v(vals);
        m.add(md, tag, v.data(), v.size());
    };
    auto add_i64 = [&](uint32_t tag, std::initializer_list<int64_t> vals) {
        std::vector<int64_t> v(vals);
        m.add(md, tag, v.data(), v.size());
    };
    auto add_f32 = [&](uint32_t tag, std::initializer_list<float> vals) {
        std::vector<float> v(vals);
        m.add(md, tag, v.data(), v.size());
    };

    const uint8_t facing = is_front ? ACAMERA_LENS_FACING_FRONT : ACAMERA_LENS_FACING_BACK;
    const int32_t orient = is_front ? 270 : 90;
    add_u8(ACAMERA_LENS_FACING, {facing});
    add_i32(ACAMERA_SENSOR_ORIENTATION, {orient});
    add_u8(ACAMERA_FLASH_INFO_AVAILABLE, {0});
    add_u8(ACAMERA_INFO_SUPPORTED_HARDWARE_LEVEL, {ACAMERA_INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED});
    add_u8(ACAMERA_REQUEST_AVAILABLE_CAPABILITIES, {0}); // BACKWARD_COMPATIBLE
    add_i32(ACAMERA_REQUEST_MAX_NUM_OUTPUT_STREAMS, {0, 3, 1});
    add_i32(ACAMERA_REQUEST_PIPELINE_MAX_DEPTH, {4});

    add_u8(ACAMERA_COLOR_CORRECTION_AVAILABLE_ABERRATION_MODES, {0});
    add_u8(ACAMERA_CONTROL_AE_AVAILABLE_ANTIBANDING_MODES, {0, 3});
    add_u8(ACAMERA_CONTROL_AE_AVAILABLE_MODES, {0, 1});
    add_i32(ACAMERA_CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES, {15, 30, 30, 30});
    add_i32(ACAMERA_CONTROL_AE_COMPENSATION_RANGE, {0, 0});
    int32_t step[2] = {0, 1};
    m.add(md, ACAMERA_CONTROL_AE_COMPENSATION_STEP, step, 1);
    add_u8(ACAMERA_CONTROL_AF_AVAILABLE_MODES, {0, 1, 4});
    add_u8(ACAMERA_CONTROL_AVAILABLE_EFFECTS, {0});
    add_u8(ACAMERA_CONTROL_AVAILABLE_SCENE_MODES, {0});
    add_u8(ACAMERA_CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES, {0});
    add_u8(ACAMERA_CONTROL_AWB_AVAILABLE_MODES, {0, 1});
    add_u8(ACAMERA_CONTROL_AVAILABLE_MODES, {0, 1});
    add_i32(ACAMERA_CONTROL_MAX_REGIONS, {0, 0, 0});

    add_i32(ACAMERA_SENSOR_INFO_ACTIVE_ARRAY_SIZE, {0, 0, 1280, 720});
    add_i32(ACAMERA_SENSOR_INFO_PIXEL_ARRAY_SIZE, {1280, 720});
    add_f32(ACAMERA_SENSOR_INFO_PHYSICAL_SIZE, {4.8f, 3.6f});
    add_f32(ACAMERA_LENS_INFO_AVAILABLE_FOCAL_LENGTHS, {3.5f});
    add_f32(ACAMERA_LENS_INFO_AVAILABLE_APERTURES, {2.0f});
    add_f32(ACAMERA_SCALER_AVAILABLE_MAX_DIGITAL_ZOOM, {4.0f});
    add_u8(ACAMERA_SCALER_CROPPING_TYPE, {0});
    add_u8(ACAMERA_STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES, {0});
    add_i32(ACAMERA_STATISTICS_INFO_MAX_FACE_COUNT, {0});
    add_i32(ACAMERA_SYNC_MAX_LATENCY, {0}); // PER_FRAME_CONTROL

    // Stream configurations: format, width, height, output(0)
    // Formats: 35 = YUV_420_888, 34 = IMPLEMENTATION_DEFINED, 33 = BLOB (JPEG)
    add_i32(ACAMERA_SCALER_AVAILABLE_STREAM_CONFIGURATIONS, {
        34, 1280, 720, 0,
        34, 640, 480, 0,
        35, 1280, 720, 0,
        35, 640, 480, 0,
        33, 1280, 720, 0,
        33, 640, 480, 0,
    });
    add_i64(ACAMERA_SCALER_AVAILABLE_MIN_FRAME_DURATIONS, {
        34, 1280, 720, 33333333LL,
        34, 640, 480, 33333333LL,
        35, 1280, 720, 33333333LL,
        35, 640, 480, 33333333LL,
        33, 1280, 720, 33333333LL,
        33, 640, 480, 33333333LL,
    });
    add_i64(ACAMERA_SCALER_AVAILABLE_STALL_DURATIONS, {
        34, 1280, 720, 0LL,
        34, 640, 480, 0LL,
        35, 1280, 720, 0LL,
        35, 640, 480, 0LL,
        33, 1280, 720, 33333333LL,
        33, 640, 480, 33333333LL,
    });
    add_u8(ACAMERA_SENSOR_INFO_TIMESTAMP_SOURCE, {0}); // UNKNOWN (CLOCK_MONOTONIC)
    add_i32(ACAMERA_JPEG_AVAILABLE_THUMBNAIL_SIZES, {0, 0, 320, 240});
    // ANDROID_JPEG_MAX_SIZE = ACAMERA_JPEG_START + 8 (needed by Camera3Device::createStream for BLOB)
    add_i32(static_cast<uint32_t>(ACAMERA_JPEG_START) + 8, {4 * 1024 * 1024});
    m.sort(md);
    const size_t sz = m.size(md);
    std::vector<uint8_t> out(sz);
    std::memcpy(out.data(), md, sz);
    m.free_fn(md);
    return out;
}

std::vector<uint8_t> build_request_settings_blob(int64_t ts_ns = 0, int32_t tmpl = 1) {
    auto& m = meta_api();
    if (!m.loaded) return {};
    void* md = m.alloc(24, 512);
    if (!md) return {};
    uint8_t one = 1;
    uint8_t af = 4;
    uint8_t intent = (tmpl == 3) ? 3 : (tmpl == 2) ? 2 : (tmpl == 4) ? 4 : 1;
    int32_t fps_range[2] = {30, 30};
    m.add(md, ACAMERA_CONTROL_MODE, &one, 1);
    m.add(md, ACAMERA_CONTROL_CAPTURE_INTENT, &intent, 1);
    m.add(md, ACAMERA_CONTROL_AE_MODE, &one, 1);
    m.add(md, ACAMERA_CONTROL_AE_TARGET_FPS_RANGE, fps_range, 2);
    m.add(md, ACAMERA_CONTROL_AF_MODE, &af, 1);
    m.add(md, ACAMERA_CONTROL_AWB_MODE, &one, 1);
    if (ts_ns > 0) {
        m.add(md, ACAMERA_SENSOR_TIMESTAMP, &ts_ns, 1);
    }
    m.sort(md);
    const size_t sz = m.size(md);
    std::vector<uint8_t> out(sz);
    std::memcpy(out.data(), md, sz);
    m.free_fn(md);
    return out;
}

binder_status_t write_camera_metadata(AParcel* out, const std::vector<uint8_t>& blob) {
    return nestbox::aidl::write_parcelable(out, [&blob](AParcel* p) {
        return AParcel_writeByteArray(p, reinterpret_cast<const int8_t*>(blob.data()),
                                      static_cast<int32_t>(blob.size()));
    });
}

binder_status_t write_empty_native_handle(AParcel* out) {
    return nestbox::aidl::write_parcelable(out, [](AParcel* p) {
        binder_status_t st = AParcel_writeInt32(p, 0); // fds count
        if (st == STATUS_OK) st = AParcel_writeInt32(p, 0); // ints count
        return st;
    });
}

struct CachedNativeHandle {
    std::vector<int> fds;
    std::vector<int32_t> ints;
    CachedNativeHandle() = default;
    CachedNativeHandle(const CachedNativeHandle&) = delete;
    CachedNativeHandle& operator=(const CachedNativeHandle&) = delete;
    CachedNativeHandle(CachedNativeHandle&& o) noexcept : fds(std::move(o.fds)), ints(std::move(o.ints)) {
        o.fds.clear();
    }
    CachedNativeHandle& operator=(CachedNativeHandle&& o) noexcept {
        if (this != &o) {
            close_fds();
            fds = std::move(o.fds);
            ints = std::move(o.ints);
            o.fds.clear();
        }
        return *this;
    }
    ~CachedNativeHandle() { close_fds(); }
    void close_fds() {
        for (int fd : fds) {
            if (fd >= 0) close(fd);
        }
        fds.clear();
        ints.clear();
    }
};

bool read_native_handle(const AParcel* in, CachedNativeHandle* out_nh) {
    const int32_t start = AParcel_getDataPosition(in);
    int32_t psize = 0;
    if (AParcel_readInt32(in, &psize) != STATUS_OK || psize < 4) return false;
    int32_t nfds = 0;
    if (AParcel_readInt32(in, &nfds) == STATUS_OK && nfds > 0 && nfds <= 32) {
        for (int32_t i = 0; i < nfds; ++i) {
            int fd = -1;
            if (AParcel_readParcelFileDescriptor(in, &fd) == STATUS_OK) {
                if (out_nh) out_nh->fds.push_back(fd);
                else if (fd >= 0) close(fd);
            }
        }
    }
    int32_t nints = 0;
    if (AParcel_readInt32(in, &nints) == STATUS_OK && nints > 0 && nints <= 128) {
        for (int32_t i = 0; i < nints; ++i) {
            int32_t v = 0;
            AParcel_readInt32(in, &v);
            if (out_nh) out_nh->ints.push_back(v);
        }
    }
    AParcel_setDataPosition(in, start + psize);
    return true;
}

struct ConfiguredStream {
    int32_t id = 0;
    int32_t width = 1280;
    int32_t height = 720;
    int32_t format = 35;
    int64_t usage = 0;
    int32_t data_space = 0;
};

struct SessionState {
    std::string cam_id;
    AIBinder* cb = nullptr;
    std::mutex mu;
    nestbox::hw::Client hw;
    std::unordered_map<int32_t, ConfiguredStream> streams;
    std::unordered_map<int64_t, CachedNativeHandle> buf_cache;
    int32_t active_w = 1280;
    int32_t active_h = 720;
};

struct DeviceState {
    std::string cam_id;
    bool is_front = false;
};

AIBinder_Class* g_provider_cls = nullptr;
AIBinder_Class* g_provider_cb_cls = nullptr;
AIBinder_Class* g_device_cls = nullptr;
AIBinder_Class* g_device_cb_cls = nullptr;
AIBinder_Class* g_session_cls = nullptr;
AIBinder* g_provider_cb = nullptr;
std::mutex g_provider_mu;

struct VineCbHandle {
    int version, numFds, numInts;
    int32_t bufferFd, refcountFd;
    uint32_t pad;
    uint64_t usage;
    uint64_t mmapedOffset;
    uint64_t bufferPtr64;
    uint32_t magic;
    uint32_t hostHandle;
    uint32_t format;
    uint32_t drmformat;
    uint32_t mmapedSize;
    uint32_t bufferSize;
    uint32_t externalMetadataOffset;
    uint32_t stride;
    uint32_t lockState;
    uint32_t pad2;
};

struct GrallocYcbcr {
    void* y;
    void* cb;
    void* cr;
    size_t ystride;
    size_t cstride;
    size_t chroma_step;
    uint32_t reserved[8];
};

struct NbHwModule {
    uint32_t tag;
    uint16_t module_api_version;
    uint16_t hal_api_version;
    const char* id;
    const char* name;
    const char* author;
    void* methods;
    void* dso;
    uint64_t reserved[32 - 7];
};

struct GrallocModule {
    NbHwModule common;
    int (*registerBuffer)(const GrallocModule*, const void*);
    int (*unregisterBuffer)(const GrallocModule*, const void*);
    int (*lock)(const GrallocModule*, const void*, int, int, int, int, int, void**);
    int (*unlock)(const GrallocModule*, const void*);
    int (*perform)(const GrallocModule*, int, ...);
    int (*lock_ycbcr)(const GrallocModule*, const void*, int, int, int, int, int, GrallocYcbcr*);
};

const GrallocModule* gralloc_api() {
    static const GrallocModule* mod = []() -> const GrallocModule* {
        static const char* const kPaths[] = {
            "/vendor/lib64/hw/gralloc.vine.so",
            "/vendor/lib64/hw/gralloc.default.so",
        };
        for (const char* path : kPaths) {
            void* h = dlopen(path, RTLD_NOW | RTLD_LOCAL);
            if (!h) continue;
            const auto* m = reinterpret_cast<const GrallocModule*>(dlsym(h, "HMI"));
            if (m) {
                ALOGI("loaded gralloc module from %s (%s)", path, m->common.name ? m->common.name : "?");
                return m;
            }
        }
        ALOGW("failed to open gralloc.vine.so or gralloc.default.so");
        return nullptr;
    }();
    return mod;
}

inline uint8_t clamp_u8(int v) {
    return static_cast<uint8_t>(v < 0 ? 0 : (v > 255 ? 255 : v));
}

void write_nv21_rgba(uint8_t* dst, uint32_t dst_stride_px, int32_t w, int32_t h,
                     const uint8_t* nv21, int32_t fw, int32_t fh) {
    const uint8_t* src_y = nv21;
    const uint8_t* src_vu = nv21 + static_cast<size_t>(fw) * fh;
    for (int32_t r = 0; r < h; ++r) {
        const int32_t sr = (r * fh) / h;
        const int32_t uvr = sr / 2;
        uint8_t* row = dst + static_cast<size_t>(r) * dst_stride_px * 4;
        for (int32_t c = 0; c < w; ++c) {
            const int32_t sc = (c * fw) / w;
            const int32_t uvc = sc / 2;
            const int y = static_cast<int>(src_y[sr * fw + sc]) - 16;
            const size_t uv_idx = static_cast<size_t>(uvr * (fw / 2) + uvc) * 2;
            const int v = static_cast<int>(src_vu[uv_idx]) - 128;
            const int u = static_cast<int>(src_vu[uv_idx + 1]) - 128;
            const int y1192 = 1192 * (y < 0 ? 0 : y);
            const int cr = (y1192 + 1634 * v) >> 10;
            const int cg = (y1192 - 833 * v - 400 * u) >> 10;
            const int cb = (y1192 + 2066 * u) >> 10;
            row[c * 4 + 0] = clamp_u8(cr);
            row[c * 4 + 1] = clamp_u8(cg);
            row[c * 4 + 2] = clamp_u8(cb);
            row[c * 4 + 3] = 255;
        }
    }
}

void copy_nv21_to_planes(uint8_t* y_dst, uint32_t y_stride, uint32_t y_pstep,
                         uint8_t* u_dst, uint32_t u_stride, uint32_t u_pstep,
                         uint8_t* v_dst, uint32_t v_stride, uint32_t v_pstep,
                         int32_t w, int32_t h,
                         const uint8_t* nv21, int32_t fw, int32_t fh) {
    const uint8_t* src_y = nv21;
    const uint8_t* src_vu = nv21 + static_cast<size_t>(fw) * fh;
    for (int32_t r = 0; r < h; ++r) {
        const int32_t sr = (r * fh) / h;
        uint8_t* row = y_dst + r * y_stride;
        if (w == fw && y_pstep == 1) {
            std::memcpy(row, src_y + sr * fw, static_cast<size_t>(w));
        } else {
            for (int32_t c = 0; c < w; ++c) {
                const int32_t sc = (c * fw) / w;
                row[c * y_pstep] = src_y[sr * fw + sc];
            }
        }
    }
    const int32_t ch = h / 2;
    const int32_t cw = w / 2;
    for (int32_t r = 0; r < ch; ++r) {
        const int32_t sr = (r * (fh / 2)) / ch;
        uint8_t* ur = u_dst + r * u_stride;
        uint8_t* vr = v_dst + r * v_stride;
        for (int32_t c = 0; c < cw; ++c) {
            const int32_t sc = (c * (fw / 2)) / cw;
            const size_t uv_idx = static_cast<size_t>(sr * (fw / 2) + sc) * 2;
            vr[c * v_pstep] = src_vu[uv_idx];
            ur[c * u_pstep] = src_vu[uv_idx + 1];
        }
    }
}

void write_nv21_to_buffer(const CachedNativeHandle& nh, const ConfiguredStream& cs,
                          const uint8_t* nv21, int32_t fw, int32_t fh, bool log_diag) {
    if (nh.fds.empty()) return;

    const size_t nh_bytes = sizeof(native_handle_t) + (nh.fds.size() + nh.ints.size()) * sizeof(int);
    std::vector<uint8_t> raw(nh_bytes);
    auto* handle = reinterpret_cast<native_handle_t*>(raw.data());
    handle->version = sizeof(native_handle_t);
    handle->numFds = static_cast<int>(nh.fds.size());
    handle->numInts = static_cast<int>(nh.ints.size());
    for (size_t i = 0; i < nh.fds.size(); ++i) handle->data[i] = nh.fds[i];
    for (size_t i = 0; i < nh.ints.size(); ++i) handle->data[nh.fds.size() + i] = nh.ints[i];

    const int32_t w = cs.width;
    const int32_t h = cs.height;
    uint32_t buf_fmt = (cs.format == 34 || cs.format == 35) ? 35u : static_cast<uint32_t>(cs.format);
    uint32_t buf_stride = static_cast<uint32_t>(w);
    uint64_t buf_usage = static_cast<uint64_t>(cs.usage) |
                         AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN |
                         AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE;
    bool is_vine_cb = false;
    uint32_t cb_alloc_w = 0;
    uint32_t cb_alloc_h = 0;
    uint32_t cb_buf_size = 0;
    if (nh.fds.size() == 2 && nh.ints.size() == 17) {
        const auto* vcb = reinterpret_cast<const VineCbHandle*>(raw.data());
        if (vcb->magic == 0xABFABF05u) {
            is_vine_cb = true;
            if (vcb->format != 0) buf_fmt = vcb->format;
            if (vcb->stride != 0) buf_stride = vcb->stride;
            if (vcb->usage != 0) buf_usage = vcb->usage;
            cb_alloc_w = static_cast<uint32_t>(vcb->mmapedOffset & 0xFFFFFFFFULL);
            cb_alloc_h = static_cast<uint32_t>(vcb->mmapedOffset >> 32);
            cb_buf_size = vcb->bufferSize;
        }
    }

    auto write_jpeg_blob = [&](uint8_t* dst, size_t max_bytes) -> bool {
        struct Camera3JpegBlob {
            uint16_t jpeg_blob_id;
            uint32_t jpeg_size;
        };
        if (!dst || max_bytes <= sizeof(Camera3JpegBlob)) return false;
        std::vector<uint8_t> jpeg;
        int quality = 88;
        while (quality >= 30) {
            if (!nestbox::cam::encode_nv21_to_jpeg(nv21, fw, fh, w, h, quality, jpeg)) return false;
            if (jpeg.size() + sizeof(Camera3JpegBlob) <= max_bytes) break;
            quality -= 20;
        }
        if (jpeg.size() + sizeof(Camera3JpegBlob) > max_bytes) return false;
        std::memcpy(dst, jpeg.data(), jpeg.size());
        Camera3JpegBlob trailer{};
        trailer.jpeg_blob_id = 0x00FF;
        trailer.jpeg_size = static_cast<uint32_t>(jpeg.size());
        std::memcpy(dst + max_bytes - sizeof(Camera3JpegBlob), &trailer, sizeof(trailer));
        ALOGI("encoded JPEG %dx%d size=%zu/%zu q=%d", w, h, jpeg.size(), max_bytes, quality);
        return true;
    };

    // 1. Direct Wayondroid gralloc.default.so path when cb_handle matches Vine/gfxstream
    if (is_vine_cb) {
        if (const GrallocModule* gm = gralloc_api()) {
            const int reg_rc = gm->registerBuffer ? gm->registerBuffer(gm, handle) : 0;
            if (reg_rc == 0) {
                const int lock_usage = 0x30; // GRALLOC_USAGE_SW_WRITE_OFTEN
                bool wrote = false;
                if (buf_fmt == 33 /* HAL_PIXEL_FORMAT_BLOB */) {
                    const size_t logical_sz = (cb_alloc_w > 0 && cb_alloc_h > 0)
                                                  ? static_cast<size_t>(cb_alloc_w) * cb_alloc_h
                                                  : static_cast<size_t>(cb_buf_size);
                    const size_t max_bytes = (cb_buf_size > 0)
                                                 ? std::min(logical_sz, static_cast<size_t>(cb_buf_size))
                                                 : logical_sz;
                    const int lw = cb_alloc_w > 0 ? static_cast<int>(cb_alloc_w) : static_cast<int>(max_bytes);
                    const int lh = cb_alloc_h > 0 ? static_cast<int>(cb_alloc_h) : 1;
                    void* vaddr = nullptr;
                    const int lk_rc = gm->lock ? gm->lock(gm, handle, lock_usage, 0, 0, lw, lh, &vaddr) : -1;
                    if (lk_rc == 0 && vaddr) {
                        wrote = write_jpeg_blob(static_cast<uint8_t*>(vaddr), max_bytes);
                    } else if (log_diag) {
                        ALOGW("gralloc lock blob failed rc=%d sz=%zu", lk_rc, max_bytes);
                    }
                } else if (buf_fmt == 35 || buf_fmt == 0x32315659 /* YV12 */) {
                    if (gm->lock_ycbcr) {
                        GrallocYcbcr ycbcr{};
                        const int ly_rc = gm->lock_ycbcr(gm, handle, lock_usage, 0, 0, w, h, &ycbcr);
                        if (ly_rc == 0 && ycbcr.y && ycbcr.cb && ycbcr.cr) {
                            copy_nv21_to_planes(
                                static_cast<uint8_t*>(ycbcr.y), static_cast<uint32_t>(ycbcr.ystride), 1,
                                static_cast<uint8_t*>(ycbcr.cb), static_cast<uint32_t>(ycbcr.cstride),
                                static_cast<uint32_t>(ycbcr.chroma_step),
                                static_cast<uint8_t*>(ycbcr.cr), static_cast<uint32_t>(ycbcr.cstride),
                                static_cast<uint32_t>(ycbcr.chroma_step),
                                w, h, nv21, fw, fh);
                            wrote = true;
                        } else if (log_diag) {
                            ALOGW("gralloc lock_ycbcr failed rc=%d", ly_rc);
                        }
                    }
                } else if (buf_fmt == 1 || buf_fmt == 2) {
                    void* vaddr = nullptr;
                    const int lk_rc = gm->lock ? gm->lock(gm, handle, lock_usage, 0, 0, w, h, &vaddr) : -1;
                    if (lk_rc == 0 && vaddr) {
                        write_nv21_rgba(static_cast<uint8_t*>(vaddr), buf_stride, w, h, nv21, fw, fh);
                        wrote = true;
                    } else if (log_diag) {
                        ALOGW("gralloc lock rgba failed rc=%d", lk_rc);
                    }
                }
                if (wrote && gm->unlock) gm->unlock(gm, handle);
                if (gm->unregisterBuffer) gm->unregisterBuffer(gm, handle);
                if (wrote) return;
            } else if (log_diag) {
                ALOGW("gralloc registerBuffer failed rc=%d", reg_rc);
            }
        }
    }

    // 2. Standard AHardwareBuffer fallback (with populated stride + usage)
    auto& win = win_api();
    if (!win.create_from_handle || !win.lock_planes || !win.unlock || !win.release) return;

    AHardwareBuffer_Desc desc{};
    desc.width = static_cast<uint32_t>(w);
    desc.height = static_cast<uint32_t>(h);
    desc.layers = 1;
    desc.format = (buf_fmt == 34 || buf_fmt == 35) ? AHARDWAREBUFFER_FORMAT_Y8Cb8Cr8_420 : buf_fmt;
    desc.usage = buf_usage;
    desc.stride = buf_stride;

    AHardwareBuffer* ahb = nullptr;
    const int cfh_rc = win.create_from_handle(&desc, handle, 1, &ahb);
    if (cfh_rc != 0 || !ahb) {
        if (log_diag) {
            ALOGW("create_from_handle failed rc=%d w=%d h=%d fmt=%u stride=%u usage=0x%llx",
                  cfh_rc, w, h, desc.format, desc.stride, static_cast<unsigned long long>(desc.usage));
        }
        return;
    }

    AHardwareBuffer_Planes planes{};
    const int lp_rc = win.lock_planes(ahb, AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN, -1, nullptr, &planes);
    if (lp_rc == 0 && planes.planeCount >= 3) {
        copy_nv21_to_planes(
            static_cast<uint8_t*>(planes.planes[0].data), planes.planes[0].rowStride, planes.planes[0].pixelStride,
            static_cast<uint8_t*>(planes.planes[1].data), planes.planes[1].rowStride, planes.planes[1].pixelStride,
            static_cast<uint8_t*>(planes.planes[2].data), planes.planes[2].rowStride, planes.planes[2].pixelStride,
            w, h, nv21, fw, fh);
        win.unlock(ahb, nullptr);
    } else if (log_diag) {
        ALOGW("lock_planes failed rc=%d planes=%u w=%d h=%d fmt=%u",
              lp_rc, planes.planeCount, w, h, desc.format);
    }
    win.release(ahb);
}

void emit_shutter_and_result(SessionState* st, int32_t frame_num, int64_t ts_ns,
                            const std::vector<std::pair<int32_t, int64_t>>& out_bufs) {
    if (!st->cb) return;
    AIBinder_associateClass(st->cb, g_device_cb_cls);

    // 1. ICameraDeviceCallback::notify(NotifyMsg[]) - TX 1
    {
        AParcel* in = nullptr;
        AParcel* out = nullptr;
        if (AIBinder_prepareTransaction(st->cb, &in) == STATUS_OK) {
            AParcel_writeInt32(in, 1); // count
            AParcel_writeInt32(in, 1); // non-null element
            AParcel_writeInt32(in, 1); // NotifyMsg tag: 1 = shutter
            AParcel_writeInt32(in, 1); // non-null ShutterMsg parcelable
            nestbox::aidl::write_parcelable(in, [frame_num, ts_ns](AParcel* p) {
                binder_status_t r = AParcel_writeInt32(p, frame_num);
                if (r == STATUS_OK) r = AParcel_writeInt64(p, ts_ns);
                if (r == STATUS_OK) r = AParcel_writeInt64(p, ts_ns);
                return r;
            });
            AIBinder_transact(st->cb, 1, &in, &out, 0);
            if (out) AParcel_delete(out);
        }
    }

    // 2. ICameraDeviceCallback::processCaptureResult(CaptureResult[]) - TX 2
    {
        AParcel* in = nullptr;
        AParcel* out = nullptr;
        if (AIBinder_prepareTransaction(st->cb, &in) == STATUS_OK) {
            const std::vector<uint8_t> res_meta = build_request_settings_blob(ts_ns);
            AParcel_writeInt32(in, 1); // results count
            AParcel_writeInt32(in, 1); // non-null CaptureResult
            nestbox::aidl::write_parcelable(in, [&](AParcel* p) {
                binder_status_t r = AParcel_writeInt32(p, frame_num);
                if (r == STATUS_OK) r = AParcel_writeInt64(p, 0); // fmqResultSize
                if (r == STATUS_OK) r = AParcel_writeInt32(p, 1); // result metadata non-null
                if (r == STATUS_OK) r = write_camera_metadata(p, res_meta);
                // outputBuffers[]
                if (r == STATUS_OK) r = AParcel_writeInt32(p, static_cast<int32_t>(out_bufs.size()));
                for (const auto& [sid, bid] : out_bufs) {
                    if (r != STATUS_OK) break;
                    r = AParcel_writeInt32(p, 1);
                    if (r == STATUS_OK) {
                        r = nestbox::aidl::write_parcelable(p, [sid = sid, bid = bid](AParcel* sb) {
                            binder_status_t sr = AParcel_writeInt32(sb, sid);
                            if (sr == STATUS_OK) sr = AParcel_writeInt64(sb, bid);
                            if (sr == STATUS_OK) sr = AParcel_writeInt32(sb, 1);
                            if (sr == STATUS_OK) sr = write_empty_native_handle(sb); // buffer
                            if (sr == STATUS_OK) sr = AParcel_writeInt32(sb, 0);    // status OK
                            if (sr == STATUS_OK) sr = AParcel_writeInt32(sb, 1);
                            if (sr == STATUS_OK) sr = write_empty_native_handle(sb); // acquireFence
                            if (sr == STATUS_OK) sr = AParcel_writeInt32(sb, 1);
                            if (sr == STATUS_OK) sr = write_empty_native_handle(sb); // releaseFence
                            return sr;
                        });
                    }
                }
                // inputBuffer (streamId = -1)
                if (r == STATUS_OK) r = AParcel_writeInt32(p, 1);
                if (r == STATUS_OK) {
                    r = nestbox::aidl::write_parcelable(p, [](AParcel* sb) {
                        binder_status_t sr = AParcel_writeInt32(sb, -1);
                        if (sr == STATUS_OK) sr = AParcel_writeInt64(sb, 0);
                        if (sr == STATUS_OK) sr = AParcel_writeInt32(sb, 1);
                        if (sr == STATUS_OK) sr = write_empty_native_handle(sb);
                        if (sr == STATUS_OK) sr = AParcel_writeInt32(sb, 0);
                        if (sr == STATUS_OK) sr = AParcel_writeInt32(sb, 1);
                        if (sr == STATUS_OK) sr = write_empty_native_handle(sb);
                        if (sr == STATUS_OK) sr = AParcel_writeInt32(sb, 1);
                        if (sr == STATUS_OK) sr = write_empty_native_handle(sb);
                        return sr;
                    });
                }
                if (r == STATUS_OK) r = AParcel_writeInt32(p, 1); // partialResult = 1
                if (r == STATUS_OK) r = AParcel_writeInt32(p, 0); // physicalCameraMetadata[] empty
                return r;
            });
            AIBinder_transact(st->cb, 2, &in, &out, 0);
            if (out) AParcel_delete(out);
        }
    }
}

void* session_on_create(void* args) { return args; }
void session_on_destroy(void* p) {
    auto* st = static_cast<SessionState*>(p);
    if (st) {
        if (st->cb) AIBinder_decStrong(st->cb);
        delete st;
    }
}

binder_status_t session_on_transact(AIBinder* b, transaction_code_t code, const AParcel* in, AParcel* out) {
    binder_status_t meta_st = STATUS_OK;
    if (nestbox::aidl::handle_meta_tx(code, out, kCamVersion, kDeviceHash, meta_st)) return meta_st;
    auto* st = static_cast<SessionState*>(AIBinder_getUserData(b));
    if (!st) return STATUS_BAD_VALUE;

    switch (code) {
        case 1: { // close
            std::lock_guard<std::mutex> lock(st->mu);
            st->hw.send(NB_CH_CAMERA, NB_OP_CAM_CLOSE, "{\"id\":\"" + st->cam_id + "\"}");
            st->buf_cache.clear();
            st->streams.clear();
            return nestbox::aidl::write_ok(out);
        }
        case 2: { // configureStreams
            std::lock_guard<std::mutex> lock(st->mu);
            int32_t cfg_nonnull = 0, cfg_psize = 0, n_streams = 0;
            AParcel_readInt32(in, &cfg_nonnull);
            if (!cfg_nonnull) return nestbox::aidl::write_ok(out);
            AParcel_readInt32(in, &cfg_psize);
            AParcel_readInt32(in, &n_streams);
            st->streams.clear();
            st->buf_cache.clear();
            st->active_w = 0;
            st->active_h = 0;
            std::vector<ConfiguredStream> list;
            for (int32_t i = 0; i < n_streams && i < 16; ++i) {
                int32_t non_null = 0;
                AParcel_readInt32(in, &non_null);
                if (!non_null) continue;
                const int32_t ss = AParcel_getDataPosition(in);
                int32_t sp = 0;
                AParcel_readInt32(in, &sp);
                ConfiguredStream cs;
                int32_t stype = 0;
                AParcel_readInt32(in, &cs.id);
                AParcel_readInt32(in, &stype);
                AParcel_readInt32(in, &cs.width);
                AParcel_readInt32(in, &cs.height);
                AParcel_readInt32(in, &cs.format);
                AParcel_readInt64(in, &cs.usage);
                AParcel_readInt32(in, &cs.data_space);
                AParcel_setDataPosition(in, ss + sp);
                st->streams[cs.id] = cs;
                list.push_back(cs);
                st->active_w = std::max(st->active_w, cs.width);
                st->active_h = std::max(st->active_h, cs.height);
            }
            if (st->active_w <= 0 || st->active_h <= 0) {
                st->active_w = 1280;
                st->active_h = 720;
            }
            if (!st->hw.is_connected()) st->hw.connect("camera");
            st->hw.send(NB_CH_CAMERA, NB_OP_CAM_OPEN,
                        "{\"id\":\"" + st->cam_id + "\",\"width\":" + std::to_string(st->active_w) +
                            ",\"height\":" + std::to_string(st->active_h) + ",\"fps\":30}");

            binder_status_t r = nestbox::aidl::write_ok(out);
            if (r == STATUS_OK) r = AParcel_writeInt32(out, static_cast<int32_t>(list.size()));
            for (const auto& cs : list) {
                if (r != STATUS_OK) break;
                r = AParcel_writeInt32(out, 1);
                if (r == STATUS_OK) {
                    const int32_t ovr_fmt = (cs.format == 34 || cs.format == 35) ? 35 : cs.format;
                    const int64_t ovr_usage = (cs.format == 33)
                                                  ? (AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN | AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN)
                                                  : (AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN | AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE);
                    r = nestbox::aidl::write_parcelable(out, [&cs, ovr_fmt, ovr_usage](AParcel* p) {
                        binder_status_t hr = AParcel_writeInt32(p, cs.id);
                        if (hr == STATUS_OK) hr = AParcel_writeInt32(p, ovr_fmt);
                        if (hr == STATUS_OK) hr = AParcel_writeInt64(p, ovr_usage);
                        if (hr == STATUS_OK) hr = AParcel_writeInt64(p, 0);
                        if (hr == STATUS_OK) hr = AParcel_writeInt32(p, 4); // maxBuffers
                        if (hr == STATUS_OK) hr = AParcel_writeInt32(p, cs.data_space); // overrideDataSpace (unchanged)
                        if (hr == STATUS_OK) hr = nestbox::aidl::write_str(p, "");
                        if (hr == STATUS_OK) hr = AParcel_writeBool(p, false);
                        return hr;
                    });
                }
            }
            return r;
        }
        case 3: { // constructDefaultRequestSettings
            int32_t tmpl = 1;
            AParcel_readInt32(in, &tmpl);
            const std::vector<uint8_t> def_blob = build_request_settings_blob(0, tmpl);
            binder_status_t r = nestbox::aidl::write_ok(out);
            if (r == STATUS_OK) r = AParcel_writeInt32(out, 1);
            if (r == STATUS_OK) r = write_camera_metadata(out, def_blob);
            return r;
        }
        case 4: // flush
            return nestbox::aidl::write_ok(out);
        case 5: // getCaptureRequestMetadataQueue
        case 6: { // getCaptureResultMetadataQueue
            binder_status_t r = nestbox::aidl::write_ok(out);
            if (r == STATUS_OK) r = AParcel_writeInt32(out, 1);
            if (r == STATUS_OK) {
                r = nestbox::aidl::write_parcelable(out, [](AParcel* p) {
                    binder_status_t qr = AParcel_writeInt32(p, 0); // grantors[]
                    if (qr == STATUS_OK) qr = AParcel_writeInt32(p, 1); // non-null empty NativeHandle (FMQ unused)
                    if (qr == STATUS_OK) {
                        qr = nestbox::aidl::write_parcelable(p, [](AParcel* nh) {
                            binder_status_t nr = AParcel_writeInt32(nh, 0); // fds[]
                            if (nr == STATUS_OK) nr = AParcel_writeInt32(nh, 0); // ints[]
                            return nr;
                        });
                    }
                    if (qr == STATUS_OK) qr = AParcel_writeInt32(p, 1); // quantum
                    if (qr == STATUS_OK) qr = AParcel_writeInt32(p, 0); // flags
                    return qr;
                });
            }
            return r;
        }
        case 7: { // isReconfigurationRequired
            binder_status_t r = nestbox::aidl::write_ok(out);
            if (r == STATUS_OK) r = AParcel_writeBool(out, false);
            return r;
        }
        case 8: { // processCaptureRequest
            std::lock_guard<std::mutex> lock(st->mu);
            int32_t n_req = 0;
            AParcel_readInt32(in, &n_req);
            int32_t processed = 0;

            struct PendingReq {
                int32_t frame_num;
                std::vector<std::pair<int32_t, int64_t>> out_bufs;
            };
            std::vector<PendingReq> pendings;

            for (int32_t i = 0; i < n_req && i < 16; ++i) {
                int32_t nn = 0;
                AParcel_readInt32(in, &nn);
                if (!nn) continue;
                const int32_t rstart = AParcel_getDataPosition(in);
                int32_t rpsize = 0;
                AParcel_readInt32(in, &rpsize);
                PendingReq pr{};
                int64_t fmq_sz = 0;
                AParcel_readInt32(in, &pr.frame_num);
                AParcel_readInt64(in, &fmq_sz);
                // settings (CameraMetadata)
                int32_t has_meta = 0;
                if (AParcel_readInt32(in, &has_meta) == STATUS_OK && has_meta) {
                    const int32_t ms = AParcel_getDataPosition(in);
                    int32_t mp = 0;
                    AParcel_readInt32(in, &mp);
                    AParcel_setDataPosition(in, ms + mp);
                }
                // inputBuffer (StreamBuffer)
                int32_t has_inbuf = 0;
                if (AParcel_readInt32(in, &has_inbuf) == STATUS_OK && has_inbuf) {
                    const int32_t bs = AParcel_getDataPosition(in);
                    int32_t bp = 0;
                    AParcel_readInt32(in, &bp);
                    AParcel_setDataPosition(in, bs + bp);
                }
                int32_t iw = 0, ih = 0;
                AParcel_readInt32(in, &iw);
                AParcel_readInt32(in, &ih);

                // outputBuffers[]
                int32_t n_out = 0;
                AParcel_readInt32(in, &n_out);
                for (int32_t j = 0; j < n_out && j < 8; ++j) {
                    int32_t bnn = 0;
                    AParcel_readInt32(in, &bnn);
                    if (!bnn) continue;
                    const int32_t sb_start = AParcel_getDataPosition(in);
                    int32_t sb_size = 0;
                    AParcel_readInt32(in, &sb_size);
                    int32_t sid = 0;
                    int64_t bid = 0;
                    AParcel_readInt32(in, &sid);
                    AParcel_readInt64(in, &bid);
                    int32_t has_nh = 0;
                    if (AParcel_readInt32(in, &has_nh) == STATUS_OK && has_nh) {
                        CachedNativeHandle nh;
                        read_native_handle(in, &nh);
                        if (!nh.fds.empty()) {
                            st->buf_cache[bid] = std::move(nh);
                        }
                    }
                    AParcel_setDataPosition(in, sb_start + sb_size);
                    pr.out_bufs.push_back({sid, bid});
                }
                AParcel_setDataPosition(in, rstart + rpsize);
                pendings.push_back(std::move(pr));
                ++processed;
            }

            // Read cachesToRemove[]
            int32_t n_cache = 0;
            if (AParcel_readInt32(in, &n_cache) == STATUS_OK && n_cache > 0 && n_cache < 64) {
                for (int32_t i = 0; i < n_cache; ++i) {
                    int32_t cnn = 0;
                    AParcel_readInt32(in, &cnn);
                    if (!cnn) continue;
                    const int32_t cs = AParcel_getDataPosition(in);
                    int32_t cp = 0;
                    AParcel_readInt32(in, &cp);
                    int32_t sid = 0;
                    int64_t bid = 0;
                    AParcel_readInt32(in, &sid);
                    AParcel_readInt64(in, &bid);
                    st->buf_cache.erase(bid);
                    AParcel_setDataPosition(in, cs + cp);
                }
            }

            if (!st->hw.is_connected()) {
                st->hw.connect("camera");
                st->hw.send(NB_CH_CAMERA, NB_OP_CAM_OPEN,
                            "{\"id\":\"" + st->cam_id + "\",\"width\":" + std::to_string(st->active_w) +
                                ",\"height\":" + std::to_string(st->active_h) + ",\"fps\":30}");
            }
            nestbox::hw::Frame frame;
            const bool got_frame = st->hw.request(NB_CH_CAMERA, NB_OP_CAM_REQ_FRAME,
                                                  "{\"id\":\"" + st->cam_id + "\"}", frame);
            for (const auto& pr : pendings) {
                timespec ts{};
                clock_gettime(CLOCK_BOOTTIME, &ts);
                const int64_t now_ns = static_cast<int64_t>(ts.tv_sec) * 1000000000LL + ts.tv_nsec;
                if (got_frame && frame.payload.size() > sizeof(NbCamFrameHeader)) {
                    NbCamFrameHeader hdr{};
                    std::memcpy(&hdr, frame.payload.data(), sizeof(hdr));
                    const uint8_t* pixels = frame.payload.data() + sizeof(hdr);
                    const size_t avail = frame.payload.size() - sizeof(hdr);
                    if (hdr.width > 0 && hdr.height > 0 &&
                        avail >= static_cast<size_t>(hdr.width) * hdr.height * 3 / 2) {
                        for (const auto& [sid, bid] : pr.out_bufs) {
                            auto bit = st->buf_cache.find(bid);
                            auto sit = st->streams.find(sid);
                            if (bit != st->buf_cache.end() && sit != st->streams.end()) {
                                write_nv21_to_buffer(bit->second, sit->second, pixels,
                                                     static_cast<int32_t>(hdr.width),
                                                     static_cast<int32_t>(hdr.height),
                                                     pr.frame_num < 3);
                            }
                        }
                    }
                }
                emit_shutter_and_result(st, pr.frame_num, now_ns, pr.out_bufs);
            }

            binder_status_t r = nestbox::aidl::write_ok(out);
            if (r == STATUS_OK) r = AParcel_writeInt32(out, processed);
            return r;
        }
        default:
            return nestbox::aidl::write_ok(out);
    }
}

void* device_on_create(void* args) { return args; }
void device_on_destroy(void* p) { delete static_cast<DeviceState*>(p); }

binder_status_t device_on_transact(AIBinder* b, transaction_code_t code, const AParcel* in, AParcel* out) {
    binder_status_t meta_st = STATUS_OK;
    if (nestbox::aidl::handle_meta_tx(code, out, kCamVersion, kDeviceHash, meta_st)) return meta_st;
    auto* ds = static_cast<DeviceState*>(AIBinder_getUserData(b));
    if (!ds) return STATUS_BAD_VALUE;

    switch (code) {
        case 1: { // getCameraCharacteristics
            const auto blob = build_characteristics_blob(ds->is_front);
            binder_status_t r = nestbox::aidl::write_ok(out);
            if (r == STATUS_OK) r = AParcel_writeInt32(out, 1);
            if (r == STATUS_OK) r = write_camera_metadata(out, blob);
            return r;
        }
        case 2: // getPhysicalCameraCharacteristics
            return nestbox::aidl::write_unsupported(out);
        case 3: { // getResourceCost
            binder_status_t r = nestbox::aidl::write_ok(out);
            if (r == STATUS_OK) r = AParcel_writeInt32(out, 1);
            if (r == STATUS_OK) {
                r = nestbox::aidl::write_parcelable(out, [](AParcel* p) {
                    binder_status_t rr = AParcel_writeInt32(p, 50);
                    if (rr == STATUS_OK) rr = AParcel_writeInt32(p, 0); // conflictingDevices[]
                    return rr;
                });
            }
            return r;
        }
        case 4: { // isStreamCombinationSupported
            binder_status_t r = nestbox::aidl::write_ok(out);
            if (r == STATUS_OK) r = AParcel_writeBool(out, true);
            return r;
        }
        case 5: { // open(ICameraDeviceCallback) -> ICameraDeviceSession
            AIBinder* cb = nullptr;
            AParcel_readStrongBinder(in, &cb);
            auto* ss = new SessionState();
            ss->cam_id = ds->cam_id;
            ss->cb = cb;
            AIBinder* sb = AIBinder_new(g_session_cls, ss);
            binder_status_t r = nestbox::aidl::write_ok(out);
            if (r == STATUS_OK) r = AParcel_writeStrongBinder(out, sb);
            if (sb) AIBinder_decStrong(sb);
            return r;
        }
        case 7: // setTorchMode
        case 8: // turnOnTorchWithStrengthLevel
            return nestbox::aidl::write_ok(out);
        case 9: { // getTorchStrengthLevel
            binder_status_t r = nestbox::aidl::write_ok(out);
            if (r == STATUS_OK) r = AParcel_writeInt32(out, 0);
            return r;
        }
        default:
            return nestbox::aidl::write_unsupported(out);
    }
}

void* provider_on_create(void* args) { return args; }
void provider_on_destroy(void*) {}

binder_status_t provider_on_transact(AIBinder*, transaction_code_t code, const AParcel* in, AParcel* out) {
    binder_status_t meta_st = STATUS_OK;
    if (nestbox::aidl::handle_meta_tx(code, out, kCamVersion, kProviderHash, meta_st)) return meta_st;

    switch (code) {
        case 1: { // setCallback
            AIBinder* cb = nullptr;
            AParcel_readStrongBinder(in, &cb);
            {
                std::lock_guard<std::mutex> lock(g_provider_mu);
                if (g_provider_cb) AIBinder_decStrong(g_provider_cb);
                g_provider_cb = cb;
                if (cb) AIBinder_associateClass(cb, g_provider_cb_cls);
            }
            return nestbox::aidl::write_ok(out);
        }
        case 2: // getVendorTags
        case 6: { // getConcurrentCameraIds
            binder_status_t r = nestbox::aidl::write_ok(out);
            if (r == STATUS_OK) r = AParcel_writeInt32(out, 0);
            return r;
        }
        case 3: { // getCameraIdList
            binder_status_t r = nestbox::aidl::write_ok(out);
            if (r == STATUS_OK) r = AParcel_writeInt32(out, 2);
            if (r == STATUS_OK) r = nestbox::aidl::write_str(out, kCamBackName);
            if (r == STATUS_OK) r = nestbox::aidl::write_str(out, kCamFrontName);
            return r;
        }
        case 4: { // getCameraDeviceInterface
            std::string name;
            nestbox::aidl::read_string(in, name);
            auto* ds = new DeviceState();
            ds->is_front = (name.find("/1") != std::string::npos || name == "1");
            ds->cam_id = ds->is_front ? "1" : "0";
            AIBinder* dev = AIBinder_new(g_device_cls, ds);
            binder_status_t r = nestbox::aidl::write_ok(out);
            if (r == STATUS_OK) r = AParcel_writeStrongBinder(out, dev);
            if (dev) AIBinder_decStrong(dev);
            return r;
        }
        case 5: // notifyDeviceStateChange
            return nestbox::aidl::write_ok(out);
        case 7: { // isConcurrentStreamCombinationSupported
            binder_status_t r = nestbox::aidl::write_ok(out);
            if (r == STATUS_OK) r = AParcel_writeBool(out, false);
            return r;
        }
        default:
            return nestbox::aidl::write_unsupported(out);
    }
}

void* cb_noop_create(void* a) { return a; }
void cb_noop_destroy(void*) {}
binder_status_t cb_noop_transact(AIBinder*, transaction_code_t, const AParcel*, AParcel*) {
    return STATUS_UNKNOWN_TRANSACTION;
}

} // namespace

int main() {
    signal(SIGPIPE, SIG_IGN);
    nestbox::aidl::start_thread_pool(4);

    g_provider_cls = AIBinder_Class_define(kProviderDesc, provider_on_create, provider_on_destroy, provider_on_transact);
    g_provider_cb_cls = AIBinder_Class_define(kProviderCbDesc, cb_noop_create, cb_noop_destroy, cb_noop_transact);
    g_device_cls = AIBinder_Class_define(kDeviceDesc, device_on_create, device_on_destroy, device_on_transact);
    g_device_cb_cls = AIBinder_Class_define(kDeviceCbDesc, cb_noop_create, cb_noop_destroy, cb_noop_transact);
    g_session_cls = AIBinder_Class_define(kSessionDesc, session_on_create, session_on_destroy, session_on_transact);

    AIBinder* prov = AIBinder_new(g_provider_cls, nullptr);
    binder_status_t st = nestbox::aidl::add_service(prov, "android.hardware.camera.provider.ICameraProvider/internal/0");
    ALOGI("AServiceManager_addService(ICameraProvider/internal/0) -> %d", st);
    AIBinder_decStrong(prov);

    nestbox::aidl::join_thread_pool();
    return 0;
}
