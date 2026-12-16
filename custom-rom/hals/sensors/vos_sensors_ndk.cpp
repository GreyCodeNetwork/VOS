/*
 * vos-sensors: Standalone NDK AIDL ISensors service ("android.hardware.sensors.ISensors/default")
 *
 * Implements Accelerometer, Magnetometer, and Gyroscope backed by SensorBridge (NB_CH_SENSORS)
 * and writes AIDL FMQ Events directly into SensorService's SynchronizedReadWrite EventQueue.
 */

#include "../common/nb_aidl_util.h"
#include "../common/nb_hw_client.h"
#include "../common/nb_json.h"

#include <android/log.h>
#include <atomic>
#include <chrono>
#include <climits>
#include <csignal>
#include <cstdint>
#include <cstring>
#include <linux/futex.h>
#include <mutex>
#include <string>
#include <sys/mman.h>
#include <sys/syscall.h>
#include <thread>
#include <time.h>
#include <unistd.h>
#include <vector>

#define ALOGI(...) __android_log_print(ANDROID_LOG_INFO, "vos-sensors", __VA_ARGS__)
#define ALOGW(...) __android_log_print(ANDROID_LOG_WARN, "vos-sensors", __VA_ARGS__)

namespace {

constexpr const char* kIsensorsDesc = "android.hardware.sensors.ISensors";
constexpr const char* kIsensorsHash = "c38c6b75e592ba5a6400b6348ad7f27db3064410";
constexpr int32_t kIsensorsVersion = 1;

enum IsensorsTx : transaction_code_t {
    TX_ACTIVATE = 1,
    TX_BATCH = 2,
    TX_CONFIG_DIRECT = 3,
    TX_FLUSH = 4,
    TX_GET_SENSORS_LIST = 5,
    TX_INITIALIZE = 6,
    TX_INJECT_SENSOR_DATA = 7,
    TX_REGISTER_DIRECT = 8,
    TX_SET_OP_MODE = 9,
    TX_UNREGISTER_DIRECT = 10,
};

struct SensorDef {
    int32_t handle;
    const char* name;
    int32_t type;
    const char* type_str;
    float max_range;
    float resolution;
    float power;
    int32_t min_delay_us;
    int32_t max_delay_us;
};

constexpr SensorDef kSensors[] = {
    {1, "VOS Accelerometer", 1, "android.sensor.accelerometer", 39.2266f, 0.00957f, 0.2f, 10000, 200000},
    {2, "VOS Magnetometer", 2, "android.sensor.magnetic_field", 2000.0f, 0.1f, 0.5f, 20000, 200000},
    {4, "VOS Gyroscope", 4, "android.sensor.gyroscope", 34.9066f, 0.00106f, 0.5f, 10000, 200000},
};

struct Grantor {
    int32_t fd_index = 0;
    int32_t offset = 0;
    int64_t extent = 0;
};

struct MqMapped {
    uint8_t* read_ptr = nullptr;
    uint8_t* write_ptr = nullptr;
    uint8_t* ring = nullptr;
    uint8_t* event_flag = nullptr;
    size_t ring_bytes = 0;
    size_t quantum = 0;
    struct MapRegion {
        void* base;
        size_t len;
    };
    std::vector<MapRegion> regions;
};

struct SensorsState {
    std::mutex fmq_mu;
    MqMapped event_mq;
    AIBinder* callback = nullptr;
    std::atomic<bool> accel_on{false};
    std::atomic<bool> mag_on{false};
    std::atomic<bool> gyro_on{false};
    std::atomic<bool> enable_dirty{false};
    std::atomic<int> rate_ms{50};
    std::atomic<bool> alive{true};
    std::thread worker;
};

SensorsState g_st;

void unmap_mq(MqMapped& mq) {
    for (const auto& r : mq.regions) {
        if (r.base && r.base != MAP_FAILED) munmap(r.base, r.len);
    }
    mq.regions.clear();
    mq.read_ptr = mq.write_ptr = mq.ring = mq.event_flag = nullptr;
    mq.ring_bytes = 0;
    mq.quantum = 0;
}

bool read_mq_descriptor(const AParcel* in, MqMapped* out_mq) {
    // AIDL writes a non-null int32 (1) before top-level Parcelables, vector Parcelable elements, and nested Parcelables.
    int32_t mq_nn = 0;
    if (AParcel_readInt32(in, &mq_nn) != STATUS_OK || !mq_nn) return false;
    int32_t start = AParcel_getDataPosition(in);
    int32_t psize = 0;
    if (AParcel_readInt32(in, &psize) != STATUS_OK || psize < 4) return false;

    int32_t n_grantors = 0;
    if (AParcel_readInt32(in, &n_grantors) != STATUS_OK || n_grantors < 3 || n_grantors > 16) {
        AParcel_setDataPosition(in, start + psize);
        return false;
    }
    std::vector<Grantor> grantors(static_cast<size_t>(n_grantors));
    for (int32_t i = 0; i < n_grantors; ++i) {
        int32_t g_nn = 0;
        if (AParcel_readInt32(in, &g_nn) != STATUS_OK || !g_nn) {
            AParcel_setDataPosition(in, start + psize);
            return false;
        }
        const int32_t gstart = AParcel_getDataPosition(in);
        int32_t gs = 0;
        if (AParcel_readInt32(in, &gs) != STATUS_OK || gs < 16) {
            AParcel_setDataPosition(in, start + psize);
            return false;
        }
        AParcel_readInt32(in, &grantors[i].fd_index);
        AParcel_readInt32(in, &grantors[i].offset);
        AParcel_readInt64(in, &grantors[i].extent);
        AParcel_setDataPosition(in, gstart + gs);
    }

    // NativeHandle parcelable: non_null flag, size, fds[], ints[]
    int32_t nh_nn = 0;
    if (AParcel_readInt32(in, &nh_nn) != STATUS_OK || !nh_nn) {
        AParcel_setDataPosition(in, start + psize);
        return false;
    }
    const int32_t nh_start = AParcel_getDataPosition(in);
    int32_t nh_size = 0;
    if (AParcel_readInt32(in, &nh_size) != STATUS_OK || nh_size < 8) {
        AParcel_setDataPosition(in, start + psize);
        return false;
    }
    int32_t n_fds = 0;
    std::vector<int> fds;
    if (AParcel_readInt32(in, &n_fds) == STATUS_OK && n_fds > 0 && n_fds <= 16) {
        for (int32_t i = 0; i < n_fds; ++i) {
            int fd = -1;
            if (AParcel_readParcelFileDescriptor(in, &fd) == STATUS_OK) {
                fds.push_back(fd);
            } else {
                fds.push_back(-1);
            }
        }
    }
    AParcel_setDataPosition(in, nh_start + nh_size);

    int32_t quantum = 0;
    int32_t flags = 0;
    AParcel_readInt32(in, &quantum);
    AParcel_readInt32(in, &flags);
    AParcel_setDataPosition(in, start + psize);

    if (!out_mq) {
        for (int fd : fds) {
            if (fd >= 0) close(fd);
        }
        return true;
    }

    unmap_mq(*out_mq);
    out_mq->quantum = static_cast<size_t>(quantum);

    auto map_grantor = [&](const Grantor& g) -> uint8_t* {
        if (g.fd_index < 0 || static_cast<size_t>(g.fd_index) >= fds.size()) return nullptr;
        const int fd = fds[static_cast<size_t>(g.fd_index)];
        if (fd < 0 || g.extent <= 0) return nullptr;
        const long page = sysconf(_SC_PAGESIZE);
        const off_t pgoff = static_cast<off_t>(g.offset) & ~(page - 1);
        const size_t delta = static_cast<size_t>(g.offset - pgoff);
        const size_t len = delta + static_cast<size_t>(g.extent);
        void* p = mmap(nullptr, len, PROT_READ | PROT_WRITE, MAP_SHARED, fd, pgoff);
        if (p == MAP_FAILED) return nullptr;
        out_mq->regions.push_back({p, len});
        return static_cast<uint8_t*>(p) + delta;
    };

    out_mq->read_ptr = map_grantor(grantors[0]);
    out_mq->write_ptr = map_grantor(grantors[1]);
    out_mq->ring = map_grantor(grantors[2]);
    out_mq->ring_bytes = static_cast<size_t>(grantors[2].extent);
    if (n_grantors >= 4) {
        out_mq->event_flag = map_grantor(grantors[3]);
    }
    for (int fd : fds) {
        if (fd >= 0) close(fd);
    }

    const bool ok = out_mq->read_ptr && out_mq->write_ptr && out_mq->ring &&
                    out_mq->quantum >= 40 && out_mq->ring_bytes >= out_mq->quantum;
    if (!ok) {
        unmap_mq(*out_mq);
        return false;
    }
    ALOGI("Initialized Event FMQ: quantum=%zu ring_bytes=%zu has_ef=%d",
          out_mq->quantum, out_mq->ring_bytes, out_mq->event_flag != nullptr);
    return true;
}

void push_event_locked(int64_t ts_ns, int32_t handle, int32_t type, float x, float y, float z,
                       uint8_t tag, uint32_t meta_what) {
    MqMapped& mq = g_st.event_mq;
    if (!mq.ring || !mq.read_ptr || !mq.write_ptr || mq.quantum == 0) return;

    const uint64_t rd = __atomic_load_n(reinterpret_cast<uint64_t*>(mq.read_ptr), __ATOMIC_ACQUIRE);
    const uint64_t wr = __atomic_load_n(reinterpret_cast<uint64_t*>(mq.write_ptr), __ATOMIC_RELAXED);
    const size_t slots = mq.ring_bytes / mq.quantum;
    if (slots == 0) return;
    if (wr >= rd && (wr - rd) / mq.quantum >= slots) return; // queue full

    const size_t byte_off = static_cast<size_t>(wr % mq.ring_bytes);
    uint8_t* dst = mq.ring + byte_off;
    std::memset(dst, 0, mq.quantum);

    // aidl::android::hardware::sensors::Event layout verified against libsensorservice.so:
    // +0x00 int64 timestamp, +0x08 int32 sensorHandle, +0x0c int32 type, +0x10 EventPayload (tag +0x00, data +0x08)
    std::memcpy(dst + 0x00, &ts_ns, sizeof(ts_ns));
    std::memcpy(dst + 0x08, &handle, sizeof(handle));
    std::memcpy(dst + 0x0c, &type, sizeof(type));
    dst[0x10] = tag;
    if (tag == 0) { // EventPayload::vec3 (Vec3: float x,y,z + uint8 status)
        std::memcpy(dst + 0x18, &x, 4);
        std::memcpy(dst + 0x1c, &y, 4);
        std::memcpy(dst + 0x20, &z, 4);
        dst[0x24] = 3; // SENSOR_STATUS_ACCURACY_HIGH
    } else if (tag == 3) { // EventPayload::meta
        std::memcpy(dst + 0x18, &meta_what, 4);
    }

    __atomic_store_n(reinterpret_cast<uint64_t*>(mq.write_ptr), wr + mq.quantum, __ATOMIC_RELEASE);
    if (mq.event_flag) {
        // FMQ EventQueueFlagBits::READ_NOTIFICATION = 1 << 0 (bit 0 wakes readBlocking)
        __atomic_fetch_or(reinterpret_cast<uint32_t*>(mq.event_flag), 1u, __ATOMIC_RELEASE);
        syscall(__NR_futex, mq.event_flag, FUTEX_WAKE, INT_MAX, nullptr, nullptr, 0);
    }
}

void parse_and_emit_batch(const std::string& json) {
    timespec ts{};
    clock_gettime(CLOCK_BOOTTIME, &ts);
    const int64_t now_ns = static_cast<int64_t>(ts.tv_sec) * 1000000000LL + ts.tv_nsec;

    auto extract_type = [&](int type, float def_x, float def_y, float def_z) -> std::tuple<float, float, float> {
        const std::string needle = "\"type\":" + std::to_string(type);
        const size_t pos = json.find(needle);
        if (pos == std::string::npos) return {def_x, def_y, def_z};
        const size_t end = json.find('}', pos);
        const std::string sub = json.substr(pos, end == std::string::npos ? std::string::npos : end - pos + 1);
        return {
            static_cast<float>(vos::json::num(sub, "x", def_x)),
            static_cast<float>(vos::json::num(sub, "y", def_y)),
            static_cast<float>(vos::json::num(sub, "z", def_z)),
        };
    };

    std::lock_guard<std::mutex> lock(g_st.fmq_mu);
    if (g_st.accel_on.load()) {
        auto [x, y, z] = extract_type(1, 0.0f, 0.0f, 9.80665f);
        push_event_locked(now_ns, 1, 1, x, y, z, 0, 0);
    }
    if (g_st.mag_on.load()) {
        auto [x, y, z] = extract_type(2, 0.0f, 25.0f, -40.0f);
        push_event_locked(now_ns, 2, 2, x, y, z, 0, 0);
    }
    if (g_st.gyro_on.load()) {
        auto [x, y, z] = extract_type(4, 0.0f, 0.0f, 0.0f);
        push_event_locked(now_ns, 4, 4, x, y, z, 0, 0);
    }
}

void sensors_worker_loop() {
    vos::hw::Client client;
    while (g_st.alive.load()) {
        const bool any_on = g_st.accel_on.load() || g_st.mag_on.load() || g_st.gyro_on.load();
        if (!any_on) {
            usleep(100000);
            continue;
        }
        if (!client.is_connected()) {
            if (!client.connect("sensors")) {
                usleep(500000);
                continue;
            }
            g_st.enable_dirty = true;
        }
        if (g_st.enable_dirty.exchange(false)) {
            const int rate_hz = std::max(5, std::min(50, 1000 / std::max(20, g_st.rate_ms.load())));
            auto send_en = [&](int type, bool on) {
                client.send(NB_CH_SENSORS, NB_OP_SENS_ENABLE,
                            "{\"type\":" + std::to_string(type) + ",\"enabled\":" +
                                (on ? "true" : "false") + ",\"rateHz\":" + std::to_string(rate_hz) + "}");
            };
            send_en(1, g_st.accel_on.load());
            send_en(2, g_st.mag_on.load());
            send_en(4, g_st.gyro_on.load());
        }
        vos::hw::Frame reply;
        if (client.request(NB_CH_SENSORS, NB_OP_SENS_BATCH, "{}", reply)) {
            parse_and_emit_batch(std::string(reply.payload.begin(), reply.payload.end()));
        } else {
            client.disconnect();
        }
        const int sleep_ms = std::max(20, std::min(500, g_st.rate_ms.load()));
        usleep(static_cast<useconds_t>(sleep_ms) * 1000u);
    }
}

void* sensors_on_create(void* args) { return args; }
void sensors_on_destroy(void*) {}

binder_status_t sensors_on_transact(AIBinder*, transaction_code_t code, const AParcel* in, AParcel* out) {
    binder_status_t meta_st = STATUS_OK;
    if (vos::aidl::handle_meta_tx(code, out, kIsensorsVersion, kIsensorsHash, meta_st)) {
        return meta_st;
    }

    switch (code) {
        case TX_GET_SENSORS_LIST: {
            binder_status_t st = vos::aidl::write_ok(out);
            constexpr int32_t kN = sizeof(kSensors) / sizeof(kSensors[0]);
            if (st == STATUS_OK) st = AParcel_writeInt32(out, kN);
            for (int32_t i = 0; i < kN && st == STATUS_OK; ++i) {
                const auto& s = kSensors[i];
                st = AParcel_writeInt32(out, 1); // non-null parcelable array element
                if (st != STATUS_OK) break;
                st = vos::aidl::write_parcelable(out, [&s](AParcel* p) {
                    binder_status_t r = AParcel_writeInt32(p, s.handle);
                    if (r == STATUS_OK) r = vos::aidl::write_str(p, s.name);
                    if (r == STATUS_OK) r = vos::aidl::write_str(p, "VOS");
                    if (r == STATUS_OK) r = AParcel_writeInt32(p, 1);
                    if (r == STATUS_OK) r = AParcel_writeInt32(p, s.type);
                    if (r == STATUS_OK) r = vos::aidl::write_str(p, s.type_str);
                    if (r == STATUS_OK) r = AParcel_writeFloat(p, s.max_range);
                    if (r == STATUS_OK) r = AParcel_writeFloat(p, s.resolution);
                    if (r == STATUS_OK) r = AParcel_writeFloat(p, s.power);
                    if (r == STATUS_OK) r = AParcel_writeInt32(p, s.min_delay_us);
                    if (r == STATUS_OK) r = AParcel_writeInt32(p, 0);
                    if (r == STATUS_OK) r = AParcel_writeInt32(p, 0);
                    if (r == STATUS_OK) r = vos::aidl::write_str(p, "");
                    if (r == STATUS_OK) r = AParcel_writeInt32(p, s.max_delay_us);
                    if (r == STATUS_OK) r = AParcel_writeInt32(p, 0); // CONTINUOUS_MODE
                    return r;
                });
            }
            return st;
        }
        case TX_INITIALIZE: {
            std::lock_guard<std::mutex> lock(g_st.fmq_mu);
            if (!read_mq_descriptor(in, &g_st.event_mq)) {
                return vos::aidl::write_unsupported(out);
            }
            // Drain wakeLockDesc (close any duplicated fds cleanly) and retain callback
            (void)read_mq_descriptor(in, nullptr);
            AIBinder* cb = nullptr;
            if (AParcel_readStrongBinder(in, &cb) == STATUS_OK && cb) {
                if (g_st.callback) AIBinder_decStrong(g_st.callback);
                g_st.callback = cb;
            }
            return vos::aidl::write_ok(out);
        }
        case TX_ACTIVATE: {
            int32_t handle = 0;
            bool enabled = false;
            AParcel_readInt32(in, &handle);
            AParcel_readBool(in, &enabled);
            if (handle == 1) g_st.accel_on = enabled;
            else if (handle == 2) g_st.mag_on = enabled;
            else if (handle == 4) g_st.gyro_on = enabled;
            g_st.enable_dirty = true;
            return vos::aidl::write_ok(out);
        }
        case TX_BATCH: {
            int32_t handle = 0;
            int64_t period_ns = 20000000;
            AParcel_readInt32(in, &handle);
            AParcel_readInt64(in, &period_ns);
            if (period_ns > 0) {
                const int ms = static_cast<int>(period_ns / 1000000LL);
                g_st.rate_ms = std::max(20, std::min(200, ms));
            }
            return vos::aidl::write_ok(out);
        }
        case TX_FLUSH: {
            int32_t handle = 0;
            AParcel_readInt32(in, &handle);
            timespec ts{};
            clock_gettime(CLOCK_BOOTTIME, &ts);
            const int64_t now_ns = static_cast<int64_t>(ts.tv_sec) * 1000000000LL + ts.tv_nsec;
            std::lock_guard<std::mutex> lock(g_st.fmq_mu);
            push_event_locked(now_ns, handle, 0 /* SENSOR_TYPE_META_DATA */, 0, 0, 0, 3, 1 /* META_DATA_FLUSH_COMPLETE */);
            return vos::aidl::write_ok(out);
        }
        case TX_CONFIG_DIRECT:
        case TX_REGISTER_DIRECT: {
            binder_status_t st = vos::aidl::write_ok(out);
            if (st == STATUS_OK) st = AParcel_writeInt32(out, -1);
            return st;
        }
        case TX_SET_OP_MODE:
        case TX_INJECT_SENSOR_DATA:
        case TX_UNREGISTER_DIRECT:
            return vos::aidl::write_ok(out);
        default:
            return vos::aidl::write_unsupported(out);
    }
}

} // namespace

int main() {
    signal(SIGPIPE, SIG_IGN);
    vos::aidl::start_thread_pool(4);

    AIBinder_Class* cls = AIBinder_Class_define(kIsensorsDesc, sensors_on_create, sensors_on_destroy, sensors_on_transact);
    if (!cls) return 1;
    AIBinder* binder = AIBinder_new(cls, &g_st);
    binder_status_t st = vos::aidl::add_service(binder, "android.hardware.sensors.ISensors/default");
    ALOGI("AServiceManager_addService(android.hardware.sensors.ISensors/default) -> %d", st);
    AIBinder_decStrong(binder);

    g_st.worker = std::thread(sensors_worker_loop);
    vos::aidl::join_thread_pool();
    g_st.alive = false;
    if (g_st.worker.joinable()) g_st.worker.join();
    return 0;
}
