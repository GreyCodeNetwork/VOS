/*
 * VOS Custom ROM GNSS AIDL HAL (android.hardware.gnss-service.vos)
 *
 * Bridges Android 13's LocationManagerService (IGnss / IGnssCallback) to
 * VOS's GnssBridge over NB_CH_GNSS. Because fixes arrive through the real
 * GNSS HAL, Location.isMock() / isFromMockProvider() stays false for both host
 * GPS passthrough and spoofed/joystick coordinates.
 *
 * Built inside LineageOS 20 (device/vos/emulator) via Android.bp below.
 */

#define LOG_TAG "vos-gnss-hal"

#include "../common/nb_hw_client.h"
#include "../common/nb_json.h"

#include <aidl/android/hardware/gnss/BnGnss.h>
#include <aidl/android/hardware/gnss/GnssLocation.h>
#include <aidl/android/hardware/gnss/IGnssCallback.h>
#include <android/binder_manager.h>
#include <android/binder_process.h>
#include <log/log.h>

#include <atomic>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <string>
#include <thread>
#include <unistd.h>

namespace aidl::android::hardware::gnss {

class VosGnss : public BnGnss {
public:
    VosGnss() = default;
    ~VosGnss() override { stop(); }

    ndk::ScopedAStatus setCallback(const std::shared_ptr<IGnssCallback>& callback) override {
        std::lock_guard<std::mutex> lock(mu_);
        cb_ = callback;
        if (cb_) {
            cb_->gnssSetCapabilitiesCb(IGnssCallback::CAPABILITY_SCHEDULING |
                                       IGnssCallback::CAPABILITY_SATELLITE_PVT);
            IGnssCallback::GnssSystemInfo info{};
            info.yearOfHw = 2023;
            info.name = "VOS Virtual GNSS";
            cb_->gnssSetSystemInfoCb(info);
        }
        return ndk::ScopedAStatus::ok();
    }

    ndk::ScopedAStatus start() override {
        if (running_.exchange(true)) return ndk::ScopedAStatus::ok();
        worker_ = std::thread(&VosGnss::loop, this);
        return ndk::ScopedAStatus::ok();
    }

    ndk::ScopedAStatus stop() override {
        running_.store(false);
        client_.disconnect();
        if (worker_.joinable()) worker_.join();
        return ndk::ScopedAStatus::ok();
    }

    ndk::ScopedAStatus setPositionMode(const PositionModeOptions& options) override {
        interval_ms_.store(std::max(200, options.minIntervalMs));
        return ndk::ScopedAStatus::ok();
    }

    ndk::ScopedAStatus injectTime(int64_t, int64_t, int32_t) override { return ndk::ScopedAStatus::ok(); }
    ndk::ScopedAStatus injectLocation(const GnssLocation&) override { return ndk::ScopedAStatus::ok(); }
    ndk::ScopedAStatus injectBestLocation(const GnssLocation&) override { return ndk::ScopedAStatus::ok(); }
    ndk::ScopedAStatus deleteAidingData(GnssAidingData) override { return ndk::ScopedAStatus::ok(); }

    ndk::ScopedAStatus startSvStatus() override { sv_enabled_.store(true); return ndk::ScopedAStatus::ok(); }
    ndk::ScopedAStatus stopSvStatus() override { sv_enabled_.store(false); return ndk::ScopedAStatus::ok(); }
    ndk::ScopedAStatus startNmea() override { nmea_enabled_.store(true); return ndk::ScopedAStatus::ok(); }
    ndk::ScopedAStatus stopNmea() override { nmea_enabled_.store(false); return ndk::ScopedAStatus::ok(); }

private:
    void loop() {
        while (running_.load()) {
            if (!client_.is_connected()) {
                if (!client_.connect("gnss")) {
                    sleep(1);
                    continue;
                }
                client_.send(NB_CH_GNSS, NB_OP_GNSS_START,
                             "{\"intervalMs\":" + std::to_string(interval_ms_.load()) + "}");
            }
            vos::hw::Frame f;
            if (!client_.recv(f, 2000)) {
                if (!client_.send(NB_CH_SYSTEM, NB_OP_SYS_PING, "{}")) client_.disconnect();
                continue;
            }
            if (f.hdr.channel != NB_CH_GNSS || f.hdr.op != NB_OP_GNSS_FIX) continue;
            const std::string body(f.payload.begin(), f.payload.end());
            if (vos::json::str(body, "mode") == "off") continue;

            GnssLocation loc{};
            loc.gnssLocationFlags = GnssLocation::HAS_LAT_LONG | GnssLocation::HAS_ALTITUDE |
                                    GnssLocation::HAS_SPEED | GnssLocation::HAS_BEARING |
                                    GnssLocation::HAS_HORIZONTAL_ACCURACY;
            loc.latitudeDegrees = vos::json::num(body, "lat");
            loc.longitudeDegrees = vos::json::num(body, "lng");
            loc.altitudeMeters = vos::json::num(body, "alt", 35.0);
            loc.speedMetersPerSec = static_cast<float>(vos::json::num(body, "speed", 0.0));
            loc.bearingDegrees = static_cast<float>(vos::json::num(body, "bearing", 0.0));
            loc.horizontalAccuracyMeters = static_cast<float>(vos::json::num(body, "accuracy", 5.0));
            loc.timestampMillis = static_cast<int64_t>(vos::json::num(body, "timeMs"));

            std::shared_ptr<IGnssCallback> cb;
            {
                std::lock_guard<std::mutex> lock(mu_);
                cb = cb_;
            }
            if (cb) {
                cb->gnssLocationCb(loc);
                if (nmea_enabled_.load()) {
                    const std::string nmea = vos::json::str(body, "nmea");
                    if (!nmea.empty()) cb->gnssNmeaCb(loc.timestampMillis, nmea);
                }
            }
        }
    }

    std::mutex mu_;
    std::shared_ptr<IGnssCallback> cb_;
    vos::hw::Client client_;
    std::atomic<bool> running_{false};
    std::atomic<bool> sv_enabled_{false};
    std::atomic<bool> nmea_enabled_{false};
    std::atomic<int> interval_ms_{1000};
    std::thread worker_;
};

} // namespace aidl::android::hardware::gnss

int main() {
    ABinderProcess_setThreadPoolMaxThreadCount(4);
    auto gnss = ndk::SharedRefBase::make<aidl::android::hardware::gnss::VosGnss>();
    const std::string instance = std::string(aidl::android::hardware::gnss::VosGnss::descriptor) + "/default";
    binder_status_t st = AServiceManager_addService(gnss->asBinder().get(), instance.c_str());
    ALOGI("Registered %s: %d", instance.c_str(), st);
    ABinderProcess_joinThreadPool();
    return 1;
}
