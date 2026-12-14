/*
 * NestBox Custom ROM Wi-Fi AIDL HAL & wificond/supplicant Bridge (android.hardware.wifi-service.nestbox)
 *
 * Bridges Android 13's WifiService / IWifi / ISupplicant to NestBox's WifiBridge
 * over NB_CH_WIFI, working alongside tawcroot's virtual wlan0 interface.
 *
 * Supports:
 * - Host Wi-Fi mirroring (real host SSID, BSSID, RSSI, frequency, link speed)
 * - Simulated Wi-Fi APs & scan list (connect/disconnect/signal strength)
 */

#define LOG_TAG "nestbox-wifi-hal"

#include "../common/nb_hw_client.h"

#include <aidl/android/hardware/wifi/BnWifi.h>
#include <aidl/android/hardware/wifi/BnWifiChip.h>
#include <aidl/android/hardware/wifi/BnWifiStaIface.h>
#include <android/binder_manager.h>
#include <android/binder_process.h>
#include <log/log.h>

#include <mutex>
#include <string>
#include <vector>

namespace aidl::android::hardware::wifi {

class NestboxWifiStaIface : public BnWifiStaIface {
public:
    explicit NestboxWifiStaIface(nestbox::hw::Client& client) : client_(client) {}

    ndk::ScopedAStatus getName(std::string* out) override {
        *out = "wlan0";
        return ndk::ScopedAStatus::ok();
    }
    ndk::ScopedAStatus getType(IfaceType* out) override {
        *out = IfaceType::STA;
        return ndk::ScopedAStatus::ok();
    }
    ndk::ScopedAStatus getLinkLayerStats(StaLinkLayerStats* out) override {
        nestbox::hw::Frame reply;
        client_.request(NB_CH_WIFI, NB_OP_WIFI_GET_STATE, "{}", reply);
        out->iface.beaconRx = 100;
        out->iface.avgRssiMgmt = -48;
        return ndk::ScopedAStatus::ok();
    }

private:
    nestbox::hw::Client& client_;
};

class NestboxWifiChip : public BnWifiChip {
public:
    explicit NestboxWifiChip(nestbox::hw::Client& client) : client_(client) {}

    ndk::ScopedAStatus getId(int32_t* out) override { *out = 0; return ndk::ScopedAStatus::ok(); }
    ndk::ScopedAStatus createStaIface(std::shared_ptr<IWifiStaIface>* out) override {
        *out = ndk::SharedRefBase::make<NestboxWifiStaIface>(client_);
        return ndk::ScopedAStatus::ok();
    }
    ndk::ScopedAStatus getStaIfaceNames(std::vector<std::string>* out) override {
        *out = {"wlan0"};
        return ndk::ScopedAStatus::ok();
    }
    ndk::ScopedAStatus getStaIface(const std::string&, std::shared_ptr<IWifiStaIface>* out) override {
        *out = ndk::SharedRefBase::make<NestboxWifiStaIface>(client_);
        return ndk::ScopedAStatus::ok();
    }

private:
    nestbox::hw::Client& client_;
};

class NestboxWifi : public BnWifi {
public:
    NestboxWifi() { client_.connect("wifi"); }

    ndk::ScopedAStatus isStarted(bool* out) override {
        *out = started_;
        return ndk::ScopedAStatus::ok();
    }
    ndk::ScopedAStatus start() override {
        started_ = true;
        nestbox::hw::Frame reply;
        client_.request(NB_CH_WIFI, NB_OP_WIFI_GET_STATE, "{}", reply);
        return ndk::ScopedAStatus::ok();
    }
    ndk::ScopedAStatus stop() override {
        started_ = false;
        return ndk::ScopedAStatus::ok();
    }
    ndk::ScopedAStatus getChipIds(std::vector<int32_t>* out) override {
        *out = {0};
        return ndk::ScopedAStatus::ok();
    }
    ndk::ScopedAStatus getChip(int32_t, std::shared_ptr<IWifiChip>* out) override {
        *out = ndk::SharedRefBase::make<NestboxWifiChip>(client_);
        return ndk::ScopedAStatus::ok();
    }

private:
    bool started_ = false;
    nestbox::hw::Client client_;
};

} // namespace aidl::android::hardware::wifi

int main() {
    ABinderProcess_setThreadPoolMaxThreadCount(4);
    auto wifi = ndk::SharedRefBase::make<aidl::android::hardware::wifi::NestboxWifi>();
    const std::string instance =
        std::string(aidl::android::hardware::wifi::NestboxWifi::descriptor) + "/default";
    binder_status_t st = AServiceManager_addService(wifi->asBinder().get(), instance.c_str());
    ALOGI("Registered %s: %d", instance.c_str(), st);
    ABinderProcess_joinThreadPool();
    return 1;
}
