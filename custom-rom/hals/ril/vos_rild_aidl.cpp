/*
 * vos-rild-aidl: Standalone NDK AIDL Radio HAL v4 service for Android 14+ (A15/A16/A17).
 *
 * Serves:
 *   - android.hardware.radio.modem.IRadioModem/slot1
 *   - android.hardware.radio.sim.IRadioSim/slot1
 *   - android.hardware.radio.network.IRadioNetwork/slot1
 *   - android.hardware.radio.data.IRadioData/slot1
 *   - android.hardware.radio.voice.IRadioVoice/slot1
 *   - android.hardware.radio.messaging.IRadioMessaging/slot1
 *
 * Bridges Android's Telephony framework (via /dev/binder) directly to VOS's SimBridge
 * (NB_CH_SIM), enabling simulated SIM card status, carrier name, MCC/MNC, IMSI/ICCID/IMEI,
 * signal strength, and 5G/LTE/3G/2G network type badges on Android 16 and 17 (which removed
 * support for HIDL IRadio < 1.4).
 *
 * Wire layouts & transaction codes match AOSP frozen AIDL v4 (extracted from A16 framework.jar).
 * Compatibility matrices 202404 (A15), 202504 (A16), and 202604 (A17) all accept version 4.
 */

#include "../common/nb_aidl_util.h"
#include "../common/nb_hw_client.h"
#include "../common/nb_json.h"

#include <algorithm>
#include <android/log.h>
#include <atomic>
#include <cctype>
#include <chrono>
#include <cstdio>
#include <csignal>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <string>
#include <thread>
#include <unistd.h>

#define ALOGI(...) __android_log_print(ANDROID_LOG_INFO, "vos-rild-aidl", __VA_ARGS__)
#define ALOGW(...) __android_log_print(ANDROID_LOG_WARN, "vos-rild-aidl", __VA_ARGS__)

namespace {

constexpr int32_t kRadioVersion = 4;

// Interface descriptors & A16 v4 hashes (from framework.jar classes2.dex)
constexpr const char* kModemDesc = "android.hardware.radio.modem.IRadioModem";
constexpr const char* kModemRespDesc = "android.hardware.radio.modem.IRadioModemResponse";
constexpr const char* kModemIndDesc = "android.hardware.radio.modem.IRadioModemIndication";
constexpr const char* kModemHash = "787419262f7c39ea36c0fbe22681bada95d1f97b";

constexpr const char* kSimDesc = "android.hardware.radio.sim.IRadioSim";
constexpr const char* kSimRespDesc = "android.hardware.radio.sim.IRadioSimResponse";
constexpr const char* kSimIndDesc = "android.hardware.radio.sim.IRadioSimIndication";
constexpr const char* kSimHash = "fc1a19a4f86a58981158cc8d956763c9d8ace630";

constexpr const char* kNetDesc = "android.hardware.radio.network.IRadioNetwork";
constexpr const char* kNetRespDesc = "android.hardware.radio.network.IRadioNetworkResponse";
constexpr const char* kNetIndDesc = "android.hardware.radio.network.IRadioNetworkIndication";
constexpr const char* kNetHash = "5867b4f5be491ec815fafea8a3f268b0295427df";

constexpr const char* kDataDesc = "android.hardware.radio.data.IRadioData";
constexpr const char* kDataRespDesc = "android.hardware.radio.data.IRadioDataResponse";
constexpr const char* kDataIndDesc = "android.hardware.radio.data.IRadioDataIndication";
constexpr const char* kDataHash = "70713939dbe39fdbd3a294b3a3e3d2842b3bf4eb";

constexpr const char* kVoiceDesc = "android.hardware.radio.voice.IRadioVoice";
constexpr const char* kVoiceRespDesc = "android.hardware.radio.voice.IRadioVoiceResponse";
constexpr const char* kVoiceIndDesc = "android.hardware.radio.voice.IRadioVoiceIndication";
constexpr const char* kVoiceHash = "576f05d082e9269bcf773b0c9b9112d507ab4b9a";

constexpr const char* kMsgDesc = "android.hardware.radio.messaging.IRadioMessaging";
constexpr const char* kMsgRespDesc = "android.hardware.radio.messaging.IRadioMessagingResponse";
constexpr const char* kMsgIndDesc = "android.hardware.radio.messaging.IRadioMessagingIndication";
constexpr const char* kMsgHash = "b28416394e6595c08e97c0473855eb05eed1baed";

constexpr const char* kConfigDesc = "android.hardware.radio.config.IRadioConfig";
constexpr const char* kConfigRespDesc = "android.hardware.radio.config.IRadioConfigResponse";
constexpr const char* kConfigIndDesc = "android.hardware.radio.config.IRadioConfigIndication";
constexpr const char* kConfigHash = "fc7eeb47f5238e538dead4af7575507920c359f7";

// Constants matching AOSP android.hardware.radio.*
constexpr int32_t RADIO_RESPONSE_SOLICITED = 0;
constexpr int32_t RADIO_INDICATION_UNSOLICITED = 0;
constexpr int32_t RADIO_ERR_NONE = 0;
constexpr int32_t RADIO_ERR_REQUEST_NOT_SUPPORTED = 6;
constexpr int32_t RADIO_ERR_NO_SUCH_ELEMENT = 17;
constexpr int32_t RADIO_STATE_OFF = 0;
constexpr int32_t RADIO_STATE_ON = 10;

constexpr int32_t CARD_STATE_ABSENT = 0;
constexpr int32_t CARD_STATE_PRESENT = 1;
constexpr int32_t PIN_STATE_DISABLED = 3;
constexpr int32_t APP_TYPE_USIM = 2;
constexpr int32_t APP_STATE_READY = 5;

constexpr int32_t REG_HOME = 1;
constexpr int32_t REG_NOT_REG = 0;
constexpr int32_t RAT_LTE = 14;
constexpr int32_t RAT_NR = 20;
constexpr int32_t RAT_UMTS = 3;
constexpr int32_t RAT_EDGE = 2;

constexpr int32_t CELL_ID_NONE = 0;
constexpr int32_t CELL_ID_GSM = 1;
constexpr int32_t CELL_ID_WCDMA = 2;
constexpr int32_t CELL_ID_LTE = 5;
constexpr int32_t CELL_ID_NR = 6;

constexpr int32_t IMEI_PRIMARY = 1;
constexpr int32_t OPERATOR_STATUS_CURRENT = 2;

// Bitmask for RAF (RadioAccessFamily) allowing GSM|UMTS|LTE|NR
constexpr int32_t RAF_ALL_COMMON = (1 << 0) | (1 << 1) | (1 << 2) | (1 << 3) | (1 << 8) |
                                   (1 << 9) | (1 << 10) | (1 << 11) | (1 << 13) | (1 << 14) |
                                   (1 << 15) | (1 << 18) | (1 << 19);

// Transaction codes (from A16 framework.jar)
namespace tx {
// IRadioModem
constexpr transaction_code_t MODEM_ENABLE = 1;
constexpr transaction_code_t MODEM_GET_BASEBAND = 2;
constexpr transaction_code_t MODEM_GET_DEVICE_ID = 3;
constexpr transaction_code_t MODEM_GET_STACK_STATUS = 6;
constexpr transaction_code_t MODEM_ACK = 13;
constexpr transaction_code_t MODEM_SET_POWER = 16;
constexpr transaction_code_t MODEM_SET_RESP = 17;
constexpr transaction_code_t MODEM_GET_IMEI = 18;
// IRadioModemResponse
constexpr transaction_code_t MODEM_R_ENABLE = 2;
constexpr transaction_code_t MODEM_R_BASEBAND = 3;
constexpr transaction_code_t MODEM_R_DEVICE_ID = 4;
constexpr transaction_code_t MODEM_R_STACK_STATUS = 7;
constexpr transaction_code_t MODEM_R_SET_POWER = 16;
constexpr transaction_code_t MODEM_R_GET_IMEI = 17;
// IRadioModemIndication
constexpr transaction_code_t MODEM_I_RADIO_STATE = 4;
constexpr transaction_code_t MODEM_I_RIL_CONNECTED = 5;

// IRadioSim
constexpr transaction_code_t SIM_ARE_UICC_ENABLED = 1;
constexpr transaction_code_t SIM_GET_ALLOWED_CARRIERS = 5;
constexpr transaction_code_t SIM_GET_FACILITY_LOCK = 8;
constexpr transaction_code_t SIM_GET_CARD_STATUS = 9;
constexpr transaction_code_t SIM_GET_IMSI = 10;
constexpr transaction_code_t SIM_GET_PB_CAP = 11;
constexpr transaction_code_t SIM_CLOSE_CHANNEL = 13;
constexpr transaction_code_t SIM_ICC_IO = 14;
constexpr transaction_code_t SIM_OPEN_CHANNEL = 15;
constexpr transaction_code_t SIM_TRANSMIT_BASIC = 16;
constexpr transaction_code_t SIM_TRANSMIT_LOGICAL = 17;
constexpr transaction_code_t SIM_ACK = 20;
constexpr transaction_code_t SIM_SET_RESP = 28;
constexpr transaction_code_t SIM_SET_CARD_POWER = 29;
constexpr transaction_code_t SIM_SET_UICC_SUB = 30;
constexpr transaction_code_t SIM_CLOSE_CHANNEL_SESSION = 37;
// IRadioSimResponse
constexpr transaction_code_t SIM_R_ARE_UICC_ENABLED = 2;
constexpr transaction_code_t SIM_R_ALLOWED_CARRIERS = 6;
constexpr transaction_code_t SIM_R_FACILITY_LOCK = 9;
constexpr transaction_code_t SIM_R_CARD_STATUS = 10;
constexpr transaction_code_t SIM_R_IMSI = 11;
constexpr transaction_code_t SIM_R_PB_CAP = 12;
constexpr transaction_code_t SIM_R_CLOSE_CHANNEL = 14;
constexpr transaction_code_t SIM_R_ICC_IO = 15;
constexpr transaction_code_t SIM_R_OPEN_CHANNEL = 16;
constexpr transaction_code_t SIM_R_TRANSMIT_BASIC = 17;
constexpr transaction_code_t SIM_R_TRANSMIT_LOGICAL = 18;
constexpr transaction_code_t SIM_R_SET_CARD_POWER = 28;
constexpr transaction_code_t SIM_R_SET_UICC_SUB = 29;
constexpr transaction_code_t SIM_R_CLOSE_CHANNEL_SESSION = 36;
// IRadioSimIndication
constexpr transaction_code_t SIM_I_STATUS_CHANGED = 6;

// IRadioNetwork
constexpr transaction_code_t NET_GET_ALLOWED_TYPES = 1;
constexpr transaction_code_t NET_GET_BARRING = 4;
constexpr transaction_code_t NET_GET_DATA_REG = 7;
constexpr transaction_code_t NET_GET_IMS_REG = 8;
constexpr transaction_code_t NET_GET_SEL_MODE = 9;
constexpr transaction_code_t NET_GET_OPERATOR = 10;
constexpr transaction_code_t NET_GET_SIGNAL = 11;
constexpr transaction_code_t NET_GET_VOICE_RAT = 13;
constexpr transaction_code_t NET_GET_VOICE_REG = 14;
constexpr transaction_code_t NET_ACK = 16;
constexpr transaction_code_t NET_SET_ALLOWED_TYPES = 17;
constexpr transaction_code_t NET_SET_SEL_AUTO = 25;
constexpr transaction_code_t NET_SET_RESP = 28;
constexpr transaction_code_t NET_SET_SIG_CRITERIA = 29;
// IRadioNetworkResponse
constexpr transaction_code_t NET_R_ALLOWED_TYPES = 2;
constexpr transaction_code_t NET_R_BARRING = 5;
constexpr transaction_code_t NET_R_DATA_REG = 8;
constexpr transaction_code_t NET_R_IMS_REG = 9;
constexpr transaction_code_t NET_R_SEL_MODE = 10;
constexpr transaction_code_t NET_R_OPERATOR = 11;
constexpr transaction_code_t NET_R_SIGNAL = 12;
constexpr transaction_code_t NET_R_VOICE_RAT = 14;
constexpr transaction_code_t NET_R_VOICE_REG = 15;
constexpr transaction_code_t NET_R_SET_ALLOWED_TYPES = 17;
constexpr transaction_code_t NET_R_SET_SEL_AUTO = 25;
constexpr transaction_code_t NET_R_SET_SIG_CRITERIA = 28;
// IRadioNetworkIndication
constexpr transaction_code_t NET_I_SIGNAL = 6;
constexpr transaction_code_t NET_I_STATE_CHANGED = 9;

// IRadioData
constexpr transaction_code_t DATA_DEACTIVATE = 3;
constexpr transaction_code_t DATA_GET_CALL_LIST = 4;
constexpr transaction_code_t DATA_ACK = 7;
constexpr transaction_code_t DATA_SET_ALLOWED = 8;
constexpr transaction_code_t DATA_SET_PROFILE = 9;
constexpr transaction_code_t DATA_SET_INITIAL_APN = 11;
constexpr transaction_code_t DATA_SET_RESP = 12;
constexpr transaction_code_t DATA_SETUP_CALL = 13;
constexpr transaction_code_t DATA_SET_USER_DATA_ENABLED = 17;
constexpr transaction_code_t DATA_SET_USER_DATA_ROAMING = 18;
// IRadioDataResponse
constexpr transaction_code_t DATA_R_DEACTIVATE = 4;
constexpr transaction_code_t DATA_R_GET_CALL_LIST = 5;
constexpr transaction_code_t DATA_R_SET_ALLOWED = 8;
constexpr transaction_code_t DATA_R_SET_PROFILE = 9;
constexpr transaction_code_t DATA_R_SET_INITIAL_APN = 11;
constexpr transaction_code_t DATA_R_SETUP_CALL = 12;
constexpr transaction_code_t DATA_R_SET_USER_DATA_ENABLED = 16;
constexpr transaction_code_t DATA_R_SET_USER_DATA_ROAMING = 17;
// IRadioDataIndication
constexpr transaction_code_t DATA_I_CALL_LIST = 1;

// IRadioVoice
constexpr transaction_code_t VOICE_GET_CALLS = 12;
constexpr transaction_code_t VOICE_GET_MUTE = 14;
constexpr transaction_code_t VOICE_GET_PRIVACY = 15;
constexpr transaction_code_t VOICE_ACK = 23;
constexpr transaction_code_t VOICE_SET_MUTE = 32;
constexpr transaction_code_t VOICE_SET_RESP = 34;
// IRadioVoiceResponse
constexpr transaction_code_t VOICE_R_GET_CALLS = 13;
constexpr transaction_code_t VOICE_R_GET_MUTE = 15;
constexpr transaction_code_t VOICE_R_GET_PRIVACY = 16;
constexpr transaction_code_t VOICE_R_SET_MUTE = 32;

// IRadioMessaging
constexpr transaction_code_t MSG_GET_SMSC = 8;
constexpr transaction_code_t MSG_ACK = 10;
constexpr transaction_code_t MSG_SET_RESP = 20;
// IRadioMessagingResponse
constexpr transaction_code_t MSG_R_GET_SMSC = 9;

// IRadioConfig
constexpr transaction_code_t CONFIG_GET_HAL_CAPS = 1;
constexpr transaction_code_t CONFIG_GET_NUM_MODEMS = 2;
constexpr transaction_code_t CONFIG_GET_PHONE_CAP = 3;
constexpr transaction_code_t CONFIG_GET_SLOTS_STATUS = 4;
constexpr transaction_code_t CONFIG_SET_NUM_MODEMS = 5;
constexpr transaction_code_t CONFIG_SET_PREF_DATA = 6;
constexpr transaction_code_t CONFIG_SET_RESP = 7;
constexpr transaction_code_t CONFIG_SET_SLOTS_MAP = 8;
constexpr transaction_code_t CONFIG_GET_SIMUL_CALLING = 9;
constexpr transaction_code_t CONFIG_GET_SIM_TYPE = 10;
constexpr transaction_code_t CONFIG_SET_SIM_TYPE = 11;
// IRadioConfigResponse
constexpr transaction_code_t CONFIG_R_HAL_CAPS = 1;
constexpr transaction_code_t CONFIG_R_NUM_MODEMS = 2;
constexpr transaction_code_t CONFIG_R_PHONE_CAP = 3;
constexpr transaction_code_t CONFIG_R_SLOTS_STATUS = 4;
constexpr transaction_code_t CONFIG_R_SET_NUM_MODEMS = 5;
constexpr transaction_code_t CONFIG_R_SET_PREF_DATA = 6;
constexpr transaction_code_t CONFIG_R_SET_SLOTS_MAP = 7;
constexpr transaction_code_t CONFIG_R_SIMUL_CALLING = 8;
constexpr transaction_code_t CONFIG_R_SIM_TYPE = 9;
constexpr transaction_code_t CONFIG_R_SET_SIM_TYPE = 10;
} // namespace tx

struct SimState {
    bool ready = true;
    bool radio_on = true;
    std::string carrier = "Jio 4G";
    std::string mcc = "405";
    std::string mnc = "872";
    std::string country = "in";
    std::string phone = "+919876500001";
    std::string iccid = "8991872000000000001";
    std::string imsi = "405872000000001";
    std::string imei = "358240051111110";
    std::string net_type = "LTE";
    int32_t signal_dbm = -75;
    int32_t allowed_types = RAF_ALL_COMMON;

    bool operator==(const SimState& o) const {
        return ready == o.ready && radio_on == o.radio_on && carrier == o.carrier &&
               mcc == o.mcc && mnc == o.mnc && iccid == o.iccid && imsi == o.imsi &&
               imei == o.imei && net_type == o.net_type && signal_dbm == o.signal_dbm;
    }
    bool operator!=(const SimState& o) const { return !(*this == o); }
};

struct CbSlot {
    std::mutex mu;
    AIBinder* resp = nullptr;
    AIBinder* ind = nullptr;
    AIBinder_Class* resp_cls = nullptr;
    AIBinder_Class* ind_cls = nullptr;

    void set(AIBinder* r, AIBinder* i) {
        std::lock_guard<std::mutex> lock(mu);
        if (resp) AIBinder_decStrong(resp);
        if (ind) AIBinder_decStrong(ind);
        resp = r;
        ind = i;
        if (resp && resp_cls) AIBinder_associateClass(resp, resp_cls);
        if (ind && ind_cls) AIBinder_associateClass(ind, ind_cls);
    }

    AIBinder* get_resp() {
        std::lock_guard<std::mutex> lock(mu);
        if (resp) {
            if (resp_cls) AIBinder_associateClass(resp, resp_cls);
            AIBinder_incStrong(resp);
        }
        return resp;
    }

    AIBinder* get_ind() {
        std::lock_guard<std::mutex> lock(mu);
        if (ind) {
            if (ind_cls) AIBinder_associateClass(ind, ind_cls);
            AIBinder_incStrong(ind);
        }
        return ind;
    }
};

std::mutex g_sim_mu;
SimState g_sim;
std::atomic<bool> g_alive{true};
std::atomic<bool> g_data_active{false};

CbSlot g_modem_cb, g_sim_cb, g_net_cb, g_data_cb, g_voice_cb, g_msg_cb, g_config_cb;

void* noop_on_create(void* a) { return a; }
void noop_on_destroy(void*) {}
binder_status_t noop_on_transact(AIBinder*, transaction_code_t, const AParcel*, AParcel*) {
    return STATUS_UNKNOWN_TRANSACTION;
}

SimState snap() {
    std::lock_guard<std::mutex> lock(g_sim_mu);
    return g_sim;
}

int32_t rat_of(const SimState& s) {
    if (s.net_type == "NR") return RAT_NR;
    if (s.net_type == "LTE") return RAT_LTE;
    if (s.net_type == "GSM") return RAT_EDGE;
    return RAT_UMTS;
}

template <typename WriteFn>
void send_oneway(AIBinder* target, transaction_code_t code, WriteFn&& fn) {
    if (!target) return;
    AParcel* in = nullptr;
    AParcel* out = nullptr;
    if (AIBinder_prepareTransaction(target, &in) == STATUS_OK) {
        if (fn(in) == STATUS_OK) {
            AIBinder_transact(target, code, &in, &out, FLAG_ONEWAY);
        } else {
            AParcel_delete(in);
        }
        if (out) AParcel_delete(out);
    }
    AIBinder_decStrong(target);
}

binder_status_t write_resp_info(AParcel* p, int32_t serial, int32_t err = RADIO_ERR_NONE) {
    binder_status_t st = AParcel_writeInt32(p, 1); // non-null TypedObject
    if (st != STATUS_OK) return st;
    return vos::aidl::write_parcelable(p, [serial, err](AParcel* inner) {
        binder_status_t r = AParcel_writeInt32(inner, RADIO_RESPONSE_SOLICITED);
        if (r == STATUS_OK) r = AParcel_writeInt32(inner, serial);
        if (r == STATUS_OK) r = AParcel_writeInt32(inner, err);
        return r;
    });
}

binder_status_t write_null_str(AParcel* p) {
    return AParcel_writeString(p, nullptr, -1);
}

binder_status_t write_operator_info(AParcel* p, const SimState& s) {
    binder_status_t st = AParcel_writeInt32(p, 1);
    if (st != STATUS_OK) return st;
    const std::string plmn = s.mcc + s.mnc;
    return vos::aidl::write_parcelable(p, [&](AParcel* o) {
        binder_status_t r = vos::aidl::write_str(o, s.carrier);
        if (r == STATUS_OK) r = vos::aidl::write_str(o, s.carrier);
        if (r == STATUS_OK) r = vos::aidl::write_str(o, plmn);
        if (r == STATUS_OK) r = AParcel_writeInt32(o, OPERATOR_STATUS_CURRENT);
        return r;
    });
}

binder_status_t write_cell_identity(AParcel* p, const SimState& s) {
    const int32_t rat = rat_of(s);
    if (rat == RAT_NR) {
        binder_status_t st = AParcel_writeInt32(p, CELL_ID_NR);
        if (st != STATUS_OK) return st;
        st = AParcel_writeInt32(p, 1); // non-null CellIdentityNr
        if (st != STATUS_OK) return st;
        return vos::aidl::write_parcelable(p, [&](AParcel* c) {
            binder_status_t r = vos::aidl::write_str(c, s.mcc);
            if (r == STATUS_OK) r = vos::aidl::write_str(c, s.mnc);
            if (r == STATUS_OK) r = AParcel_writeInt64(c, 123456789LL); // nci
            if (r == STATUS_OK) r = AParcel_writeInt32(c, 101);         // pci
            if (r == STATUS_OK) r = AParcel_writeInt32(c, 1001);        // tac
            if (r == STATUS_OK) r = AParcel_writeInt32(c, 632628);      // nrarfcn (n78)
            if (r == STATUS_OK) r = write_operator_info(c, s);
            if (r == STATUS_OK) r = AParcel_writeInt32(c, 0);           // additionalPlmns[]
            if (r == STATUS_OK) r = AParcel_writeInt32(c, 0);           // bands[]
            return r;
        });
    }
    if (rat == RAT_LTE) {
        binder_status_t st = AParcel_writeInt32(p, CELL_ID_LTE);
        if (st != STATUS_OK) return st;
        st = AParcel_writeInt32(p, 1); // non-null CellIdentityLte
        if (st != STATUS_OK) return st;
        return vos::aidl::write_parcelable(p, [&](AParcel* c) {
            binder_status_t r = vos::aidl::write_str(c, s.mcc);
            if (r == STATUS_OK) r = vos::aidl::write_str(c, s.mnc);
            if (r == STATUS_OK) r = AParcel_writeInt32(c, 123456);  // ci
            if (r == STATUS_OK) r = AParcel_writeInt32(c, 101);     // pci
            if (r == STATUS_OK) r = AParcel_writeInt32(c, 1001);    // tac
            if (r == STATUS_OK) r = AParcel_writeInt32(c, 1300);    // earfcn (B3)
            if (r == STATUS_OK) r = write_operator_info(c, s);
            if (r == STATUS_OK) r = AParcel_writeInt32(c, 20000);   // bandwidth kHz
            if (r == STATUS_OK) r = AParcel_writeInt32(c, 0);       // additionalPlmns[]
            if (r == STATUS_OK) r = AParcel_writeInt32(c, 0);       // csgInfo = null
            if (r == STATUS_OK) r = AParcel_writeInt32(c, 0);       // bands[]
            return r;
        });
    }
    if (rat == RAT_EDGE) {
        binder_status_t st = AParcel_writeInt32(p, CELL_ID_GSM);
        if (st != STATUS_OK) return st;
        st = AParcel_writeInt32(p, 1);
        if (st != STATUS_OK) return st;
        return vos::aidl::write_parcelable(p, [&](AParcel* c) {
            binder_status_t r = vos::aidl::write_str(c, s.mcc);
            if (r == STATUS_OK) r = vos::aidl::write_str(c, s.mnc);
            if (r == STATUS_OK) r = AParcel_writeInt32(c, 1001); // lac
            if (r == STATUS_OK) r = AParcel_writeInt32(c, 1234); // cid
            if (r == STATUS_OK) r = AParcel_writeInt32(c, 50);   // arfcn
            if (r == STATUS_OK) r = AParcel_writeByte(c, 1);     // bsic
            if (r == STATUS_OK) r = write_operator_info(c, s);
            if (r == STATUS_OK) r = AParcel_writeInt32(c, 0);    // additionalPlmns[]
            return r;
        });
    }
    // WCDMA / UMTS (3G)
    binder_status_t st = AParcel_writeInt32(p, CELL_ID_WCDMA);
    if (st != STATUS_OK) return st;
    st = AParcel_writeInt32(p, 1);
    if (st != STATUS_OK) return st;
    return vos::aidl::write_parcelable(p, [&](AParcel* c) {
        binder_status_t r = vos::aidl::write_str(c, s.mcc);
        if (r == STATUS_OK) r = vos::aidl::write_str(c, s.mnc);
        if (r == STATUS_OK) r = AParcel_writeInt32(c, 1001); // lac
        if (r == STATUS_OK) r = AParcel_writeInt32(c, 12345);// cid
        if (r == STATUS_OK) r = AParcel_writeInt32(c, 101);  // psc
        if (r == STATUS_OK) r = AParcel_writeInt32(c, 10700);// uarfcn
        if (r == STATUS_OK) r = write_operator_info(c, s);
        if (r == STATUS_OK) r = AParcel_writeInt32(c, 0);    // additionalPlmns[]
        if (r == STATUS_OK) r = AParcel_writeInt32(c, 0);    // csgInfo = null
        return r;
    });
}

binder_status_t write_reg_state(AParcel* p, const SimState& s) {
    const bool registered = s.ready && s.radio_on;
    const int32_t reg = registered ? REG_HOME : REG_NOT_REG;
    const int32_t rat = registered ? rat_of(s) : 0;
    const std::string plmn = s.mcc + s.mnc;

    binder_status_t st = AParcel_writeInt32(p, 1);
    if (st != STATUS_OK) return st;
    return vos::aidl::write_parcelable(p, [&](AParcel* regp) {
        binder_status_t r = AParcel_writeInt32(regp, reg);
        if (r == STATUS_OK) r = AParcel_writeInt32(regp, rat);
        if (r == STATUS_OK) r = AParcel_writeInt32(regp, 0); // reasonForDenial
        if (r == STATUS_OK) {
            r = AParcel_writeInt32(regp, 1); // non-null CellIdentity
            if (r == STATUS_OK) {
                r = registered ? write_cell_identity(regp, s) : AParcel_writeInt32(regp, CELL_ID_NONE);
                if (r == STATUS_OK && !registered) r = AParcel_writeBool(regp, false);
            }
        }
        if (r == STATUS_OK) r = registered ? vos::aidl::write_str(regp, plmn) : write_null_str(regp);
        if (r == STATUS_OK) {
            // AccessTechnologySpecificInfo union: noinit(0) + bool(false)
            r = AParcel_writeInt32(regp, 1); // non-null TypedObject
            if (r == STATUS_OK) r = AParcel_writeInt32(regp, 0); // _tag = noinit
            if (r == STATUS_OK) r = AParcel_writeBool(regp, false);
        }
        return r;
    });
}

binder_status_t write_signal_strength(AParcel* p, const SimState& s) {
    const int32_t pos_dbm = (s.signal_dbm < 0) ? -s.signal_dbm : 75;
    const int32_t rsrp = (pos_dbm < 44) ? 44 : ((pos_dbm > 140) ? 140 : pos_dbm);
    const int32_t asu = (113 - pos_dbm) / 2;
    const int32_t gsm_sig = (asu < 0) ? 0 : ((asu > 31) ? 31 : asu);
    const int32_t rat = rat_of(s);
    const int32_t invalid = 0x7FFFFFFF;

    binder_status_t st = AParcel_writeInt32(p, 1);
    if (st != STATUS_OK) return st;
    return vos::aidl::write_parcelable(p, [&](AParcel* ss) {
        // 1. gsm
        binder_status_t r = AParcel_writeInt32(ss, 1);
        if (r == STATUS_OK) r = vos::aidl::write_parcelable(ss, [&](AParcel* g) {
            binder_status_t x = AParcel_writeInt32(g, (rat == RAT_EDGE) ? gsm_sig : 99);
            if (x == STATUS_OK) x = AParcel_writeInt32(g, 99);
            if (x == STATUS_OK) x = AParcel_writeInt32(g, invalid);
            return x;
        });
        // 2. cdma
        if (r == STATUS_OK) r = AParcel_writeInt32(ss, 1);
        if (r == STATUS_OK) r = vos::aidl::write_parcelable(ss, [&](AParcel* c) {
            binder_status_t x = AParcel_writeInt32(c, -1);
            if (x == STATUS_OK) x = AParcel_writeInt32(c, -1);
            return x;
        });
        // 3. evdo
        if (r == STATUS_OK) r = AParcel_writeInt32(ss, 1);
        if (r == STATUS_OK) r = vos::aidl::write_parcelable(ss, [&](AParcel* e) {
            binder_status_t x = AParcel_writeInt32(e, -1);
            if (x == STATUS_OK) x = AParcel_writeInt32(e, -1);
            if (x == STATUS_OK) x = AParcel_writeInt32(e, -1);
            return x;
        });
        // 4. lte
        if (r == STATUS_OK) r = AParcel_writeInt32(ss, 1);
        if (r == STATUS_OK) r = vos::aidl::write_parcelable(ss, [&](AParcel* l) {
            const bool active = (rat == RAT_LTE);
            binder_status_t x = AParcel_writeInt32(l, active ? gsm_sig : 99);
            if (x == STATUS_OK) x = AParcel_writeInt32(l, active ? rsrp : invalid);
            if (x == STATUS_OK) x = AParcel_writeInt32(l, active ? 10 : invalid);  // rsrq
            if (x == STATUS_OK) x = AParcel_writeInt32(l, active ? 180 : invalid); // rssnr (18.0 dB)
            if (x == STATUS_OK) x = AParcel_writeInt32(l, active ? 12 : invalid);  // cqi
            if (x == STATUS_OK) x = AParcel_writeInt32(l, invalid);                // timingAdvance
            if (x == STATUS_OK) x = AParcel_writeInt32(l, invalid);                // cqiTableIndex
            return x;
        });
        // 5. tdscdma
        if (r == STATUS_OK) r = AParcel_writeInt32(ss, 1);
        if (r == STATUS_OK) r = vos::aidl::write_parcelable(ss, [&](AParcel* t) {
            binder_status_t x = AParcel_writeInt32(t, 99);
            if (x == STATUS_OK) x = AParcel_writeInt32(t, 99);
            if (x == STATUS_OK) x = AParcel_writeInt32(t, 255);
            return x;
        });
        // 6. wcdma
        if (r == STATUS_OK) r = AParcel_writeInt32(ss, 1);
        if (r == STATUS_OK) r = vos::aidl::write_parcelable(ss, [&](AParcel* w) {
            const bool active = (rat == RAT_UMTS);
            binder_status_t x = AParcel_writeInt32(w, active ? gsm_sig : 99);
            if (x == STATUS_OK) x = AParcel_writeInt32(w, 99);
            if (x == STATUS_OK) x = AParcel_writeInt32(w, active ? (rsrp - 24) : 255);
            if (x == STATUS_OK) x = AParcel_writeInt32(w, 255);
            return x;
        });
        // 7. nr
        if (r == STATUS_OK) r = AParcel_writeInt32(ss, 1);
        if (r == STATUS_OK) r = vos::aidl::write_parcelable(ss, [&](AParcel* n) {
            const bool active = (rat == RAT_NR);
            binder_status_t x = AParcel_writeInt32(n, active ? rsrp : invalid);
            if (x == STATUS_OK) x = AParcel_writeInt32(n, active ? 10 : invalid);
            if (x == STATUS_OK) x = AParcel_writeInt32(n, active ? 20 : invalid);
            if (x == STATUS_OK) x = AParcel_writeInt32(n, invalid);
            if (x == STATUS_OK) x = AParcel_writeInt32(n, invalid);
            if (x == STATUS_OK) x = AParcel_writeInt32(n, invalid);
            if (x == STATUS_OK) x = AParcel_writeInt32(n, invalid);
            if (x == STATUS_OK) {
                const int8_t empty = 0;
                x = AParcel_writeByteArray(n, &empty, 0); // csiCqiReport (non-null empty)
            }
            if (x == STATUS_OK) x = AParcel_writeInt32(n, invalid);          // timingAdvance
            return x;
        });
        return r;
    });
}

binder_status_t write_card_status(AParcel* p, const SimState& s) {
    binder_status_t st = AParcel_writeInt32(p, 1);
    if (st != STATUS_OK) return st;
    return vos::aidl::write_parcelable(p, [&](AParcel* c) {
        binder_status_t r = AParcel_writeInt32(c, s.ready ? CARD_STATE_PRESENT : CARD_STATE_ABSENT);
        if (r == STATUS_OK) r = AParcel_writeInt32(c, PIN_STATE_DISABLED);
        if (r == STATUS_OK) r = AParcel_writeInt32(c, s.ready ? 0 : -1); // gsmUmtsSubscriptionAppIndex
        if (r == STATUS_OK) r = AParcel_writeInt32(c, -1);               // cdmaSubscriptionAppIndex
        if (r == STATUS_OK) r = AParcel_writeInt32(c, -1);               // imsSubscriptionAppIndex
        if (r == STATUS_OK) {
            if (s.ready) {
                r = AParcel_writeInt32(c, 1); // applications.length = 1
                if (r == STATUS_OK) r = AParcel_writeInt32(c, 1); // element[0] non-null
                if (r == STATUS_OK) r = vos::aidl::write_parcelable(c, [&](AParcel* a) {
                    binder_status_t x = AParcel_writeInt32(a, APP_TYPE_USIM);
                    if (x == STATUS_OK) x = AParcel_writeInt32(a, APP_STATE_READY);
                    if (x == STATUS_OK) x = AParcel_writeInt32(a, 0); // persoSubstate UNKNOWN
                    if (x == STATUS_OK) x = vos::aidl::write_str(a, "A0000000871002");
                    if (x == STATUS_OK) x = vos::aidl::write_str(a, s.carrier);
                    if (x == STATUS_OK) x = AParcel_writeBool(a, false);
                    if (x == STATUS_OK) x = AParcel_writeInt32(a, PIN_STATE_DISABLED);
                    if (x == STATUS_OK) x = AParcel_writeInt32(a, PIN_STATE_DISABLED);
                    return x;
                });
            } else {
                r = AParcel_writeInt32(c, 0);
            }
        }
        if (r == STATUS_OK) r = vos::aidl::write_str(c, "");
        if (r == STATUS_OK) r = vos::aidl::write_str(c, s.ready ? s.iccid : "");
        if (r == STATUS_OK) r = vos::aidl::write_str(c, ""); // eid
        if (r == STATUS_OK) {
            r = AParcel_writeInt32(c, 1); // slotMap non-null
            if (r == STATUS_OK) r = vos::aidl::write_parcelable(c, [](AParcel* sm) {
                binder_status_t x = AParcel_writeInt32(sm, 0); // physicalSlotId
                if (x == STATUS_OK) x = AParcel_writeInt32(sm, 0); // portId
                return x;
            });
        }
        if (r == STATUS_OK) r = AParcel_writeInt32(c, 0); // supportedMepMode = NONE
        return r;
    });
}

std::string to_hex(const uint8_t* data, size_t len) {
    static const char* kHex = "0123456789ABCDEF";
    std::string out;
    out.reserve(len * 2);
    for (size_t i = 0; i < len; ++i) {
        out.push_back(kHex[(data[i] >> 4) & 0xF]);
        out.push_back(kHex[data[i] & 0xF]);
    }
    return out;
}

void build_icc_io_reply(const SimState& s, int32_t cmd, int32_t file_id, int32_t& sw1, int32_t& sw2, std::string& hex) {
    sw1 = 0x6A;
    sw2 = 0x82;
    hex.clear();
    if (!s.ready) return;

    if (cmd == 0xC0) { // GET_RESPONSE (SIM file size header)
        uint8_t f[15]{};
        int len = 0;
        uint8_t structure = 0x00; // transparent
        uint8_t rec_len = 0x00;
        if (file_id == 0x2FE2) len = 10;
        else if (file_id == 0x6F07) len = 9;
        else if (file_id == 0x6F38) len = 4;
        else if (file_id == 0x6F46) len = 17;
        else if (file_id == 0x6FAD) len = 4;
        else if (file_id == 0x6F3E) len = 16;
        else if (file_id == 0x6F40) { len = 28; structure = 0x01; rec_len = 28; }
        else return;
        f[2] = static_cast<uint8_t>((len >> 8) & 0xFF);
        f[3] = static_cast<uint8_t>(len & 0xFF);
        f[4] = static_cast<uint8_t>((file_id >> 8) & 0xFF);
        f[5] = static_cast<uint8_t>(file_id & 0xFF);
        f[6] = 0x04; // EF
        f[12] = 0x01;
        f[13] = structure;
        f[14] = rec_len;
        sw1 = 0x90;
        sw2 = 0x00;
        hex = to_hex(f, sizeof(f));
        return;
    }

    if (cmd == 0xB0) { // READ_BINARY
        if (file_id == 0x2FE2) { // EF_ICCID
            uint8_t b[10];
            memset(b, 0xFF, sizeof(b));
            for (size_t i = 0; i < 20 && i < s.iccid.size(); ++i) {
                const uint8_t d = static_cast<uint8_t>(isdigit(static_cast<unsigned char>(s.iccid[i])) ? (s.iccid[i] - '0') : 0xF);
                if ((i & 1) == 0) b[i / 2] = static_cast<uint8_t>((b[i / 2] & 0xF0) | d);
                else b[i / 2] = static_cast<uint8_t>((b[i / 2] & 0x0F) | (d << 4));
            }
            sw1 = 0x90; sw2 = 0x00;
            hex = to_hex(b, sizeof(b));
        } else if (file_id == 0x6F07) { // EF_IMSI
            std::string digits;
            for (char c : s.imsi) if (isdigit(static_cast<unsigned char>(c))) digits.push_back(c);
            uint8_t b[9];
            memset(b, 0xFF, sizeof(b));
            const size_t n = std::min<size_t>(15, digits.size());
            if (n > 0) {
                b[0] = static_cast<uint8_t>((n + 1 + 1) / 2);
                const uint8_t d0 = static_cast<uint8_t>(digits[0] - '0');
                b[1] = static_cast<uint8_t>((d0 << 4) | ((n & 1) ? 0x08 : 0x00) | 0x01);
                for (size_t i = 1; i < n; ++i) {
                    const uint8_t d = static_cast<uint8_t>(digits[i] - '0');
                    const size_t k = i - 1;
                    if ((k & 1) == 0) b[2 + k / 2] = static_cast<uint8_t>((b[2 + k / 2] & 0xF0) | d);
                    else b[2 + k / 2] = static_cast<uint8_t>((b[2 + k / 2] & 0x0F) | (d << 4));
                }
            }
            sw1 = 0x90; sw2 = 0x00;
            hex = to_hex(b, sizeof(b));
        } else if (file_id == 0x6F38) { // EF_UST / EF_SST
            const uint8_t b[4] = {0xFF, 0xFF, 0xFF, 0xFF};
            sw1 = 0x90; sw2 = 0x00;
            hex = to_hex(b, sizeof(b));
        } else if (file_id == 0x6F46) { // EF_SPN
            uint8_t b[17];
            memset(b, 0xFF, sizeof(b));
            b[0] = 0x00; // display condition
            for (size_t i = 0; i < 16 && i < s.carrier.size(); ++i) {
                b[1 + i] = static_cast<uint8_t>(s.carrier[i]);
            }
            sw1 = 0x90; sw2 = 0x00;
            hex = to_hex(b, sizeof(b));
        } else if (file_id == 0x6FAD) { // EF_AD
            uint8_t b[4] = {0x00, 0x00, 0x00, static_cast<uint8_t>(s.mnc.size() == 3 ? 3 : 2)};
            sw1 = 0x90; sw2 = 0x00;
            hex = to_hex(b, sizeof(b));
        } else if (file_id == 0x6F3E) { // EF_GID1
            uint8_t b[16];
            memset(b, 0xFF, sizeof(b));
            sw1 = 0x90; sw2 = 0x00;
            hex = to_hex(b, sizeof(b));
        }
    } else if (cmd == 0xB2 && file_id == 0x6F40) { // READ_RECORD EF_MSISDN (28 bytes)
        uint8_t b[28];
        memset(b, 0xFF, sizeof(b));
        std::string digits;
        for (char c : s.phone) if (isdigit(static_cast<unsigned char>(c))) digits.push_back(c);
        if (!digits.empty()) {
            const size_t n = std::min<size_t>(20, digits.size());
            const uint8_t bcd_bytes = static_cast<uint8_t>((n + 1) / 2);
            b[14] = static_cast<uint8_t>(1 + bcd_bytes);
            b[15] = (!s.phone.empty() && s.phone[0] == '+') ? 0x91 : 0x81;
            for (size_t i = 0; i < n; ++i) {
                const uint8_t d = static_cast<uint8_t>(digits[i] - '0');
                if ((i & 1) == 0) b[16 + i / 2] = static_cast<uint8_t>((b[16 + i / 2] & 0xF0) | d);
                else b[16 + i / 2] = static_cast<uint8_t>((b[16 + i / 2] & 0x0F) | (d << 4));
            }
        }
        sw1 = 0x90; sw2 = 0x00;
        hex = to_hex(b, sizeof(b));
    }
}

void push_indications(bool modem, bool sim, bool net, bool ril_connected = false) {
    const SimState s = snap();
    if (ril_connected) {
        send_oneway(g_modem_cb.get_ind(), tx::MODEM_I_RIL_CONNECTED, [](AParcel* p) {
            return AParcel_writeInt32(p, RADIO_INDICATION_UNSOLICITED);
        });
    }
    if (modem) {
        send_oneway(g_modem_cb.get_ind(), tx::MODEM_I_RADIO_STATE, [&](AParcel* p) {
            binder_status_t r = AParcel_writeInt32(p, RADIO_INDICATION_UNSOLICITED);
            if (r == STATUS_OK) r = AParcel_writeInt32(p, s.radio_on ? RADIO_STATE_ON : RADIO_STATE_OFF);
            return r;
        });
    }
    if (sim) {
        send_oneway(g_sim_cb.get_ind(), tx::SIM_I_STATUS_CHANGED, [](AParcel* p) {
            return AParcel_writeInt32(p, RADIO_INDICATION_UNSOLICITED);
        });
    }
    if (net) {
        send_oneway(g_net_cb.get_ind(), tx::NET_I_STATE_CHANGED, [](AParcel* p) {
            return AParcel_writeInt32(p, RADIO_INDICATION_UNSOLICITED);
        });
        send_oneway(g_net_cb.get_ind(), tx::NET_I_SIGNAL, [&](AParcel* p) {
            binder_status_t r = AParcel_writeInt32(p, RADIO_INDICATION_UNSOLICITED);
            if (r == STATUS_OK) r = write_signal_strength(p, s);
            return r;
        });
    }
}

void read_resp_ind(const AParcel* in, CbSlot& slot) {
    AIBinder* r = nullptr;
    AIBinder* i = nullptr;
    AParcel_readStrongBinder(in, &r);
    AParcel_readStrongBinder(in, &i);
    slot.set(r, i);
}

// ---------- onTransact implementations ----------

binder_status_t modem_on_transact(AIBinder*, transaction_code_t code, const AParcel* in, AParcel* out) {
    binder_status_t mst = STATUS_OK;
    if (vos::aidl::handle_meta_tx(code, out, kRadioVersion, kModemHash, mst)) return mst;

    int32_t serial = 0;
    switch (code) {
        case tx::MODEM_SET_RESP:
            ALOGI("IRadioModem::setResponseFunctions");
            read_resp_ind(in, g_modem_cb);
            std::thread([] {
                usleep(50000);
                push_indications(true, false, false, true);
            }).detach();
            return STATUS_OK;
        case tx::MODEM_ACK:
            return STATUS_OK;
        case tx::MODEM_SET_POWER: {
            bool on = true;
            AParcel_readInt32(in, &serial);
            AParcel_readBool(in, &on);
            bool changed = false;
            {
                std::lock_guard<std::mutex> lock(g_sim_mu);
                changed = (g_sim.radio_on != on);
                g_sim.radio_on = on;
            }
            ALOGI("MODEM_SET_POWER serial=%d on=%d changed=%d", serial, on ? 1 : 0, changed ? 1 : 0);
            send_oneway(g_modem_cb.get_resp(), tx::MODEM_R_SET_POWER, [serial](AParcel* p) {
                return write_resp_info(p, serial);
            });
            if (changed) {
                std::thread([on] { push_indications(true, false, on, false); }).detach();
            }
            return STATUS_OK;
        }
        case tx::MODEM_ENABLE: {
            bool en = true;
            AParcel_readInt32(in, &serial);
            AParcel_readBool(in, &en);
            send_oneway(g_modem_cb.get_resp(), tx::MODEM_R_ENABLE, [serial](AParcel* p) {
                return write_resp_info(p, serial);
            });
            return STATUS_OK;
        }
        case tx::MODEM_GET_STACK_STATUS:
            AParcel_readInt32(in, &serial);
            send_oneway(g_modem_cb.get_resp(), tx::MODEM_R_STACK_STATUS, [serial](AParcel* p) {
                binder_status_t r = write_resp_info(p, serial);
                if (r == STATUS_OK) r = AParcel_writeBool(p, true);
                return r;
            });
            return STATUS_OK;
        case tx::MODEM_GET_BASEBAND:
            AParcel_readInt32(in, &serial);
            send_oneway(g_modem_cb.get_resp(), tx::MODEM_R_BASEBAND, [serial](AParcel* p) {
                binder_status_t r = write_resp_info(p, serial);
                if (r == STATUS_OK) r = vos::aidl::write_str(p, "VOS-MODEM-1.0");
                return r;
            });
            return STATUS_OK;
        case tx::MODEM_GET_DEVICE_ID: {
            AParcel_readInt32(in, &serial);
            const SimState s = snap();
            send_oneway(g_modem_cb.get_resp(), tx::MODEM_R_DEVICE_ID, [serial, s](AParcel* p) {
                binder_status_t r = write_resp_info(p, serial);
                if (r == STATUS_OK) r = vos::aidl::write_str(p, s.imei);
                if (r == STATUS_OK) r = vos::aidl::write_str(p, "01");
                if (r == STATUS_OK) r = vos::aidl::write_str(p, "");
                if (r == STATUS_OK) r = vos::aidl::write_str(p, "");
                return r;
            });
            return STATUS_OK;
        }
        case tx::MODEM_GET_IMEI: {
            AParcel_readInt32(in, &serial);
            const SimState s = snap();
            send_oneway(g_modem_cb.get_resp(), tx::MODEM_R_GET_IMEI, [serial, s](AParcel* p) {
                binder_status_t r = write_resp_info(p, serial);
                if (r == STATUS_OK) r = AParcel_writeInt32(p, 1);
                if (r == STATUS_OK) r = vos::aidl::write_parcelable(p, [&](AParcel* ii) {
                    binder_status_t x = AParcel_writeInt32(ii, IMEI_PRIMARY);
                    if (x == STATUS_OK) x = vos::aidl::write_str(ii, s.imei);
                    if (x == STATUS_OK) x = vos::aidl::write_str(ii, "01");
                    return x;
                });
                return r;
            });
            return STATUS_OK;
        }
        default:
            return STATUS_OK;
    }
}

binder_status_t sim_on_transact(AIBinder*, transaction_code_t code, const AParcel* in, AParcel* out) {
    binder_status_t mst = STATUS_OK;
    if (vos::aidl::handle_meta_tx(code, out, kRadioVersion, kSimHash, mst)) return mst;

    int32_t serial = 0;
    switch (code) {
        case tx::SIM_SET_RESP:
            ALOGI("IRadioSim::setResponseFunctions");
            read_resp_ind(in, g_sim_cb);
            std::thread([] {
                usleep(80000);
                push_indications(false, true, false);
            }).detach();
            return STATUS_OK;
        case tx::SIM_ACK:
            return STATUS_OK;
        case tx::SIM_GET_CARD_STATUS: {
            AParcel_readInt32(in, &serial);
            const SimState s = snap();
            send_oneway(g_sim_cb.get_resp(), tx::SIM_R_CARD_STATUS, [serial, s](AParcel* p) {
                binder_status_t r = write_resp_info(p, serial);
                if (r == STATUS_OK) r = write_card_status(p, s);
                return r;
            });
            return STATUS_OK;
        }
        case tx::SIM_GET_IMSI: {
            AParcel_readInt32(in, &serial);
            const SimState s = snap();
            send_oneway(g_sim_cb.get_resp(), tx::SIM_R_IMSI, [serial, s](AParcel* p) {
                binder_status_t r = write_resp_info(p, serial);
                if (r == STATUS_OK) r = vos::aidl::write_str(p, s.imsi);
                return r;
            });
            return STATUS_OK;
        }
        case tx::SIM_ICC_IO: {
            AParcel_readInt32(in, &serial);
            int32_t non_null = 0, sz = 0, cmd = 0, file_id = 0;
            if (AParcel_readInt32(in, &non_null) == STATUS_OK && non_null != 0 &&
                AParcel_readInt32(in, &sz) == STATUS_OK && sz > 0) {
                AParcel_readInt32(in, &cmd);
                AParcel_readInt32(in, &file_id);
            }
            const SimState s = snap();
            int32_t sw1 = 0x6A, sw2 = 0x82;
            std::string hex;
            build_icc_io_reply(s, cmd, file_id, sw1, sw2, hex);
            ALOGI("iccIoForApp cmd=0x%x file=0x%x -> sw=%02x%02x len=%zu", cmd, file_id, sw1, sw2, hex.size());
            send_oneway(g_sim_cb.get_resp(), tx::SIM_R_ICC_IO, [serial, sw1, sw2, hex](AParcel* p) {
                binder_status_t r = write_resp_info(p, serial);
                if (r == STATUS_OK) r = AParcel_writeInt32(p, 1);
                if (r == STATUS_OK) r = vos::aidl::write_parcelable(p, [&](AParcel* io) {
                    binder_status_t x = AParcel_writeInt32(io, sw1);
                    if (x == STATUS_OK) x = AParcel_writeInt32(io, sw2);
                    if (x == STATUS_OK) x = vos::aidl::write_str(io, hex);
                    return x;
                });
                return r;
            });
            return STATUS_OK;
        }
        case tx::SIM_ARE_UICC_ENABLED:
            AParcel_readInt32(in, &serial);
            send_oneway(g_sim_cb.get_resp(), tx::SIM_R_ARE_UICC_ENABLED, [serial](AParcel* p) {
                binder_status_t r = write_resp_info(p, serial);
                if (r == STATUS_OK) r = AParcel_writeBool(p, true);
                return r;
            });
            return STATUS_OK;
        case tx::SIM_SET_CARD_POWER:
            AParcel_readInt32(in, &serial);
            send_oneway(g_sim_cb.get_resp(), tx::SIM_R_SET_CARD_POWER, [serial](AParcel* p) {
                return write_resp_info(p, serial);
            });
            return STATUS_OK;
        case tx::SIM_SET_UICC_SUB:
            AParcel_readInt32(in, &serial);
            send_oneway(g_sim_cb.get_resp(), tx::SIM_R_SET_UICC_SUB, [serial](AParcel* p) {
                return write_resp_info(p, serial);
            });
            return STATUS_OK;
        case tx::SIM_GET_FACILITY_LOCK:
            AParcel_readInt32(in, &serial);
            send_oneway(g_sim_cb.get_resp(), tx::SIM_R_FACILITY_LOCK, [serial](AParcel* p) {
                binder_status_t r = write_resp_info(p, serial);
                if (r == STATUS_OK) r = AParcel_writeInt32(p, 0);
                return r;
            });
            return STATUS_OK;
        case tx::SIM_GET_ALLOWED_CARRIERS:
            AParcel_readInt32(in, &serial);
            send_oneway(g_sim_cb.get_resp(), tx::SIM_R_ALLOWED_CARRIERS, [serial](AParcel* p) {
                binder_status_t r = write_resp_info(p, serial, RADIO_ERR_REQUEST_NOT_SUPPORTED);
                if (r == STATUS_OK) r = AParcel_writeInt32(p, 0); // null CarrierRestrictions
                if (r == STATUS_OK) r = AParcel_writeInt32(p, 0); // multiSimPolicy
                return r;
            });
            return STATUS_OK;
        case tx::SIM_GET_PB_CAP:
            AParcel_readInt32(in, &serial);
            send_oneway(g_sim_cb.get_resp(), tx::SIM_R_PB_CAP, [serial](AParcel* p) {
                binder_status_t r = write_resp_info(p, serial, RADIO_ERR_REQUEST_NOT_SUPPORTED);
                if (r == STATUS_OK) r = AParcel_writeInt32(p, 0); // null PhonebookCapacity
                return r;
            });
            return STATUS_OK;
        case tx::SIM_OPEN_CHANNEL:
            // Return NO_SUCH_ELEMENT so UiccCarrierPrivilegeRules finishes loading immediately
            // (empty access rules) and UiccProfile transitions READY -> LOADED.
            AParcel_readInt32(in, &serial);
            send_oneway(g_sim_cb.get_resp(), tx::SIM_R_OPEN_CHANNEL, [serial](AParcel* p) {
                binder_status_t r = write_resp_info(p, serial, RADIO_ERR_NO_SUCH_ELEMENT);
                if (r == STATUS_OK) r = AParcel_writeInt32(p, 0); // channelId
                static const int8_t empty[1] = {0};
                if (r == STATUS_OK) r = AParcel_writeByteArray(p, empty, 0); // non-null byte[0]
                return r;
            });
            return STATUS_OK;
        case tx::SIM_CLOSE_CHANNEL:
            AParcel_readInt32(in, &serial);
            send_oneway(g_sim_cb.get_resp(), tx::SIM_R_CLOSE_CHANNEL, [serial](AParcel* p) {
                return write_resp_info(p, serial);
            });
            return STATUS_OK;
        case tx::SIM_CLOSE_CHANNEL_SESSION:
            AParcel_readInt32(in, &serial);
            send_oneway(g_sim_cb.get_resp(), tx::SIM_R_CLOSE_CHANNEL_SESSION, [serial](AParcel* p) {
                return write_resp_info(p, serial);
            });
            return STATUS_OK;
        case tx::SIM_TRANSMIT_BASIC:
            AParcel_readInt32(in, &serial);
            send_oneway(g_sim_cb.get_resp(), tx::SIM_R_TRANSMIT_BASIC, [serial](AParcel* p) {
                binder_status_t r = write_resp_info(p, serial, RADIO_ERR_REQUEST_NOT_SUPPORTED);
                if (r == STATUS_OK) r = AParcel_writeInt32(p, 0); // null IccIoResult
                return r;
            });
            return STATUS_OK;
        case tx::SIM_TRANSMIT_LOGICAL:
            AParcel_readInt32(in, &serial);
            send_oneway(g_sim_cb.get_resp(), tx::SIM_R_TRANSMIT_LOGICAL, [serial](AParcel* p) {
                binder_status_t r = write_resp_info(p, serial, RADIO_ERR_REQUEST_NOT_SUPPORTED);
                if (r == STATUS_OK) r = AParcel_writeInt32(p, 0); // null IccIoResult
                return r;
            });
            return STATUS_OK;
        default:
            return STATUS_OK;
    }
}

binder_status_t net_on_transact(AIBinder*, transaction_code_t code, const AParcel* in, AParcel* out) {
    binder_status_t mst = STATUS_OK;
    if (vos::aidl::handle_meta_tx(code, out, kRadioVersion, kNetHash, mst)) return mst;

    int32_t serial = 0;
    switch (code) {
        case tx::NET_SET_RESP:
            ALOGI("IRadioNetwork::setResponseFunctions");
            read_resp_ind(in, g_net_cb);
            std::thread([] {
                usleep(120000);
                push_indications(false, false, true);
            }).detach();
            return STATUS_OK;
        case tx::NET_ACK:
            return STATUS_OK;
        case tx::NET_GET_OPERATOR: {
            AParcel_readInt32(in, &serial);
            const SimState s = snap();
            const std::string plmn = s.mcc + s.mnc;
            send_oneway(g_net_cb.get_resp(), tx::NET_R_OPERATOR, [serial, s, plmn](AParcel* p) {
                binder_status_t r = write_resp_info(p, serial);
                if (r == STATUS_OK) r = vos::aidl::write_str(p, s.carrier);
                if (r == STATUS_OK) r = vos::aidl::write_str(p, s.carrier);
                if (r == STATUS_OK) r = vos::aidl::write_str(p, plmn);
                return r;
            });
            return STATUS_OK;
        }
        case tx::NET_GET_VOICE_REG: {
            AParcel_readInt32(in, &serial);
            const SimState s = snap();
            send_oneway(g_net_cb.get_resp(), tx::NET_R_VOICE_REG, [serial, s](AParcel* p) {
                binder_status_t r = write_resp_info(p, serial);
                if (r == STATUS_OK) r = write_reg_state(p, s);
                return r;
            });
            return STATUS_OK;
        }
        case tx::NET_GET_DATA_REG: {
            AParcel_readInt32(in, &serial);
            const SimState s = snap();
            send_oneway(g_net_cb.get_resp(), tx::NET_R_DATA_REG, [serial, s](AParcel* p) {
                binder_status_t r = write_resp_info(p, serial);
                if (r == STATUS_OK) r = write_reg_state(p, s);
                return r;
            });
            return STATUS_OK;
        }
        case tx::NET_GET_SIGNAL: {
            AParcel_readInt32(in, &serial);
            const SimState s = snap();
            send_oneway(g_net_cb.get_resp(), tx::NET_R_SIGNAL, [serial, s](AParcel* p) {
                binder_status_t r = write_resp_info(p, serial);
                if (r == STATUS_OK) r = write_signal_strength(p, s);
                return r;
            });
            return STATUS_OK;
        }
        case tx::NET_GET_VOICE_RAT: {
            AParcel_readInt32(in, &serial);
            const SimState s = snap();
            send_oneway(g_net_cb.get_resp(), tx::NET_R_VOICE_RAT, [serial, s](AParcel* p) {
                binder_status_t r = write_resp_info(p, serial);
                if (r == STATUS_OK) r = AParcel_writeInt32(p, rat_of(s));
                return r;
            });
            return STATUS_OK;
        }
        case tx::NET_GET_SEL_MODE:
            AParcel_readInt32(in, &serial);
            send_oneway(g_net_cb.get_resp(), tx::NET_R_SEL_MODE, [serial](AParcel* p) {
                binder_status_t r = write_resp_info(p, serial);
                if (r == STATUS_OK) r = AParcel_writeBool(p, false); // automatic
                return r;
            });
            return STATUS_OK;
        case tx::NET_SET_SEL_AUTO:
            AParcel_readInt32(in, &serial);
            send_oneway(g_net_cb.get_resp(), tx::NET_R_SET_SEL_AUTO, [serial](AParcel* p) {
                return write_resp_info(p, serial);
            });
            return STATUS_OK;
        case tx::NET_GET_ALLOWED_TYPES: {
            AParcel_readInt32(in, &serial);
            const SimState s = snap();
            send_oneway(g_net_cb.get_resp(), tx::NET_R_ALLOWED_TYPES, [serial, s](AParcel* p) {
                binder_status_t r = write_resp_info(p, serial);
                if (r == STATUS_OK) r = AParcel_writeInt32(p, s.allowed_types);
                return r;
            });
            return STATUS_OK;
        }
        case tx::NET_SET_ALLOWED_TYPES: {
            int32_t mask = RAF_ALL_COMMON;
            AParcel_readInt32(in, &serial);
            AParcel_readInt32(in, &mask);
            {
                std::lock_guard<std::mutex> lock(g_sim_mu);
                g_sim.allowed_types = mask;
            }
            send_oneway(g_net_cb.get_resp(), tx::NET_R_SET_ALLOWED_TYPES, [serial](AParcel* p) {
                return write_resp_info(p, serial);
            });
            return STATUS_OK;
        }
        case tx::NET_GET_IMS_REG:
            AParcel_readInt32(in, &serial);
            send_oneway(g_net_cb.get_resp(), tx::NET_R_IMS_REG, [serial](AParcel* p) {
                binder_status_t r = write_resp_info(p, serial);
                if (r == STATUS_OK) r = AParcel_writeBool(p, false);
                if (r == STATUS_OK) r = AParcel_writeInt32(p, 1); // 3GPP
                return r;
            });
            return STATUS_OK;
        case tx::NET_GET_BARRING:
            AParcel_readInt32(in, &serial);
            send_oneway(g_net_cb.get_resp(), tx::NET_R_BARRING, [serial](AParcel* p) {
                binder_status_t r = write_resp_info(p, serial, RADIO_ERR_REQUEST_NOT_SUPPORTED);
                if (r == STATUS_OK) r = AParcel_writeInt32(p, 0); // null CellIdentity
                if (r == STATUS_OK) r = AParcel_writeInt32(p, 0); // empty BarringInfo[]
                return r;
            });
            return STATUS_OK;
        case tx::NET_SET_SIG_CRITERIA:
            AParcel_readInt32(in, &serial);
            send_oneway(g_net_cb.get_resp(), tx::NET_R_SET_SIG_CRITERIA, [serial](AParcel* p) {
                return write_resp_info(p, serial);
            });
            return STATUS_OK;
        default:
            return STATUS_OK;
    }
}

binder_status_t write_data_call_result(AParcel* p, bool active) {
    binder_status_t st = AParcel_writeInt32(p, 1);
    if (st != STATUS_OK) return st;
    return vos::aidl::write_parcelable(p, [active](AParcel* d) {
        binder_status_t r = AParcel_writeInt32(d, 0);          // cause = DataCallFailCause::NONE
        if (r == STATUS_OK) r = AParcel_writeInt64(d, -1);     // suggestedRetryTime
        if (r == STATUS_OK) r = AParcel_writeInt32(d, 1);      // cid = 1
        if (r == STATUS_OK) r = AParcel_writeInt32(d, active ? 2 : 0); // active = ACTIVE(2)
        if (r == STATUS_OK) r = AParcel_writeInt32(d, 0);      // type = PdpProtocolType::IP
        if (r == STATUS_OK) r = vos::aidl::write_str(d, "radio0");
        // addresses: LinkAddress[1] ("10.0.2.17/24") — distinct from eth0(.15) and wlan0(.16)
        if (r == STATUS_OK) r = AParcel_writeInt32(d, active ? 1 : 0);
        if (active && r == STATUS_OK) {
            r = AParcel_writeInt32(d, 1);
            if (r == STATUS_OK) r = vos::aidl::write_parcelable(d, [](AParcel* la) {
                binder_status_t x = vos::aidl::write_str(la, "10.0.2.17/24");
                if (x == STATUS_OK) x = AParcel_writeInt32(la, 0);   // addressProperties
                if (x == STATUS_OK) x = AParcel_writeInt64(la, -1);  // deprecationTime
                if (x == STATUS_OK) x = AParcel_writeInt64(la, -1);  // expirationTime
                return x;
            });
        }
        // dnses: String[]
        if (r == STATUS_OK) r = AParcel_writeInt32(d, active ? 2 : 0);
        if (active && r == STATUS_OK) r = vos::aidl::write_str(d, "8.8.8.8");
        if (active && r == STATUS_OK) r = vos::aidl::write_str(d, "1.1.1.1");
        // gateways: String[]
        if (r == STATUS_OK) r = AParcel_writeInt32(d, active ? 1 : 0);
        if (active && r == STATUS_OK) r = vos::aidl::write_str(d, "10.0.2.2");
        // pcscf: String[]
        if (r == STATUS_OK) r = AParcel_writeInt32(d, 0);
        if (r == STATUS_OK) r = AParcel_writeInt32(d, 1500);   // mtuV4
        if (r == STATUS_OK) r = AParcel_writeInt32(d, 1500);   // mtuV6
        if (r == STATUS_OK) r = AParcel_writeInt32(d, 0);      // defaultQos = null
        if (r == STATUS_OK) r = AParcel_writeInt32(d, 0);      // qosSessions = []
        if (r == STATUS_OK) r = AParcel_writeByte(d, 0);       // handoverFailureMode = LEGACY
        if (r == STATUS_OK) r = AParcel_writeInt32(d, 0);      // pduSessionId
        if (r == STATUS_OK) r = AParcel_writeInt32(d, 0);      // sliceInfo = null
        if (r == STATUS_OK) r = AParcel_writeInt32(d, 0);      // trafficDescriptors = []
        return r;
    });
}

void push_data_call_list(bool active) {
    send_oneway(g_data_cb.get_ind(), tx::DATA_I_CALL_LIST, [active](AParcel* p) {
        binder_status_t r = AParcel_writeInt32(p, RADIO_INDICATION_UNSOLICITED);
        if (r == STATUS_OK) r = AParcel_writeInt32(p, active ? 1 : 0);
        if (active && r == STATUS_OK) r = write_data_call_result(p, true);
        return r;
    });
}

binder_status_t data_on_transact(AIBinder*, transaction_code_t code, const AParcel* in, AParcel* out) {
    binder_status_t mst = STATUS_OK;
    if (vos::aidl::handle_meta_tx(code, out, kRadioVersion, kDataHash, mst)) return mst;

    int32_t serial = 0;
    switch (code) {
        case tx::DATA_SET_RESP:
            ALOGI("IRadioData::setResponseFunctions");
            read_resp_ind(in, g_data_cb);
            return STATUS_OK;
        case tx::DATA_ACK:
            return STATUS_OK;
        case tx::DATA_GET_CALL_LIST: {
            AParcel_readInt32(in, &serial);
            const bool active = g_data_active.load();
            send_oneway(g_data_cb.get_resp(), tx::DATA_R_GET_CALL_LIST, [serial, active](AParcel* p) {
                binder_status_t r = write_resp_info(p, serial);
                if (r == STATUS_OK) r = AParcel_writeInt32(p, active ? 1 : 0);
                if (active && r == STATUS_OK) r = write_data_call_result(p, true);
                return r;
            });
            return STATUS_OK;
        }
        case tx::DATA_SET_ALLOWED:
            AParcel_readInt32(in, &serial);
            send_oneway(g_data_cb.get_resp(), tx::DATA_R_SET_ALLOWED, [serial](AParcel* p) {
                return write_resp_info(p, serial);
            });
            return STATUS_OK;
        case tx::DATA_SET_PROFILE:
            AParcel_readInt32(in, &serial);
            send_oneway(g_data_cb.get_resp(), tx::DATA_R_SET_PROFILE, [serial](AParcel* p) {
                return write_resp_info(p, serial);
            });
            return STATUS_OK;
        case tx::DATA_SET_INITIAL_APN:
            AParcel_readInt32(in, &serial);
            send_oneway(g_data_cb.get_resp(), tx::DATA_R_SET_INITIAL_APN, [serial](AParcel* p) {
                return write_resp_info(p, serial);
            });
            return STATUS_OK;
        case tx::DATA_SETUP_CALL:
            AParcel_readInt32(in, &serial);
            ALOGI("IRadioData::setupDataCall serial=%d", serial);
            g_data_active = true;
            send_oneway(g_data_cb.get_resp(), tx::DATA_R_SETUP_CALL, [serial](AParcel* p) {
                binder_status_t r = write_resp_info(p, serial);
                if (r == STATUS_OK) r = write_data_call_result(p, true);
                return r;
            });
            std::thread([] { push_data_call_list(true); }).detach();
            return STATUS_OK;
        case tx::DATA_DEACTIVATE:
            AParcel_readInt32(in, &serial);
            ALOGI("IRadioData::deactivateDataCall serial=%d", serial);
            g_data_active = false;
            send_oneway(g_data_cb.get_resp(), tx::DATA_R_DEACTIVATE, [serial](AParcel* p) {
                return write_resp_info(p, serial);
            });
            std::thread([] { push_data_call_list(false); }).detach();
            return STATUS_OK;
        case tx::DATA_SET_USER_DATA_ENABLED:
            AParcel_readInt32(in, &serial);
            send_oneway(g_data_cb.get_resp(), tx::DATA_R_SET_USER_DATA_ENABLED, [serial](AParcel* p) {
                return write_resp_info(p, serial);
            });
            return STATUS_OK;
        case tx::DATA_SET_USER_DATA_ROAMING:
            AParcel_readInt32(in, &serial);
            send_oneway(g_data_cb.get_resp(), tx::DATA_R_SET_USER_DATA_ROAMING, [serial](AParcel* p) {
                return write_resp_info(p, serial);
            });
            return STATUS_OK;
        default:
            return STATUS_OK;
    }
}

binder_status_t voice_on_transact(AIBinder*, transaction_code_t code, const AParcel* in, AParcel* out) {
    binder_status_t mst = STATUS_OK;
    if (vos::aidl::handle_meta_tx(code, out, kRadioVersion, kVoiceHash, mst)) return mst;

    int32_t serial = 0;
    switch (code) {
        case tx::VOICE_SET_RESP:
            ALOGI("IRadioVoice::setResponseFunctions");
            read_resp_ind(in, g_voice_cb);
            return STATUS_OK;
        case tx::VOICE_ACK:
            return STATUS_OK;
        case tx::VOICE_GET_CALLS:
            AParcel_readInt32(in, &serial);
            send_oneway(g_voice_cb.get_resp(), tx::VOICE_R_GET_CALLS, [serial](AParcel* p) {
                binder_status_t r = write_resp_info(p, serial);
                if (r == STATUS_OK) r = AParcel_writeInt32(p, 0); // empty Call[]
                return r;
            });
            return STATUS_OK;
        case tx::VOICE_GET_MUTE:
            AParcel_readInt32(in, &serial);
            send_oneway(g_voice_cb.get_resp(), tx::VOICE_R_GET_MUTE, [serial](AParcel* p) {
                binder_status_t r = write_resp_info(p, serial);
                if (r == STATUS_OK) r = AParcel_writeBool(p, false);
                return r;
            });
            return STATUS_OK;
        case tx::VOICE_SET_MUTE:
            AParcel_readInt32(in, &serial);
            send_oneway(g_voice_cb.get_resp(), tx::VOICE_R_SET_MUTE, [serial](AParcel* p) {
                return write_resp_info(p, serial);
            });
            return STATUS_OK;
        case tx::VOICE_GET_PRIVACY:
            AParcel_readInt32(in, &serial);
            send_oneway(g_voice_cb.get_resp(), tx::VOICE_R_GET_PRIVACY, [serial](AParcel* p) {
                binder_status_t r = write_resp_info(p, serial);
                if (r == STATUS_OK) r = AParcel_writeBool(p, false);
                return r;
            });
            return STATUS_OK;
        default:
            return STATUS_OK;
    }
}

binder_status_t msg_on_transact(AIBinder*, transaction_code_t code, const AParcel* in, AParcel* out) {
    binder_status_t mst = STATUS_OK;
    if (vos::aidl::handle_meta_tx(code, out, kRadioVersion, kMsgHash, mst)) return mst;

    int32_t serial = 0;
    switch (code) {
        case tx::MSG_SET_RESP:
            ALOGI("IRadioMessaging::setResponseFunctions");
            read_resp_ind(in, g_msg_cb);
            return STATUS_OK;
        case tx::MSG_ACK:
            return STATUS_OK;
        case tx::MSG_GET_SMSC:
            AParcel_readInt32(in, &serial);
            send_oneway(g_msg_cb.get_resp(), tx::MSG_R_GET_SMSC, [serial](AParcel* p) {
                binder_status_t r = write_resp_info(p, serial);
                if (r == STATUS_OK) r = vos::aidl::write_str(p, "");
                return r;
            });
            return STATUS_OK;
        default:
            return STATUS_OK;
    }
}

binder_status_t config_on_transact(AIBinder*, transaction_code_t code, const AParcel* in, AParcel* out) {
    binder_status_t mst = STATUS_OK;
    if (vos::aidl::handle_meta_tx(code, out, kRadioVersion, kConfigHash, mst)) return mst;

    int32_t serial = 0;
    switch (code) {
        case tx::CONFIG_SET_RESP:
            ALOGI("IRadioConfig::setResponseFunctions");
            read_resp_ind(in, g_config_cb);
            return STATUS_OK;
        case tx::CONFIG_GET_HAL_CAPS:
            AParcel_readInt32(in, &serial);
            send_oneway(g_config_cb.get_resp(), tx::CONFIG_R_HAL_CAPS, [serial](AParcel* p) {
                binder_status_t r = write_resp_info(p, serial);
                if (r == STATUS_OK) r = AParcel_writeBool(p, false); // modemReducedCapSupported
                return r;
            });
            return STATUS_OK;
        case tx::CONFIG_GET_NUM_MODEMS:
            AParcel_readInt32(in, &serial);
            send_oneway(g_config_cb.get_resp(), tx::CONFIG_R_NUM_MODEMS, [serial](AParcel* p) {
                binder_status_t r = write_resp_info(p, serial);
                if (r == STATUS_OK) r = AParcel_writeByte(p, 1);
                return r;
            });
            return STATUS_OK;
        case tx::CONFIG_GET_PHONE_CAP:
            AParcel_readInt32(in, &serial);
            send_oneway(g_config_cb.get_resp(), tx::CONFIG_R_PHONE_CAP, [serial](AParcel* p) {
                binder_status_t r = write_resp_info(p, serial);
                if (r == STATUS_OK) r = AParcel_writeInt32(p, 1);
                if (r == STATUS_OK) r = vos::aidl::write_parcelable(p, [](AParcel* pc) {
                    static const int8_t modem_ids[1] = {0};
                    binder_status_t x = AParcel_writeByte(pc, 1);    // maxActiveData
                    if (x == STATUS_OK) x = AParcel_writeByte(pc, 1); // maxActiveInternetData
                    if (x == STATUS_OK) x = AParcel_writeBool(pc, false); // isInternetLingeringSupported
                    if (x == STATUS_OK) x = AParcel_writeByteArray(pc, modem_ids, 1); // logicalModemIds
                    if (x == STATUS_OK) x = AParcel_writeByte(pc, 1); // maxActiveVoice
                    return x;
                });
                return r;
            });
            return STATUS_OK;
        case tx::CONFIG_GET_SLOTS_STATUS: {
            AParcel_readInt32(in, &serial);
            const SimState s = snap();
            send_oneway(g_config_cb.get_resp(), tx::CONFIG_R_SLOTS_STATUS, [serial, s](AParcel* p) {
                binder_status_t r = write_resp_info(p, serial);
                if (r == STATUS_OK) r = AParcel_writeInt32(p, 1); // SimSlotStatus[1]
                if (r == STATUS_OK) r = AParcel_writeInt32(p, 1); // nonNull
                if (r == STATUS_OK) r = vos::aidl::write_parcelable(p, [&](AParcel* ss) {
                    binder_status_t x = AParcel_writeInt32(ss, s.ready ? CARD_STATE_PRESENT : CARD_STATE_ABSENT);
                    if (x == STATUS_OK) x = vos::aidl::write_str(ss, ""); // atr
                    if (x == STATUS_OK) x = vos::aidl::write_str(ss, ""); // eid
                    if (x == STATUS_OK) x = AParcel_writeInt32(ss, 1);    // portInfo[1]
                    if (x == STATUS_OK) x = AParcel_writeInt32(ss, 1);    // nonNull
                    if (x == STATUS_OK) x = vos::aidl::write_parcelable(ss, [&](AParcel* pi) {
                        binder_status_t y = vos::aidl::write_str(pi, s.iccid);
                        if (y == STATUS_OK) y = AParcel_writeInt32(pi, 0);    // logicalSlotId
                        if (y == STATUS_OK) y = AParcel_writeBool(pi, true);  // portActive
                        return y;
                    });
                    if (x == STATUS_OK) x = AParcel_writeInt32(ss, 0);    // supportedMepMode = NONE
                    return x;
                });
                return r;
            });
            return STATUS_OK;
        }
        case tx::CONFIG_SET_NUM_MODEMS:
            AParcel_readInt32(in, &serial);
            send_oneway(g_config_cb.get_resp(), tx::CONFIG_R_SET_NUM_MODEMS, [serial](AParcel* p) {
                return write_resp_info(p, serial);
            });
            return STATUS_OK;
        case tx::CONFIG_SET_PREF_DATA:
            AParcel_readInt32(in, &serial);
            send_oneway(g_config_cb.get_resp(), tx::CONFIG_R_SET_PREF_DATA, [serial](AParcel* p) {
                return write_resp_info(p, serial);
            });
            return STATUS_OK;
        case tx::CONFIG_SET_SLOTS_MAP:
            AParcel_readInt32(in, &serial);
            send_oneway(g_config_cb.get_resp(), tx::CONFIG_R_SET_SLOTS_MAP, [serial](AParcel* p) {
                return write_resp_info(p, serial);
            });
            return STATUS_OK;
        case tx::CONFIG_GET_SIMUL_CALLING:
            AParcel_readInt32(in, &serial);
            send_oneway(g_config_cb.get_resp(), tx::CONFIG_R_SIMUL_CALLING, [serial](AParcel* p) {
                binder_status_t r = write_resp_info(p, serial);
                if (r == STATUS_OK) r = AParcel_writeInt32(p, 0); // empty int[]
                return r;
            });
            return STATUS_OK;
        case tx::CONFIG_GET_SIM_TYPE:
            AParcel_readInt32(in, &serial);
            send_oneway(g_config_cb.get_resp(), tx::CONFIG_R_SIM_TYPE, [serial](AParcel* p) {
                binder_status_t r = write_resp_info(p, serial, RADIO_ERR_REQUEST_NOT_SUPPORTED);
                if (r == STATUS_OK) r = AParcel_writeInt32(p, 0); // empty SimTypeInfo[]
                return r;
            });
            return STATUS_OK;
        case tx::CONFIG_SET_SIM_TYPE:
            AParcel_readInt32(in, &serial);
            send_oneway(g_config_cb.get_resp(), tx::CONFIG_R_SET_SIM_TYPE, [serial](AParcel* p) {
                return write_resp_info(p, serial, RADIO_ERR_REQUEST_NOT_SUPPORTED);
            });
            return STATUS_OK;
        default:
            return STATUS_OK;
    }
}

void update_sim_from_json(const std::string& json, bool& changed, bool& sim_changed) {
    std::lock_guard<std::mutex> lock(g_sim_mu);
    const SimState prev = g_sim;

    const std::string st = vos::json::str(json, "state");
    if (!st.empty()) g_sim.ready = (st == "READY");
    const std::string carrier = vos::json::str(json, "carrier");
    if (!carrier.empty()) g_sim.carrier = carrier;
    const std::string mcc = vos::json::str(json, "mcc");
    if (!mcc.empty()) g_sim.mcc = mcc;
    const std::string mnc = vos::json::str(json, "mnc");
    if (!mnc.empty()) g_sim.mnc = mnc;
    const std::string country = vos::json::str(json, "country");
    if (!country.empty()) g_sim.country = country;
    const std::string phone = vos::json::str(json, "phoneNumber");
    if (!phone.empty()) g_sim.phone = phone;
    const std::string iccid = vos::json::str(json, "iccid");
    if (!iccid.empty()) g_sim.iccid = iccid;
    const std::string imsi = vos::json::str(json, "imsi");
    if (!imsi.empty()) g_sim.imsi = imsi;
    const std::string imei = vos::json::str(json, "imei");
    if (!imei.empty()) g_sim.imei = imei;
    const std::string nt = vos::json::str(json, "networkType");
    if (!nt.empty()) g_sim.net_type = nt;
    g_sim.signal_dbm = static_cast<int32_t>(vos::json::num(json, "signalDbm", static_cast<double>(g_sim.signal_dbm)));

    sim_changed = (prev.ready != g_sim.ready || prev.imsi != g_sim.imsi || prev.iccid != g_sim.iccid);
    changed = (prev != g_sim);
}

void sim_poll_loop() {
    vos::hw::Client client;
    while (g_alive.load()) {
        if (!client.is_connected() && !client.connect("ril")) {
            std::this_thread::sleep_for(std::chrono::seconds(1));
            continue;
        }
        vos::hw::Frame reply;
        if (client.request(NB_CH_SIM, NB_OP_SIM_GET_STATE, "{}", reply)) {
            const std::string body(reply.payload.begin(), reply.payload.end());
            bool changed = false, sim_changed = false;
            update_sim_from_json(body, changed, sim_changed);
            if (changed) {
                ALOGI("SIM updated: ready=%d carrier=%s %s/%s rat=%s dbm=%d",
                      g_sim.ready ? 1 : 0, g_sim.carrier.c_str(),
                      g_sim.mcc.c_str(), g_sim.mnc.c_str(),
                      g_sim.net_type.c_str(), g_sim.signal_dbm);
                push_indications(false, sim_changed, true);
            }
        } else {
            client.disconnect();
        }
        std::this_thread::sleep_for(std::chrono::seconds(2));
    }
}

void register_iface(const char* desc, const char* instance, AIBinder_Class_onTransact fn) {
    AIBinder_Class* cls = AIBinder_Class_define(desc, noop_on_create, noop_on_destroy, fn);
    if (!cls) {
        ALOGW("Failed to define AIBinder_Class for %s", desc);
        return;
    }
    AIBinder* b = AIBinder_new(cls, nullptr);
    const std::string full = std::string(desc) + "/" + instance;
    const binder_status_t st = vos::aidl::add_service(b, full.c_str());
    ALOGI("AServiceManager_addService(%s) -> %d", full.c_str(), st);
    AIBinder_decStrong(b);
}

} // namespace

int main() {
    signal(SIGPIPE, SIG_IGN);
    vos::aidl::start_thread_pool(4);

    g_modem_cb.resp_cls = AIBinder_Class_define(kModemRespDesc, noop_on_create, noop_on_destroy, noop_on_transact);
    g_modem_cb.ind_cls = AIBinder_Class_define(kModemIndDesc, noop_on_create, noop_on_destroy, noop_on_transact);
    g_sim_cb.resp_cls = AIBinder_Class_define(kSimRespDesc, noop_on_create, noop_on_destroy, noop_on_transact);
    g_sim_cb.ind_cls = AIBinder_Class_define(kSimIndDesc, noop_on_create, noop_on_destroy, noop_on_transact);
    g_net_cb.resp_cls = AIBinder_Class_define(kNetRespDesc, noop_on_create, noop_on_destroy, noop_on_transact);
    g_net_cb.ind_cls = AIBinder_Class_define(kNetIndDesc, noop_on_create, noop_on_destroy, noop_on_transact);
    g_data_cb.resp_cls = AIBinder_Class_define(kDataRespDesc, noop_on_create, noop_on_destroy, noop_on_transact);
    g_data_cb.ind_cls = AIBinder_Class_define(kDataIndDesc, noop_on_create, noop_on_destroy, noop_on_transact);
    g_voice_cb.resp_cls = AIBinder_Class_define(kVoiceRespDesc, noop_on_create, noop_on_destroy, noop_on_transact);
    g_voice_cb.ind_cls = AIBinder_Class_define(kVoiceIndDesc, noop_on_create, noop_on_destroy, noop_on_transact);
    g_msg_cb.resp_cls = AIBinder_Class_define(kMsgRespDesc, noop_on_create, noop_on_destroy, noop_on_transact);
    g_msg_cb.ind_cls = AIBinder_Class_define(kMsgIndDesc, noop_on_create, noop_on_destroy, noop_on_transact);
    g_config_cb.resp_cls = AIBinder_Class_define(kConfigRespDesc, noop_on_create, noop_on_destroy, noop_on_transact);
    g_config_cb.ind_cls = AIBinder_Class_define(kConfigIndDesc, noop_on_create, noop_on_destroy, noop_on_transact);

    register_iface(kModemDesc, "slot1", modem_on_transact);
    register_iface(kSimDesc, "slot1", sim_on_transact);
    register_iface(kNetDesc, "slot1", net_on_transact);
    register_iface(kDataDesc, "slot1", data_on_transact);
    register_iface(kVoiceDesc, "slot1", voice_on_transact);
    register_iface(kMsgDesc, "slot1", msg_on_transact);
    register_iface(kConfigDesc, "default", config_on_transact);

    std::thread poller(sim_poll_loop);
    vos::aidl::join_thread_pool();
    g_alive = false;
    if (poller.joinable()) poller.join();
    return 0;
}
