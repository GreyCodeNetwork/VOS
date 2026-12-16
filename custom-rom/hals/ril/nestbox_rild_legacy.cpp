/*
 * nestbox-rild: Virtual RIL Daemon for NestBox (Hybrid Overlay + Custom ROM)
 *
 * Bridges Android's existing /vendor/lib64/libril.so + /vendor/lib64/libreference-ril.so
 * (which registers android.hardware.radio@1.1::IRadio/slot1 in hwservicemanager) to
 * NestBox's SimBridge (NB_CH_SIM) via an in-process TCP loopback AT-command modem.
 */

#include "../common/nb_hw_client.h"
#include "../common/nb_json.h"

#include <arpa/inet.h>
#include <cctype>
#include <cerrno>
#include <csignal>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <dlfcn.h>
#include <mutex>
#include <netinet/in.h>
#include <pthread.h>
#include <string>
#include <sys/socket.h>
#include <sys/time.h>
#include <thread>
#include <unistd.h>
#include <unordered_map>
#include <vector>

namespace {

// AOSP hardware/ril/include/telephony/ril.h ABI (v12+)
using RIL_Token = void*;
using RIL_TimedCallback = void (*)(void* param);

struct RIL_Env {
    void (*OnRequestComplete)(RIL_Token t, int e, void* response, size_t responselen);
    void (*OnUnsolicitedResponse)(int unsolResponse, const void* data, size_t datalen);
    void (*RequestTimedCallback)(RIL_TimedCallback callback, void* param, const struct timeval* relativeTime);
    void (*OnRequestAck)(RIL_Token t);
};

struct RIL_RadioFunctions {
    int version;
    void (*onRequest)(int request, void* data, size_t datalen, RIL_Token t);
    int (*onStateRequest)(void);
    int (*supports)(int requestCode);
    void (*onCancel)(RIL_Token t);
    const char* (*getVersion)(void);
};

constexpr int RIL_UNSOL_RESPONSE_VOICE_NETWORK_STATE_CHANGED = 1002;
constexpr int RIL_UNSOL_RESPONSE_SIM_STATUS_CHANGED = 1019;

struct SimState {
    bool ready = true;
    std::string carrier = "Jio";
    std::string mcc = "405";
    std::string mnc = "872";
    std::string country = "in";
    std::string phone = "+919876500001";
    std::string iccid = "8991872000000000001";
    std::string imsi = "405872000000001";
    std::string imei = "358240051111110";
    std::string net_type = "LTE";
    int signal_dbm = -75;
};

std::mutex g_sim_mu;
SimState g_sim;
RIL_Env g_ril_env{};
RIL_Env g_real_env{};
RIL_RadioFunctions g_real_funcs{};
RIL_RadioFunctions g_wrapped_funcs{};
std::mutex g_req_mu;
std::unordered_map<RIL_Token, int> g_req_map;

void update_sim_from_json(const std::string& json) {
    std::lock_guard<std::mutex> lock(g_sim_mu);
    const std::string st = nestbox::json::str(json, "state");
    if (!st.empty()) g_sim.ready = (st == "READY");
    const std::string carrier = nestbox::json::str(json, "carrier");
    if (!carrier.empty()) g_sim.carrier = carrier;
    const std::string mcc = nestbox::json::str(json, "mcc");
    if (!mcc.empty()) g_sim.mcc = mcc;
    const std::string mnc = nestbox::json::str(json, "mnc");
    if (!mnc.empty()) g_sim.mnc = mnc;
    const std::string country = nestbox::json::str(json, "country");
    if (!country.empty()) g_sim.country = country;
    const std::string phone = nestbox::json::str(json, "phoneNumber");
    if (!phone.empty()) g_sim.phone = phone;
    const std::string iccid = nestbox::json::str(json, "iccid");
    if (!iccid.empty()) g_sim.iccid = iccid;
    const std::string imsi = nestbox::json::str(json, "imsi");
    if (!imsi.empty()) g_sim.imsi = imsi;
    const std::string imei = nestbox::json::str(json, "imei");
    if (!imei.empty()) g_sim.imei = imei;
    const std::string nt = nestbox::json::str(json, "networkType");
    if (!nt.empty()) g_sim.net_type = nt;
    g_sim.signal_dbm = static_cast<int>(nestbox::json::num(json, "signalDbm", -75.0));
}

SimState snapshot_sim() {
    std::lock_guard<std::mutex> lock(g_sim_mu);
    return g_sim;
}

const char* rat_str_of(const SimState& sim) {
    if (sim.net_type == "NR") return "20";     // RADIO_TECH_NR (5G)
    if (sim.net_type == "LTE") return "14";   // RADIO_TECH_LTE (LTE)
    if (sim.net_type == "GSM") return "2";    // RADIO_TECH_EDGE
    return "3";                               // RADIO_TECH_UMTS (3G)
}

void wrapped_onRequest(int request, void* data, size_t datalen, RIL_Token t) {
    if (request == 20 || request == 21) { // VOICE_REGISTRATION_STATE / DATA_REGISTRATION_STATE
        std::lock_guard<std::mutex> lock(g_req_mu);
        g_req_map[t] = request;
    }
    if (g_real_funcs.onRequest) g_real_funcs.onRequest(request, data, datalen, t);
}

void wrapped_OnRequestComplete(RIL_Token t, int e, void* response, size_t responselen) {
    int req = 0;
    {
        std::lock_guard<std::mutex> lock(g_req_mu);
        auto it = g_req_map.find(t);
        if (it != g_req_map.end()) {
            req = it->second;
            g_req_map.erase(it);
        }
    }
    if (e == 0 && (req == 20 || req == 21) && response != nullptr && responselen >= 4 * sizeof(char*)) {
        char** resp = reinterpret_cast<char**>(response);
        char* orig1 = resp[1];
        char* orig2 = resp[2];
        char* orig3 = resp[3];
        const SimState sim = snapshot_sim();
        if (sim.ready) {
            if (!resp[1] || !resp[1][0] || strcmp(resp[1], "-1") == 0) resp[1] = const_cast<char*>("0001");
            if (!resp[2] || !resp[2][0] || strcmp(resp[2], "-1") == 0) resp[2] = const_cast<char*>("00000001");
            resp[3] = const_cast<char*>(rat_str_of(sim));
        }
        if (g_real_env.OnRequestComplete) g_real_env.OnRequestComplete(t, e, response, responselen);
        resp[1] = orig1;
        resp[2] = orig2;
        resp[3] = orig3;
        return;
    }
    if (g_real_env.OnRequestComplete) g_real_env.OnRequestComplete(t, e, response, responselen);
}

std::string to_upper(std::string s) {
    for (char& c : s) c = static_cast<char>(std::toupper(static_cast<unsigned char>(c)));
    return s;
}

std::string hex_byte(uint8_t b) {
    static const char* hex = "0123456789ABCDEF";
    std::string s(2, '0');
    s[0] = hex[(b >> 4) & 0xF];
    s[1] = hex[b & 0xF];
    return s;
}

std::string bcd_swapped(const std::string& digits, size_t total_bytes) {
    std::string clean;
    for (char c : digits) {
        if (c >= '0' && c <= '9') clean.push_back(c);
    }
    std::string out;
    for (size_t i = 0; i < total_bytes; ++i) {
        uint8_t lo = (2 * i < clean.size()) ? static_cast<uint8_t>(clean[2 * i] - '0') : 0xF;
        uint8_t hi = (2 * i + 1 < clean.size()) ? static_cast<uint8_t>(clean[2 * i + 1] - '0') : 0xF;
        out += hex_byte(static_cast<uint8_t>((hi << 4) | lo));
    }
    return out;
}

std::string encode_imsi_ef(const std::string& imsi) {
    std::string clean;
    for (char c : imsi) {
        if (c >= '0' && c <= '9') clean.push_back(c);
    }
    if (clean.empty()) clean = "405872000000001";
    const uint8_t len_byte = static_cast<uint8_t>((clean.size() + 2) / 2);
    const uint8_t odd_parity = (clean.size() & 1u) ? 0x08u : 0x00u;
    const uint8_t d0 = static_cast<uint8_t>(clean[0] - '0');
    std::string out = hex_byte(len_byte) + hex_byte(static_cast<uint8_t>((d0 << 4) | odd_parity | 0x01u));
    out += bcd_swapped(clean.substr(1), 7);
    return out;
}

std::string handle_crsm(const std::string& args, const SimState& sim) {
    int cmd = 0, fid = 0, p1 = 0, p2 = 0, p3 = 0;
    if (sscanf(args.c_str(), "%d,%d,%d,%d,%d", &cmd, &fid, &p1, &p2, &p3) < 4) {
        return "+CME ERROR: 3\r\n";
    }
    if (!sim.ready) return "+CME ERROR: 10\r\n";

    if (cmd == 192) { // GET_RESPONSE
        uint16_t sz = 4;
        uint8_t structure = 0;
        uint8_t rec_len = 0;
        if (fid == 0x2FE2) sz = 10;
        else if (fid == 0x6FAD) sz = 4;
        else if (fid == 0x6F07) sz = 9;
        else if (fid == 0x6F46) sz = 17;
        else if (fid == 0x6F38) sz = 4;
        else if (fid == 0x6F40) { sz = 28; structure = 1; rec_len = 28; }
        std::string fcp = "0000" + hex_byte(static_cast<uint8_t>(sz >> 8)) + hex_byte(static_cast<uint8_t>(sz & 0xFF)) +
                          hex_byte(static_cast<uint8_t>(fid >> 8)) + hex_byte(static_cast<uint8_t>(fid & 0xFF)) +
                          "04000000000000" + hex_byte(structure) + hex_byte(rec_len);
        return "+CRSM: 144,0,\"" + fcp + "\"\r\nOK\r\n";
    }

    if (cmd == 176) { // READ_BINARY
        std::string data;
        if (fid == 0x2FE2) { // EF_ICCID
            data = bcd_swapped(sim.iccid, 10);
        } else if (fid == 0x6FAD) { // EF_AD: MNC length is byte 3
            const uint8_t mnc_len = sim.mnc.size() >= 3 ? 3 : 2;
            data = "000000" + hex_byte(mnc_len);
        } else if (fid == 0x6F07) { // EF_IMSI
            data = encode_imsi_ef(sim.imsi);
        } else if (fid == 0x6F46) { // EF_SPN
            data = "00";
            for (size_t i = 0; i < 16; ++i) {
                uint8_t ch = i < sim.carrier.size() ? static_cast<uint8_t>(sim.carrier[i]) : 0xFFu;
                data += hex_byte(ch);
            }
        } else if (fid == 0x6F38) { // EF_SST / EF_UST
            data = "FFFFFFFF";
        } else {
            return "+CRSM: 106,130,\"\"\r\nOK\r\n";
        }
        return "+CRSM: 144,0,\"" + data + "\"\r\nOK\r\n";
    }

    if (cmd == 178) { // READ_RECORD
        if (fid == 0x6F40) { // EF_MSISDN (28 bytes)
            std::string data(28, 'F'); // 14 bytes alpha = FF * 14
            std::string num;
            for (char c : sim.phone) if (c >= '0' && c <= '9') num.push_back(c);
            const uint8_t bcd_bytes = static_cast<uint8_t>(std::min<size_t>(10, (num.size() + 1) / 2));
            data += hex_byte(static_cast<uint8_t>(1 + bcd_bytes));
            data += (!sim.phone.empty() && sim.phone[0] == '+') ? "91" : "81";
            data += bcd_swapped(num, 10);
            data += "FFFF";
            return "+CRSM: 144,0,\"" + data + "\"\r\nOK\r\n";
        }
        return "+CRSM: 106,130,\"\"\r\nOK\r\n";
    }

    return "+CRSM: 144,0,\"\"\r\nOK\r\n";
}

int rat_of(const SimState& sim) {
    // Vendor libreference-ril passes the AT+CREG/+CGREG/<AcT> value directly into
    // RIL_VoiceRegistrationState / RIL_DataRegistrationState as RIL_RadioTechnology:
    // 14 = RADIO_TECH_LTE, 20 = RADIO_TECH_NR, 3 = RADIO_TECH_UMTS, 2 = RADIO_TECH_EDGE.
    if (sim.net_type == "NR") return 20;
    if (sim.net_type == "LTE") return 14;
    if (sim.net_type == "GSM") return 2;
    return 3;
}

std::string process_at_line(const std::string& raw, int& cops_fmt) {
    // Handle compound AT commands separated by ';' (e.g. AT+COPS=3,0;+COPS?;+COPS=3,1;+COPS?;+COPS=3,2;+COPS?)
    const SimState sim = snapshot_sim();
    const int rat = rat_of(sim);
    std::string line = raw;
    while (!line.empty() && (line.back() == '\r' || line.back() == '\n' || line.back() == ' ')) line.pop_back();
    if (line.empty()) return "";

    std::string upper = to_upper(line);
    if (upper.rfind("AT", 0) == 0 && upper.find(';') != std::string::npos) {
        std::string out;
        std::string body = line.substr(2);
        size_t pos = 0;
        while (pos < body.size()) {
            size_t sc = body.find(';', pos);
            std::string part = body.substr(pos, sc == std::string::npos ? std::string::npos : sc - pos);
            pos = sc == std::string::npos ? body.size() : sc + 1;
            std::string u = to_upper(part);
            if (u == "+COPS=3,0") cops_fmt = 0;
            else if (u == "+COPS=3,1") cops_fmt = 1;
            else if (u == "+COPS=3,2") cops_fmt = 2;
            else if (u == "+COPS?") {
                if (!sim.ready) {
                    out += "+COPS: 0\r\n";
                } else {
                    const std::string val = (cops_fmt == 2) ? (sim.mcc + sim.mnc) : sim.carrier;
                    out += "+COPS: 0," + std::to_string(cops_fmt) + ",\"" + val + "\"," + std::to_string(rat) + "\r\n";
                }
            }
        }
        out += "OK\r\n";
        return out;
    }

    if (upper == "AT" || upper.rfind("ATE", 0) == 0 || upper.rfind("ATS0", 0) == 0 ||
        upper == "AT+CMEE=1" || upper == "AT+CREG=2" || upper == "AT+CREG=1" ||
        upper == "AT+CGREG=1" || upper == "AT+CGEREP=1,0" || upper == "AT+CCWA=1" ||
        upper == "AT+CMOD=0" || upper == "AT+CMUT=0" || upper == "AT+CSSN=0,1" ||
        upper == "AT+COLP=0" || upper == "AT+CSCS=\"HEX\"" || upper == "AT+CFUN=1" ||
        upper == "AT+CFUN=0" || upper == "AT+CSMS=1" || upper == "AT+CNMI=1,2,2,1,1" ||
        upper == "AT+CUSD=1" || upper == "AT+COPS=0") {
        return "OK\r\n";
    }
    if (upper == "AT+CFUN?") return sim.ready ? "+CFUN: 1\r\nOK\r\n" : "+CFUN: 0\r\nOK\r\n";
    if (upper == "AT+CPIN?") return sim.ready ? "+CPIN: READY\r\nOK\r\n" : "+CME ERROR: 10\r\n";
    if (upper == "AT+CIMI") return sim.ready ? (sim.imsi + "\r\nOK\r\n") : "+CME ERROR: 10\r\n";
    if (upper == "AT+CGSN") return sim.imei + "\r\nOK\r\n";
    if (upper == "AT+CSQ") {
        // libreference-ril parses 14 ints into RIL_SignalStrength_v10:
        // gw_ss, gw_ber, cdma_dbm, cdma_ecio, evdo_dbm, evdo_ecio, evdo_snr,
        // lte_ss, lte_rsrp (positive 44..140), lte_rsrq (3..20), lte_rssnr (0.1 dB), lte_cqi, lte_ta, tdscdma_rscp.
        int dbm = sim.signal_dbm;
        if (dbm > -44) dbm = -44;
        if (dbm < -140) dbm = -140;
        int rssi = (dbm + 113) / 2;
        if (rssi < 0) rssi = 0;
        if (rssi > 31) rssi = 31;
        const int lte_rsrp = -dbm;
        char csq[160];
        snprintf(csq, sizeof(csq),
                 "+CSQ: %d,99,2147483647,2147483647,2147483647,2147483647,2147483647,%d,%d,8,150,12,2147483647,2147483647\r\nOK\r\n",
                 rssi, rssi, lte_rsrp);
        return std::string(csq);
    }
    if (upper == "AT+CREG?") {
        return sim.ready ? ("+CREG: 2,1,\"0001\",\"00000001\"," + std::to_string(rat) + "\r\nOK\r\n")
                         : "+CREG: 2,0\r\nOK\r\n";
    }
    if (upper == "AT+CGREG?") {
        return sim.ready ? ("+CGREG: 1,1,\"0001\",\"00000001\"," + std::to_string(rat) + "\r\nOK\r\n")
                         : "+CGREG: 1,0\r\nOK\r\n";
    }
    if (upper == "AT+COPS?") {
        if (!sim.ready) return "+COPS: 0\r\nOK\r\n";
        const std::string val = (cops_fmt == 2) ? (sim.mcc + sim.mnc) : sim.carrier;
        return "+COPS: 0," + std::to_string(cops_fmt) + ",\"" + val + "\"," + std::to_string(rat) + "\r\nOK\r\n";
    }
    if (upper == "AT+COPS=3,0") { cops_fmt = 0; return "OK\r\n"; }
    if (upper == "AT+COPS=3,1") { cops_fmt = 1; return "OK\r\n"; }
    if (upper == "AT+COPS=3,2") { cops_fmt = 2; return "OK\r\n"; }
    if (upper.rfind("AT+CRSM=", 0) == 0) return handle_crsm(line.substr(8), sim);
    // Reject CTEC so reference-ril takes GSM/UMTS/LTE path cleanly instead of CDMA AT+WNAM.
    if (upper == "AT+CTEC?" || upper == "AT+CTEC=?" || upper.rfind("AT+CTEC=", 0) == 0) {
        return "+CME ERROR: 4\r\n";
    }
    if (upper == "AT+CGACT?") return "+CGACT: 1,1\r\nOK\r\n";
    if (upper == "AT+CGDCONT?") return "+CGDCONT: 1,\"IP\",\"internet\",\"10.0.2.15\",0,0\r\nOK\r\n";
    if (upper == "AT+CLCC") return "OK\r\n";
    return "OK\r\n";
}

void run_at_modem_server(int listen_fd) {
    for (;;) {
        const int cfd = accept(listen_fd, nullptr, nullptr);
        if (cfd < 0) {
            if (errno == EINTR) continue;
            break;
        }
        int cops_fmt = 0;
        std::string acc;
        char buf[1024];
        for (;;) {
            ssize_t n = recv(cfd, buf, sizeof(buf), 0);
            if (n <= 0) break;
            acc.append(buf, static_cast<size_t>(n));
            size_t nl;
            while ((nl = acc.find_first_of("\r\n")) != std::string::npos) {
                std::string cmd = acc.substr(0, nl);
                size_t skip = nl + 1;
                while (skip < acc.size() && (acc[skip] == '\r' || acc[skip] == '\n')) ++skip;
                acc.erase(0, skip);
                if (cmd.empty()) continue;
                const std::string rsp = process_at_line(cmd, cops_fmt);
                if (!rsp.empty()) {
                    (void)!send(cfd, rsp.data(), rsp.size(), MSG_NOSIGNAL);
                }
            }
        }
        close(cfd);
    }
}

void run_sim_sync_loop() {
    for (;;) {
        nestbox::hw::Client client;
        if (!client.connect("ril")) {
            sleep(2);
            continue;
        }
        nestbox::hw::Frame reply;
        if (client.request(NB_CH_SIM, NB_OP_SIM_GET_STATE, "{}", reply)) {
            update_sim_from_json(std::string(reply.payload.begin(), reply.payload.end()));
            if (g_ril_env.OnUnsolicitedResponse) {
                g_ril_env.OnUnsolicitedResponse(RIL_UNSOL_RESPONSE_SIM_STATUS_CHANGED, nullptr, 0);
                g_ril_env.OnUnsolicitedResponse(RIL_UNSOL_RESPONSE_VOICE_NETWORK_STATE_CHANGED, nullptr, 0);
            }
        }
        for (;;) {
            nestbox::hw::Frame msg;
            if (!client.recv(msg, 5000)) {
                if (!client.send(NB_CH_SYSTEM, NB_OP_SYS_PING, "{}")) break;
                continue;
            }
            if (msg.hdr.channel == NB_CH_SIM &&
                (msg.hdr.op == NB_OP_SIM_EVENT || msg.hdr.op == NB_OP_SIM_GET_STATE)) {
                update_sim_from_json(std::string(msg.payload.begin(), msg.payload.end()));
                if (g_ril_env.OnUnsolicitedResponse) {
                    g_ril_env.OnUnsolicitedResponse(RIL_UNSOL_RESPONSE_SIM_STATUS_CHANGED, nullptr, 0);
                    g_ril_env.OnUnsolicitedResponse(RIL_UNSOL_RESPONSE_VOICE_NETWORK_STATE_CHANGED, nullptr, 0);
                }
            }
        }
        sleep(1);
    }
}

} // namespace

int main() {
    signal(SIGPIPE, SIG_IGN);

    // Fetch initial SIM state before starting libril so initial AT+CPIN?/COPS? sees the right profile
    {
        nestbox::hw::Client init_client;
        if (init_client.connect("ril")) {
            nestbox::hw::Frame reply;
            if (init_client.request(NB_CH_SIM, NB_OP_SIM_GET_STATE, "{}", reply)) {
                update_sim_from_json(std::string(reply.payload.begin(), reply.payload.end()));
            }
        }
    }

    const int listen_fd = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (listen_fd < 0) {
        fprintf(stderr, "nestbox-rild: socket failed: %s\n", strerror(errno));
        return 1;
    }
    sockaddr_in addr{};
    addr.sin_family = AF_INET;
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    addr.sin_port = 0;
    if (bind(listen_fd, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) != 0 || listen(listen_fd, 4) != 0) {
        fprintf(stderr, "nestbox-rild: bind/listen failed: %s\n", strerror(errno));
        close(listen_fd);
        return 1;
    }
    socklen_t alen = sizeof(addr);
    getsockname(listen_fd, reinterpret_cast<sockaddr*>(&addr), &alen);
    const int port = ntohs(addr.sin_port);

    std::thread(run_at_modem_server, listen_fd).detach();

    void* libril = dlopen("/vendor/lib64/libril.so", RTLD_NOW | RTLD_GLOBAL);
    void* libref = dlopen("/vendor/lib64/libreference-ril.so", RTLD_NOW);
    if (!libril || !libref) {
        fprintf(stderr, "nestbox-rild: dlopen failed: %s\n", dlerror());
        return 1;
    }

    using StartLoopFn = void (*)(void);
    using RegisterFn = void (*)(const RIL_RadioFunctions*);
    using InitFn = const RIL_RadioFunctions* (*)(const RIL_Env*, int, char**);

    auto start_loop = reinterpret_cast<StartLoopFn>(dlsym(libril, "RIL_startEventLoop"));
    auto ril_register = reinterpret_cast<RegisterFn>(dlsym(libril, "RIL_register"));
    auto ril_init = reinterpret_cast<InitFn>(dlsym(libref, "RIL_Init"));

    g_real_env.OnRequestComplete =
        reinterpret_cast<decltype(g_ril_env.OnRequestComplete)>(dlsym(libril, "RIL_onRequestComplete"));
    g_real_env.OnUnsolicitedResponse =
        reinterpret_cast<decltype(g_ril_env.OnUnsolicitedResponse)>(dlsym(libril, "RIL_onUnsolicitedResponse"));
    g_real_env.RequestTimedCallback =
        reinterpret_cast<decltype(g_ril_env.RequestTimedCallback)>(dlsym(libril, "RIL_requestTimedCallback"));
    g_real_env.OnRequestAck =
        reinterpret_cast<decltype(g_ril_env.OnRequestAck)>(dlsym(libril, "RIL_onRequestAck"));

    if (!start_loop || !ril_register || !ril_init || !g_real_env.OnRequestComplete) {
        fprintf(stderr, "nestbox-rild: missing RIL symbols: %s\n", dlerror());
        return 1;
    }

    g_ril_env = g_real_env;
    g_ril_env.OnRequestComplete = wrapped_OnRequestComplete;

    start_loop();
    char arg0[] = "nestbox-rild";
    char arg1[] = "-p";
    char arg2[16];
    snprintf(arg2, sizeof(arg2), "%d", port);
    char* argv[] = {arg0, arg1, arg2, nullptr};
    const RIL_RadioFunctions* funcs = ril_init(&g_ril_env, 3, argv);
    if (!funcs) {
        fprintf(stderr, "nestbox-rild: RIL_Init returned null\n");
        return 1;
    }
    g_real_funcs = *funcs;
    g_wrapped_funcs = *funcs;
    g_wrapped_funcs.onRequest = wrapped_onRequest;
    ril_register(&g_wrapped_funcs);

    std::thread(run_sim_sync_loop).detach();

    // libril.so calls configureRpcThreadpool(1, true /* callerWillJoin */), so we must join
    void* hidl = dlopen("libhidlbase.so", RTLD_NOW);
    using JoinFn = void (*)(void);
    auto join_pool = hidl ? reinterpret_cast<JoinFn>(dlsym(hidl, "_ZN7android8hardware17joinRpcThreadpoolEv")) : nullptr;
    if (join_pool) {
        join_pool();
    } else {
        fprintf(stderr, "nestbox-rild: missing joinRpcThreadpool: %s\n", dlerror());
        for (;;) pause();
    }
    return 0;
}
