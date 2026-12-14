/*
 * NestBox Custom ROM Bluetooth HCI AIDL HAL (android.hardware.bluetooth-service.nestbox)
 *
 * Bridges Android 13's Bluetooth stack (IBluetoothHci) to NestBox's HwBridgeServer
 * over NB_CH_BT.
 */

#define LOG_TAG "nestbox-bt-hal"

#include "../common/nb_hw_client.h"
#include "../common/nb_json.h"

#include <aidl/android/hardware/bluetooth/BnBluetoothHci.h>
#include <aidl/android/hardware/bluetooth/IBluetoothHciCallbacks.h>
#include <aidl/android/hardware/bluetooth/Status.h>
#include <android/binder_manager.h>
#include <android/binder_process.h>
#include <log/log.h>

#include <mutex>
#include <string>
#include <vector>

namespace aidl::android::hardware::bluetooth {

class NestboxBluetoothHci : public BnBluetoothHci {
public:
    NestboxBluetoothHci() = default;

    ndk::ScopedAStatus initialize(const std::shared_ptr<IBluetoothHciCallbacks>& cb) override {
        std::lock_guard<std::mutex> lock(mu_);
        cb_ = cb;
        const bool ok = client_.connect("bt");
        if (cb_) {
            nestbox::hw::Frame reply;
            bool enabled = false;
            if (ok && client_.request(NB_CH_BT, NB_OP_BT_GET_STATE, "{}", reply)) {
                const std::string body(reply.payload.begin(), reply.payload.end());
                enabled = nestbox::json::boolean(body, "enabled", false);
            }
            cb_->initializationComplete(enabled ? Status::SUCCESS : Status::INITIALIZATION_ERROR);
        }
        return ndk::ScopedAStatus::ok();
    }

    ndk::ScopedAStatus sendHciCommand(const std::vector<uint8_t>& packet) override {
        return forward_hci(packet);
    }
    ndk::ScopedAStatus sendAclData(const std::vector<uint8_t>& packet) override {
        return forward_hci(packet);
    }
    ndk::ScopedAStatus sendScoData(const std::vector<uint8_t>& packet) override {
        return forward_hci(packet);
    }
    ndk::ScopedAStatus sendIsoData(const std::vector<uint8_t>& packet) override {
        return forward_hci(packet);
    }

    ndk::ScopedAStatus close() override {
        client_.disconnect();
        std::lock_guard<std::mutex> lock(mu_);
        cb_.reset();
        return ndk::ScopedAStatus::ok();
    }

private:
    ndk::ScopedAStatus forward_hci(const std::vector<uint8_t>& packet) {
        nestbox::hw::Frame reply;
        client_.request(NB_CH_BT, NB_OP_BT_HCI_PACKET,
                        "{\"len\":" + std::to_string(packet.size()) + "}", reply);
        return ndk::ScopedAStatus::ok();
    }

    std::mutex mu_;
    std::shared_ptr<IBluetoothHciCallbacks> cb_;
    nestbox::hw::Client client_;
};

} // namespace aidl::android::hardware::bluetooth

int main() {
    ABinderProcess_setThreadPoolMaxThreadCount(2);
    auto bt = ndk::SharedRefBase::make<aidl::android::hardware::bluetooth::NestboxBluetoothHci>();
    const std::string instance =
        std::string(aidl::android::hardware::bluetooth::NestboxBluetoothHci::descriptor) + "/default";
    binder_status_t st = AServiceManager_addService(bt->asBinder().get(), instance.c_str());
    ALOGI("Registered %s: %d", instance.c_str(), st);
    ABinderProcess_joinThreadPool();
    return 1;
}
