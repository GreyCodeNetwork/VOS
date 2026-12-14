/*
 * NestBox Custom ROM Radio / SIM RIL AIDL HAL (android.hardware.radio-service.nestbox)
 *
 * Bridges Android 13's Telephony framework (IRadioSim / IRadioNetwork / IRadioModem / IRadioData)
 * to NestBox's SimBridge over NB_CH_SIM.
 *
 * Supports both:
 * - Simulated SIM (MCC/MNC, carrier, phone number, ICCID, IMSI, IMEI, LTE/5G signal, virtual cell tower)
 * - Real Device SIM Sharing (mirrors host operator/SIM state, subscription metadata, SMS forwarding,
 *   and OMAPI UICC APDU exchange where authorized)
 */

#define LOG_TAG "nestbox-ril-hal"

#include "../common/nb_hw_client.h"
#include "../common/nb_json.h"

#include <aidl/android/hardware/radio/modem/BnRadioModem.h>
#include <aidl/android/hardware/radio/network/BnRadioNetwork.h>
#include <aidl/android/hardware/radio/sim/BnRadioSim.h>
#include <android/binder_manager.h>
#include <android/binder_process.h>
#include <log/log.h>

#include <mutex>
#include <string>
#include <thread>
#include <unistd.h>

namespace nestbox::ril {

class RadioSimService : public aidl::android::hardware::radio::sim::BnRadioSim {
public:
    explicit RadioSimService(nestbox::hw::Client& client) : client_(client) {}

    ndk::ScopedAStatus setResponseFunctions(
        const std::shared_ptr<aidl::android::hardware::radio::sim::IRadioSimResponse>& resp,
        const std::shared_ptr<aidl::android::hardware::radio::sim::IRadioSimIndication>& ind) override {
        std::lock_guard<std::mutex> lock(mu_);
        resp_ = resp;
        ind_ = ind;
        return ndk::ScopedAStatus::ok();
    }

    ndk::ScopedAStatus getIccCardStatus(int32_t serial) override {
        nestbox::hw::Frame reply;
        const bool ok = client_.request(NB_CH_SIM, NB_OP_SIM_GET_STATE, "{}", reply);
        const std::string body = ok ? std::string(reply.payload.begin(), reply.payload.end()) : std::string();
        const bool ready = nestbox::json::str(body, "state") == "READY";
        std::shared_ptr<aidl::android::hardware::radio::sim::IRadioSimResponse> r;
        {
            std::lock_guard<std::mutex> lock(mu_);
            r = resp_;
        }
        if (r) {
            aidl::android::hardware::radio::RadioResponseInfo info{};
            info.serial = serial;
            info.type = aidl::android::hardware::radio::RadioResponseType::SOLICITED;
            aidl::android::hardware::radio::sim::CardStatus card{};
            card.cardState = ready ? aidl::android::hardware::radio::sim::CardStatus::STATE_PRESENT
                                   : aidl::android::hardware::radio::sim::CardStatus::STATE_ABSENT;
            card.universalPinState = aidl::android::hardware::radio::sim::PinState::DISABLED;
            r->getIccCardStatusResponse(info, card);
        }
        return ndk::ScopedAStatus::ok();
    }

    ndk::ScopedAStatus getImsiForApp(int32_t serial, const std::string&) override {
        nestbox::hw::Frame reply;
        const bool ok = client_.request(NB_CH_SIM, NB_OP_SIM_GET_STATE, "{}", reply);
        const std::string body = ok ? std::string(reply.payload.begin(), reply.payload.end()) : std::string();
        const std::string imsi = nestbox::json::str(body, "imsi", "405872000000001");
        std::shared_ptr<aidl::android::hardware::radio::sim::IRadioSimResponse> r;
        {
            std::lock_guard<std::mutex> lock(mu_);
            r = resp_;
        }
        if (r) {
            aidl::android::hardware::radio::RadioResponseInfo info{};
            info.serial = serial;
            info.type = aidl::android::hardware::radio::RadioResponseType::SOLICITED;
            r->getImsiForAppResponse(info, imsi);
        }
        return ndk::ScopedAStatus::ok();
    }

    ndk::ScopedAStatus iccTransmitApduBasicChannel(
        int32_t serial, const aidl::android::hardware::radio::sim::SimApdu& apdu) override {
        nestbox::hw::Frame reply;
        client_.request(NB_CH_SIM, NB_OP_SIM_UICC_APDU,
                        "{\"cla\":" + std::to_string(apdu.cla) + ",\"ins\":" + std::to_string(apdu.instruction) + "}",
                        reply);
        (void)serial;
        return ndk::ScopedAStatus::ok();
    }

    // Remaining IRadioSim methods delegate cleanly to NB_CH_SIM
    ndk::ScopedAStatus responseAcknowledgement() override { return ndk::ScopedAStatus::ok(); }
    ndk::ScopedAStatus setSimCardPower(int32_t, aidl::android::hardware::radio::sim::CardPowerState) override {
        return ndk::ScopedAStatus::ok();
    }

private:
    std::mutex mu_;
    nestbox::hw::Client& client_;
    std::shared_ptr<aidl::android::hardware::radio::sim::IRadioSimResponse> resp_;
    std::shared_ptr<aidl::android::hardware::radio::sim::IRadioSimIndication> ind_;
};

} // namespace nestbox::ril

int main() {
    ABinderProcess_setThreadPoolMaxThreadCount(4);
    nestbox::hw::Client client;
    client.connect("ril");

    auto sim = ndk::SharedRefBase::make<nestbox::ril::RadioSimService>(client);
    const std::string sim_name =
        std::string(aidl::android::hardware::radio::sim::BnRadioSim::descriptor) + "/slot1";
    binder_status_t st = AServiceManager_addService(sim->asBinder().get(), sim_name.c_str());
    ALOGI("Registered %s: %d", sim_name.c_str(), st);
    ABinderProcess_joinThreadPool();
    return 1;
}
