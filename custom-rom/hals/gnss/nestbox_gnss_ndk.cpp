/*
 * nestbox-gnss: Standalone NDK AIDL IGnss v2 service ("android.hardware.gnss.IGnss/default")
 *
 * Bridges Android's GnssLocationProvider (via /dev/binder) directly to NestBox's GnssBridge
 * (NB_CH_GNSS), delivering real host GPS coordinates or spoofed pins WITHOUT mock-location flags.
 */

#include "../common/nb_aidl_util.h"
#include "../common/nb_hw_client.h"
#include "../common/nb_json.h"

#include <android/log.h>
#include <atomic>
#include <chrono>
#include <csignal>
#include <cstdint>
#include <mutex>
#include <string>
#include <thread>
#include <time.h>
#include <unistd.h>

#define ALOGI(...) __android_log_print(ANDROID_LOG_INFO, "nestbox-gnss", __VA_ARGS__)
#define ALOGW(...) __android_log_print(ANDROID_LOG_WARN, "nestbox-gnss", __VA_ARGS__)

namespace {

constexpr const char* kIgnssDesc = "android.hardware.gnss.IGnss";
constexpr const char* kIgnssCbDesc = "android.hardware.gnss.IGnssCallback";
constexpr const char* kIgnssHash = "fc957f1d3d261d065ff5e5415f2d21caa79c310f";
constexpr int32_t kIgnssVersion = 2;

// Transaction codes matching AOSP android.hardware.gnss.IGnss v2
enum IgnssTx : transaction_code_t {
    TX_SET_CALLBACK = FIRST_CALL_TRANSACTION + 0,            // 1
    TX_CLOSE = FIRST_CALL_TRANSACTION + 1,                   // 2
    TX_START = FIRST_CALL_TRANSACTION + 13,                  // 14
    TX_STOP = FIRST_CALL_TRANSACTION + 14,                   // 15
    TX_INJECT_TIME = FIRST_CALL_TRANSACTION + 15,            // 16
    TX_INJECT_LOCATION = FIRST_CALL_TRANSACTION + 16,        // 17
    TX_INJECT_BEST_LOCATION = FIRST_CALL_TRANSACTION + 17,   // 18
    TX_DELETE_AIDING_DATA = FIRST_CALL_TRANSACTION + 18,     // 19
    TX_SET_POSITION_MODE = FIRST_CALL_TRANSACTION + 19,      // 20
    TX_START_SV_STATUS = FIRST_CALL_TRANSACTION + 22,        // 23
    TX_STOP_SV_STATUS = FIRST_CALL_TRANSACTION + 23,         // 24
    TX_START_NMEA = FIRST_CALL_TRANSACTION + 24,             // 25
    TX_STOP_NMEA = FIRST_CALL_TRANSACTION + 25,              // 26
};

// Transaction codes matching AOSP android.hardware.gnss.IGnssCallback v2
enum IgnssCbTx : transaction_code_t {
    CB_SET_CAPABILITIES = 1,
    CB_STATUS = 2,
    CB_SV_STATUS = 3,
    CB_LOCATION = 4,
    CB_NMEA = 5,
    CB_ACQUIRE_WAKELOCK = 6,
    CB_RELEASE_WAKELOCK = 7,
    CB_SET_SYSTEM_INFO = 8,
    CB_REQUEST_TIME = 9,
    CB_REQUEST_LOCATION = 10,
};

struct GnssService {
    std::mutex cb_mu;
    AIBinder* callback = nullptr; // owned strong ref when non-null
    std::atomic<bool> running{false};
    std::atomic<bool> sv_active{false};
    std::atomic<bool> nmea_active{false};
    std::atomic<int> interval_ms{1000};
    std::atomic<bool> alive{true};
    std::thread worker;
};

GnssService g_gnss;
AIBinder_Class* g_cb_cls = nullptr;

void* noop_on_create(void* a) { return a; }
void noop_on_destroy(void*) {}
binder_status_t noop_on_transact(AIBinder*, transaction_code_t, const AParcel*, AParcel*) {
    return STATUS_UNKNOWN_TRANSACTION;
}

AIBinder* acquire_cb() {
    std::lock_guard<std::mutex> lock(g_gnss.cb_mu);
    if (g_gnss.callback) {
        if (g_cb_cls) AIBinder_associateClass(g_gnss.callback, g_cb_cls);
        AIBinder_incStrong(g_gnss.callback);
    }
    return g_gnss.callback;
}

template <typename WriteArgs>
void call_cb(transaction_code_t tx, WriteArgs&& write_args) {
    AIBinder* cb = acquire_cb();
    if (!cb) return;
    AParcel* in = nullptr;
    AParcel* out = nullptr;
    if (AIBinder_prepareTransaction(cb, &in) == STATUS_OK) {
        if (write_args(in) == STATUS_OK) {
            AIBinder_transact(cb, tx, &in, &out, 0);
        } else {
            AParcel_delete(in);
        }
        if (out) AParcel_delete(out);
    }
    AIBinder_decStrong(cb);
}

void emit_capabilities_and_sysinfo() {
    // CAPABILITY_SCHEDULING(1) | MSB(2) | MSA(4) | SINGLE_SHOT(16) | ON_DEMAND_TIME(32)
    call_cb(CB_SET_CAPABILITIES, [](AParcel* p) {
        return AParcel_writeInt32(p, 1 | 2 | 4 | 16 | 32);
    });
    call_cb(CB_SET_SYSTEM_INFO, [](AParcel* p) {
        binder_status_t h = AParcel_writeInt32(p, 1);
        if (h != STATUS_OK) return h;
        return nestbox::aidl::write_parcelable(p, [](AParcel* inner) {
            binder_status_t st = AParcel_writeInt32(inner, 2024);
            if (st == STATUS_OK) st = nestbox::aidl::write_str(inner, "NestBox-GNSS");
            return st;
        });
    });
}

void emit_status(int32_t status) {
    call_cb(CB_STATUS, [status](AParcel* p) { return AParcel_writeInt32(p, status); });
}

void emit_sv_status() {
    if (!g_gnss.sv_active.load()) return;
    call_cb(CB_SV_STATUS, [](AParcel* p) {
        constexpr int32_t kCount = 8;
        binder_status_t st = AParcel_writeInt32(p, kCount);
        for (int32_t i = 0; i < kCount && st == STATUS_OK; ++i) {
            st = AParcel_writeInt32(p, 1); // non-null parcelable array element
            if (st != STATUS_OK) break;
            st = nestbox::aidl::write_parcelable(p, [i](AParcel* s) {
                binder_status_t r = AParcel_writeInt32(s, i + 1); // svid 1..8
                if (r == STATUS_OK) r = AParcel_writeInt32(s, 1); // GPS
                if (r == STATUS_OK) r = AParcel_writeFloat(s, 36.0f + static_cast<float>(i));
                if (r == STATUS_OK) r = AParcel_writeFloat(s, 33.0f + static_cast<float>(i));
                if (r == STATUS_OK) r = AParcel_writeFloat(s, 35.0f + static_cast<float>(i * 5));
                if (r == STATUS_OK) r = AParcel_writeFloat(s, static_cast<float>(i * 42));
                if (r == STATUS_OK) r = AParcel_writeInt64(s, 1575420000LL);
                // HAS_EPHEMERIS(1) | HAS_ALMANAC(2) | USED_IN_FIX(4) | HAS_CARRIER_FREQUENCY(8)
                if (r == STATUS_OK) r = AParcel_writeInt32(s, 0x0F);
                return r;
            });
        }
        return st;
    });
}

void emit_location_from_json(const std::string& json) {
    const std::string mode = nestbox::json::str(json, "mode");
    if (mode == "off" || mode == "wait" || mode.empty()) return;

    const double lat = nestbox::json::num(json, "lat", 0.0);
    const double lng = nestbox::json::num(json, "lng", 0.0);
    if (lat == 0.0 && lng == 0.0) return;

    const double alt = nestbox::json::num(json, "alt", 35.0);
    const double speed = nestbox::json::num(json, "speed", 0.0);
    const double bearing = nestbox::json::num(json, "bearing", 0.0);
    const double acc = nestbox::json::num(json, "accuracy", 5.0);
    const std::string nmea = nestbox::json::str(json, "nmea");

    const auto now_ms = std::chrono::duration_cast<std::chrono::milliseconds>(
                            std::chrono::system_clock::now().time_since_epoch())
                            .count();
    timespec ts{};
    clock_gettime(CLOCK_BOOTTIME, &ts);
    const int64_t elapsed_ns = static_cast<int64_t>(ts.tv_sec) * 1000000000LL + ts.tv_nsec;

    call_cb(CB_LOCATION, [&](AParcel* p) {
        binder_status_t h = AParcel_writeInt32(p, 1);
        if (h != STATUS_OK) return h;
        return nestbox::aidl::write_parcelable(p, [&](AParcel* loc) {
            // LAT_LONG(1) | ALTITUDE(2) | SPEED(4) | BEARING(8) | H_ACC(16) | V_ACC(32) | S_ACC(64) | B_ACC(128)
            binder_status_t st = AParcel_writeInt32(loc, 0xFF);
            if (st == STATUS_OK) st = AParcel_writeDouble(loc, lat);
            if (st == STATUS_OK) st = AParcel_writeDouble(loc, lng);
            if (st == STATUS_OK) st = AParcel_writeDouble(loc, alt);
            if (st == STATUS_OK) st = AParcel_writeDouble(loc, speed);
            if (st == STATUS_OK) st = AParcel_writeDouble(loc, bearing);
            if (st == STATUS_OK) st = AParcel_writeDouble(loc, acc);
            if (st == STATUS_OK) st = AParcel_writeDouble(loc, 5.0);
            if (st == STATUS_OK) st = AParcel_writeDouble(loc, 0.5);
            if (st == STATUS_OK) st = AParcel_writeDouble(loc, 5.0);
            if (st == STATUS_OK) st = AParcel_writeInt64(loc, now_ms);
            // Nullable ElapsedRealtime: non-null (1) + parcelable
            if (st == STATUS_OK) st = AParcel_writeInt32(loc, 1);
            if (st == STATUS_OK) {
                st = nestbox::aidl::write_parcelable(loc, [elapsed_ns](AParcel* er) {
                    binder_status_t r = AParcel_writeInt32(er, 0x3); // HAS_TIMESTAMP_NS | HAS_TIME_UNCERTAINTY_NS
                    if (r == STATUS_OK) r = AParcel_writeInt64(er, elapsed_ns);
                    if (r == STATUS_OK) r = AParcel_writeDouble(er, 100000.0);
                    return r;
                });
            }
            return st;
        });
    });

    if (g_gnss.nmea_active.load() && !nmea.empty()) {
        call_cb(CB_NMEA, [&](AParcel* p) {
            binder_status_t st = AParcel_writeInt64(p, now_ms);
            if (st == STATUS_OK) st = nestbox::aidl::write_str(p, nmea);
            return st;
        });
    }
}

void gnss_worker_loop() {
    nestbox::hw::Client client;
    bool was_running = false;
    while (g_gnss.alive.load()) {
        if (!client.is_connected()) {
            if (!client.connect("gnss")) {
                usleep(500000);
                continue;
            }
            if (g_gnss.running.load()) {
                client.send(NB_CH_GNSS, NB_OP_GNSS_START, "{\"intervalMs\":1000}");
            }
        }
        const bool active = g_gnss.running.load();
        if (active && !was_running) {
            ALOGI("Sending NB_OP_GNSS_START");
            client.send(NB_CH_GNSS, NB_OP_GNSS_START, "{\"intervalMs\":1000}");
        } else if (!active && was_running) {
            ALOGI("Sending NB_OP_GNSS_STOP");
            client.send(NB_CH_GNSS, NB_OP_GNSS_STOP, "{}");
        }
        was_running = active;

        if (active) {
            nestbox::hw::Frame reply;
            if (client.request(NB_CH_GNSS, NB_OP_GNSS_GET_FIX, "{}", reply)) {
                emit_location_from_json(std::string(reply.payload.begin(), reply.payload.end()));
                emit_sv_status();
            } else {
                client.disconnect();
            }
            const int sleep_ms = std::max(250, std::min(5000, g_gnss.interval_ms.load()));
            usleep(static_cast<useconds_t>(sleep_ms) * 1000u);
        } else {
            usleep(250000);
        }
    }
}

void* gnss_on_create(void* args) { return args; }
void gnss_on_destroy(void*) {}

binder_status_t gnss_on_transact(AIBinder*, transaction_code_t code, const AParcel* in, AParcel* out) {
    binder_status_t meta_st = STATUS_OK;
    if (nestbox::aidl::handle_meta_tx(code, out, kIgnssVersion, kIgnssHash, meta_st)) {
        return meta_st;
    }

    switch (code) {
        case TX_SET_CALLBACK: {
            AIBinder* cb = nullptr;
            binder_status_t st = AParcel_readStrongBinder(in, &cb);
            if (st != STATUS_OK) return st;
            {
                std::lock_guard<std::mutex> lock(g_gnss.cb_mu);
                if (g_gnss.callback) AIBinder_decStrong(g_gnss.callback);
                g_gnss.callback = cb; // readStrongBinder already holds +1 ref
            }
            ALOGI("IGnss::setCallback registered=%d", cb != nullptr);
            if (cb) {
                std::thread([] {
                    emit_capabilities_and_sysinfo();
                    emit_status(3); // STATUS_ENGINE_ON
                }).detach();
            }
            return nestbox::aidl::write_ok(out);
        }
        case TX_CLOSE: {
            ALOGI("IGnss::close");
            g_gnss.running = false;
            emit_status(4); // STATUS_ENGINE_OFF
            std::lock_guard<std::mutex> lock(g_gnss.cb_mu);
            if (g_gnss.callback) {
                AIBinder_decStrong(g_gnss.callback);
                g_gnss.callback = nullptr;
            }
            return nestbox::aidl::write_ok(out);
        }
        case TX_START: {
            ALOGI("IGnss::start");
            g_gnss.running = true;
            std::thread([] { emit_status(1); /* STATUS_SESSION_BEGIN */ }).detach();
            return nestbox::aidl::write_ok(out);
        }
        case TX_STOP: {
            ALOGI("IGnss::stop");
            g_gnss.running = false;
            std::thread([] { emit_status(2); /* STATUS_SESSION_END */ }).detach();
            return nestbox::aidl::write_ok(out);
        }
        case TX_SET_POSITION_MODE: {
            int32_t size = 0;
            if (AParcel_readInt32(in, &size) == STATUS_OK && size > 0) {
                int32_t mode = 0, rec = 0, interval = 1000;
                AParcel_readInt32(in, &mode);
                AParcel_readInt32(in, &rec);
                if (AParcel_readInt32(in, &interval) == STATUS_OK && interval >= 250) {
                    g_gnss.interval_ms = interval;
                }
            }
            return nestbox::aidl::write_ok(out);
        }
        case TX_START_SV_STATUS:
            g_gnss.sv_active = true;
            return nestbox::aidl::write_ok(out);
        case TX_STOP_SV_STATUS:
            g_gnss.sv_active = false;
            return nestbox::aidl::write_ok(out);
        case TX_START_NMEA:
            g_gnss.nmea_active = true;
            return nestbox::aidl::write_ok(out);
        case TX_STOP_NMEA:
            g_gnss.nmea_active = false;
            return nestbox::aidl::write_ok(out);
        case TX_INJECT_TIME:
        case TX_INJECT_LOCATION:
        case TX_INJECT_BEST_LOCATION:
        case TX_DELETE_AIDING_DATA:
            return nestbox::aidl::write_ok(out);
        default:
            // Extensions are unsupported; returning OK + null binder crashes AOSP GnssHal wrappers
            // that construct AIDL extension wrappers around @nullable interfaces without a null check.
            return nestbox::aidl::write_unsupported(out);
    }
}

} // namespace

int main() {
    signal(SIGPIPE, SIG_IGN);
    nestbox::aidl::start_thread_pool(4);

    g_cb_cls = AIBinder_Class_define(kIgnssCbDesc, noop_on_create, noop_on_destroy, noop_on_transact);
    AIBinder_Class* cls = AIBinder_Class_define(kIgnssDesc, gnss_on_create, gnss_on_destroy, gnss_on_transact);
    if (!cls) {
        ALOGW("Failed to define IGnss AIBinder_Class");
        return 1;
    }
    AIBinder* binder = AIBinder_new(cls, &g_gnss);
    binder_status_t st = nestbox::aidl::add_service(binder, "android.hardware.gnss.IGnss/default");
    ALOGI("AServiceManager_addService(android.hardware.gnss.IGnss/default) -> %d", st);
    AIBinder_decStrong(binder);

    g_gnss.worker = std::thread(gnss_worker_loop);
    nestbox::aidl::join_thread_pool();
    g_gnss.alive = false;
    if (g_gnss.worker.joinable()) g_gnss.worker.join();
    return 0;
}
