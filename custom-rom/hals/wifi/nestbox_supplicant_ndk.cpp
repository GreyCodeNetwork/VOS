/*
 * nestbox-supplicant: Standalone NDK AIDL ISupplicant service
 * ("android.hardware.wifi.supplicant.ISupplicant/default")
 *
 * Bridges Android 13's SupplicantStaIfaceHalAidlImpl to NestBox's WifiBridge (NB_CH_WIFI),
 * working alongside tawcroot's NETLINK_GENERIC/nl80211 wlan0 emulation for wificond.
 */

#include "../common/nb_aidl_util.h"
#include "../common/nb_hw_client.h"
#include "../common/nb_json.h"

#include <android/log.h>
#include <array>
#include <atomic>
#include <csignal>
#include <cstdint>
#include <cstring>
#include <linux/genetlink.h>
#include <linux/netlink.h>
#include <linux/nl80211.h>
#include <mutex>
#include <string>
#include <sys/socket.h>
#include <thread>
#include <unistd.h>
#include <vector>

#define ALOGI(...) __android_log_print(ANDROID_LOG_INFO, "nestbox-supplicant", __VA_ARGS__)

namespace {

constexpr const char* kSupplicantDesc = "android.hardware.wifi.supplicant.ISupplicant";
constexpr const char* kStaIfaceDesc = "android.hardware.wifi.supplicant.ISupplicantStaIface";
constexpr const char* kStaIfaceCbDesc = "android.hardware.wifi.supplicant.ISupplicantStaIfaceCallback";
constexpr const char* kStaNetDesc = "android.hardware.wifi.supplicant.ISupplicantStaNetwork";
constexpr const char* kHash = "5b8bcab6b43177dffdec5873e84205b04757cc9d";
constexpr int32_t kVersion = 1;

struct WifiState {
    bool enabled = true;
    bool connected = true;
    std::string ssid = "NestBox-WiFi";
    std::array<uint8_t, 6> bssid = {0x02, 0x00, 0x00, 0x57, 0x44, 0x10};
    std::array<uint8_t, 6> mac = {0x02, 0x00, 0x00, 0x57, 0x44, 0x10};
};

std::mutex g_mu;
WifiState g_wifi;
AIBinder* g_sta_cb = nullptr;
AIBinder* g_sta_iface = nullptr;
AIBinder* g_sta_net = nullptr;
AIBinder_Class* g_supplicant_cls = nullptr;
AIBinder_Class* g_iface_cls = nullptr;
AIBinder_Class* g_iface_cb_cls = nullptr;
AIBinder_Class* g_net_cls = nullptr;

std::array<uint8_t, 6> parse_mac(const std::string& s, std::array<uint8_t, 6> def) {
    unsigned int b[6]{};
    if (sscanf(s.c_str(), "%x:%x:%x:%x:%x:%x", &b[0], &b[1], &b[2], &b[3], &b[4], &b[5]) == 6) {
        return {static_cast<uint8_t>(b[0]), static_cast<uint8_t>(b[1]), static_cast<uint8_t>(b[2]),
                static_cast<uint8_t>(b[3]), static_cast<uint8_t>(b[4]), static_cast<uint8_t>(b[5])};
    }
    return def;
}

void refresh_wifi_from_bridge() {
    nestbox::hw::Client c;
    if (!c.connect("supplicant")) return;
    nestbox::hw::Frame reply;
    if (!c.request(NB_CH_WIFI, NB_OP_WIFI_GET_STATE, "{}", reply)) return;
    const std::string j(reply.payload.begin(), reply.payload.end());
    std::lock_guard<std::mutex> lock(g_mu);
    g_wifi.enabled = nestbox::json::boolean(j, "enabled", true);
    g_wifi.connected = nestbox::json::boolean(j, "connected", false);
    g_wifi.ssid = nestbox::json::str(j, "ssid");
    const std::string bssid = nestbox::json::str(j, "bssid");
    if (!bssid.empty()) {
        g_wifi.bssid = parse_mac(bssid, g_wifi.bssid);
    } else if (!g_wifi.connected) {
        g_wifi.bssid = {0, 0, 0, 0, 0, 0};
    }
}

void notify_netemu_mlme(bool connect, const std::array<uint8_t, 6>& bssid) {
    int fd = socket(AF_NETLINK, SOCK_RAW | SOCK_CLOEXEC, NETLINK_GENERIC);
    if (fd < 0) return;
    sockaddr_nl sa{};
    sa.nl_family = AF_NETLINK;
    if (bind(fd, reinterpret_cast<sockaddr*>(&sa), sizeof(sa)) == 0) {
        struct __attribute__((aligned(4))) {
            nlmsghdr nl;
            genlmsghdr ge;
            nlattr a_if_hdr;
            uint32_t ifindex;
            nlattr a_mac_hdr;
            uint8_t mac[6];
            uint8_t pad[2];
        } msg{};
        msg.nl.nlmsg_len = NLMSG_LENGTH(GENL_HDRLEN) + NLA_ALIGN(sizeof(nlattr) + 4) + NLA_ALIGN(sizeof(nlattr) + 6);
        msg.nl.nlmsg_type = 26; // NE_NL80211_ID
        msg.nl.nlmsg_flags = NLM_F_REQUEST;
        msg.nl.nlmsg_seq = 1;
        msg.ge.cmd = connect ? NL80211_CMD_CONNECT : NL80211_CMD_DISCONNECT;
        msg.ge.version = 1;
        msg.a_if_hdr.nla_len = sizeof(nlattr) + 4;
        msg.a_if_hdr.nla_type = NL80211_ATTR_IFINDEX;
        msg.ifindex = 3; // TAWCROOT_NETEMU_WLAN_INDEX
        msg.a_mac_hdr.nla_len = sizeof(nlattr) + 6;
        msg.a_mac_hdr.nla_type = NL80211_ATTR_MAC;
        memcpy(msg.mac, bssid.data(), 6);
        sockaddr_nl dst{};
        dst.nl_family = AF_NETLINK;
        sendto(fd, &msg, msg.nl.nlmsg_len, 0, reinterpret_cast<sockaddr*>(&dst), sizeof(dst));
    }
    close(fd);
}

void emit_sta_state_changed(int32_t state) {
    AIBinder* cb = nullptr;
    std::vector<uint8_t> ssid_bytes;
    std::array<uint8_t, 6> bssid{};
    {
        std::lock_guard<std::mutex> lock(g_mu);
        bssid = g_wifi.bssid;
        if (g_sta_cb) {
            cb = g_sta_cb;
            AIBinder_incStrong(cb);
            ssid_bytes.assign(g_wifi.ssid.begin(), g_wifi.ssid.end());
        }
    }
    notify_netemu_mlme(state == 9, bssid);
    if (!cb) return;
    AIBinder_associateClass(cb, g_iface_cb_cls);
    AParcel* in = nullptr;
    AParcel* out = nullptr;
    // TX 24: onStateChanged(StaIfaceCallbackState, byte[] bssid, int id, byte[] ssid, boolean filsHlpSent)
    if (AIBinder_prepareTransaction(cb, &in) == STATUS_OK) {
        AParcel_writeInt32(in, state);
        AParcel_writeByteArray(in, reinterpret_cast<const int8_t*>(bssid.data()), 6);
        AParcel_writeInt32(in, 0);
        AParcel_writeByteArray(in, reinterpret_cast<const int8_t*>(ssid_bytes.data()),
                               static_cast<int32_t>(ssid_bytes.size()));
        AParcel_writeBool(in, false);
        AIBinder_transact(cb, 24, &in, &out, 0);
        if (out) AParcel_delete(out);
    }
    AIBinder_decStrong(cb);
}

void* noop_create(void* a) { return a; }
void noop_destroy(void*) {}
binder_status_t noop_transact(AIBinder*, transaction_code_t, const AParcel*, AParcel*) {
    return STATUS_UNKNOWN_TRANSACTION;
}

binder_status_t sta_net_on_transact(AIBinder*, transaction_code_t code, const AParcel* in, AParcel* out) {
    binder_status_t meta_st = STATUS_OK;
    if (nestbox::aidl::handle_meta_tx(code, out, kVersion, kHash, meta_st)) return meta_st;
    std::lock_guard<std::mutex> lock(g_mu);
    switch (code) {
        case 25: { // getId
            binder_status_t r = nestbox::aidl::write_ok(out);
            if (r == STATUS_OK) r = AParcel_writeInt32(out, 0);
            return r;
        }
        case 39: { // getType
            binder_status_t r = nestbox::aidl::write_ok(out);
            if (r == STATUS_OK) r = AParcel_writeInt32(out, 0);
            return r;
        }
        case 38: { // getSsid
            binder_status_t r = nestbox::aidl::write_ok(out);
            if (r == STATUS_OK) {
                r = AParcel_writeByteArray(out, reinterpret_cast<const int8_t*>(g_wifi.ssid.data()),
                                           static_cast<int32_t>(g_wifi.ssid.size()));
            }
            return r;
        }
        case 7: { // getBssid
            binder_status_t r = nestbox::aidl::write_ok(out);
            if (r == STATUS_OK) {
                r = AParcel_writeByteArray(out, reinterpret_cast<const int8_t*>(g_wifi.bssid.data()), 6);
            }
            return r;
        }
        case 88: { // setSsid(byte[] ssid)
            int32_t len = 0;
            if (AParcel_readInt32(in, &len) == STATUS_OK && len > 0 && len <= 64) {
                // Note: keep configured SSID
            }
            return nestbox::aidl::write_ok(out);
        }
        case 6: // select()
        case 2: // enable(boolean noConnect)
        case 45: { // select
            std::thread([] {
                refresh_wifi_from_bridge();
                bool ok = false;
                {
                    std::lock_guard<std::mutex> l(g_mu);
                    ok = g_wifi.enabled && g_wifi.connected && !g_wifi.ssid.empty();
                }
                emit_sta_state_changed(ok ? 9 : 0); // COMPLETED or DISCONNECTED
            }).detach();
            return nestbox::aidl::write_ok(out);
        }
        default:
            return nestbox::aidl::write_ok(out);
    }
}

binder_status_t sta_iface_on_transact(AIBinder*, transaction_code_t code, const AParcel* in, AParcel* out) {
    binder_status_t meta_st = STATUS_OK;
    if (nestbox::aidl::handle_meta_tx(code, out, kVersion, kHash, meta_st)) return meta_st;

    switch (code) {
        case 29: { // registerCallback
            AIBinder* cb = nullptr;
            AParcel_readStrongBinder(in, &cb);
            {
                std::lock_guard<std::mutex> lock(g_mu);
                if (g_sta_cb) AIBinder_decStrong(g_sta_cb);
                g_sta_cb = cb;
            }
            if (cb) {
                std::thread([] {
                    refresh_wifi_from_bridge();
                    bool ok = false;
                    {
                        std::lock_guard<std::mutex> l(g_mu);
                        ok = g_wifi.enabled && g_wifi.connected && !g_wifi.ssid.empty();
                    }
                    if (ok) emit_sta_state_changed(9); // COMPLETED
                }).detach();
            }
            return nestbox::aidl::write_ok(out);
        }
        case 16: { // getName
            binder_status_t r = nestbox::aidl::write_ok(out);
            if (r == STATUS_OK) r = nestbox::aidl::write_str(out, "wlan0");
            return r;
        }
        case 18: { // getType
            binder_status_t r = nestbox::aidl::write_ok(out);
            if (r == STATUS_OK) r = AParcel_writeInt32(out, 0); // STA
            return r;
        }
        case 15: { // getMacAddress
            std::lock_guard<std::mutex> lock(g_mu);
            binder_status_t r = nestbox::aidl::write_ok(out);
            if (r == STATUS_OK) {
                r = AParcel_writeByteArray(out, reinterpret_cast<const int8_t*>(g_wifi.mac.data()), 6);
            }
            return r;
        }
        case 3:   // addNetwork
        case 17: { // getNetwork
            std::lock_guard<std::mutex> lock(g_mu);
            if (!g_sta_net) g_sta_net = AIBinder_new(g_net_cls, nullptr);
            binder_status_t r = nestbox::aidl::write_ok(out);
            if (r == STATUS_OK) r = AParcel_writeStrongBinder(out, g_sta_net);
            return r;
        }
        case 26: { // listNetworks
            binder_status_t r = nestbox::aidl::write_ok(out);
            if (r == STATUS_OK) r = AParcel_writeInt32(out, 1);
            if (r == STATUS_OK) r = AParcel_writeInt32(out, 0);
            return r;
        }
        case 12: { // getConnectionCapabilities
            binder_status_t r = nestbox::aidl::write_ok(out);
            if (r == STATUS_OK) r = AParcel_writeInt32(out, 1);
            if (r == STATUS_OK) {
                r = nestbox::aidl::write_parcelable(out, [](AParcel* p) {
                    binder_status_t cr = AParcel_writeInt32(p, 4); // VHT
                    if (cr == STATUS_OK) cr = AParcel_writeInt32(p, 2); // 40MHz
                    if (cr == STATUS_OK) cr = AParcel_writeInt32(p, 2); // tx streams
                    if (cr == STATUS_OK) cr = AParcel_writeInt32(p, 2); // rx streams
                    if (cr == STATUS_OK) cr = AParcel_writeInt32(p, 0); // legacyMode
                    return cr;
                });
            }
            return r;
        }
        case 14: { // getKeyMgmtCapabilities
            binder_status_t r = nestbox::aidl::write_ok(out);
            if (r == STATUS_OK) r = AParcel_writeInt32(out, 0x10A);
            return r;
        }
        case 19: { // getWpaDriverCapabilities
            binder_status_t r = nestbox::aidl::write_ok(out);
            if (r == STATUS_OK) r = AParcel_writeInt32(out, 0);
            return r;
        }
        case 27: // reassociate
        case 28: { // reconnect
            std::thread([] {
                refresh_wifi_from_bridge();
                bool ok = false;
                {
                    std::lock_guard<std::mutex> l(g_mu);
                    ok = g_wifi.enabled && g_wifi.connected && !g_wifi.ssid.empty();
                }
                emit_sta_state_changed(ok ? 9 : 0);
            }).detach();
            return nestbox::aidl::write_ok(out);
        }
        case 6: // disconnect
            std::thread([] { emit_sta_state_changed(0); }).detach();
            return nestbox::aidl::write_ok(out);
        default:
            return nestbox::aidl::write_ok(out);
    }
}

binder_status_t supplicant_on_transact(AIBinder*, transaction_code_t code, const AParcel* in, AParcel* out) {
    binder_status_t meta_st = STATUS_OK;
    if (nestbox::aidl::handle_meta_tx(code, out, kVersion, kHash, meta_st)) return meta_st;

    switch (code) {
        case 2: // addStaInterface
        case 5: { // getStaInterface
            std::string ifname;
            nestbox::aidl::read_string(in, ifname);
            refresh_wifi_from_bridge();
            std::lock_guard<std::mutex> lock(g_mu);
            if (!g_sta_iface) g_sta_iface = AIBinder_new(g_iface_cls, nullptr);
            binder_status_t r = nestbox::aidl::write_ok(out);
            if (r == STATUS_OK) r = AParcel_writeStrongBinder(out, g_sta_iface);
            return r;
        }
        case 8: { // listInterfaces
            binder_status_t r = nestbox::aidl::write_ok(out);
            if (r == STATUS_OK) r = AParcel_writeInt32(out, 1);
            if (r == STATUS_OK) r = AParcel_writeInt32(out, 1);
            if (r == STATUS_OK) {
                r = nestbox::aidl::write_parcelable(out, [](AParcel* p) {
                    binder_status_t ir = AParcel_writeInt32(p, 0); // STA
                    if (ir == STATUS_OK) ir = nestbox::aidl::write_str(p, "wlan0");
                    return ir;
                });
            }
            return r;
        }
        case 3: { // getDebugLevel
            binder_status_t r = nestbox::aidl::write_ok(out);
            if (r == STATUS_OK) r = AParcel_writeInt32(out, 3);
            return r;
        }
        case 6: // isDebugShowKeysEnabled
        case 7: { // isDebugShowTimestampEnabled
            binder_status_t r = nestbox::aidl::write_ok(out);
            if (r == STATUS_OK) r = AParcel_writeBool(out, false);
            return r;
        }
        case 1: // addP2pInterface
        case 4: // getP2pInterface
            return nestbox::aidl::write_unsupported(out);
        default:
            return nestbox::aidl::write_ok(out);
    }
}

} // namespace

int main() {
    signal(SIGPIPE, SIG_IGN);
    nestbox::aidl::start_thread_pool(4);

    g_supplicant_cls = AIBinder_Class_define(kSupplicantDesc, noop_create, noop_destroy, supplicant_on_transact);
    g_iface_cls = AIBinder_Class_define(kStaIfaceDesc, noop_create, noop_destroy, sta_iface_on_transact);
    g_iface_cb_cls = AIBinder_Class_define(kStaIfaceCbDesc, noop_create, noop_destroy, noop_transact);
    g_net_cls = AIBinder_Class_define(kStaNetDesc, noop_create, noop_destroy, sta_net_on_transact);

    AIBinder* svc = AIBinder_new(g_supplicant_cls, nullptr);
    binder_status_t st = nestbox::aidl::add_service(svc, "android.hardware.wifi.supplicant.ISupplicant/default");
    ALOGI("AServiceManager_addService(ISupplicant/default) -> %d", st);
    AIBinder_decStrong(svc);

    nestbox::aidl::join_thread_pool();
    return 0;
}
