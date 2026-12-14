/*
 * nestbox-hwd: Unified Guest Hardware Bridge Daemon
 *
 * Runs inside the guest container (started by init.nestbox-hals.rc) and connects to
 * NestBox's HwBridgeServer over the host-guest socket (ro.nestbox.hw_socket).
 *
 * Responsibilities in Hybrid Overlay mode (on existing Waydroid .vrom) and Custom ROM mode:
 * - Syncs SIM/carrier/IMEI/IMSI/signal state from NB_CH_SIM into guest properties & /run/nestbox/sim.json
 * - Syncs Wi-Fi connection/scan state from NB_CH_WIFI into /run/nestbox/wifi.json
 * - Syncs GNSS fix/NMEA snapshots from NB_CH_GNSS into /run/nestbox/gnss.json
 * - Syncs sensor/clipboard updates from NB_CH_SENSORS & NB_CH_SYSTEM
 */

#include "common/nb_hw_client.h"
#include "common/nb_json.h"

#include <cerrno>
#include <csignal>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fcntl.h>
#include <string>
#include <sys/stat.h>
#include <sys/wait.h>
#include <unistd.h>

namespace {

volatile sig_atomic_t g_stop = 0;

void on_signal(int) { g_stop = 1; }

void write_state_file(const char* name, const std::string& content) {
    mkdir("/run/user/1000/nestbox", 0755);
    const std::string tmp = std::string("/run/user/1000/nestbox/") + name + ".tmp";
    const std::string dst = std::string("/run/user/1000/nestbox/") + name;
    const int fd = open(tmp.c_str(), O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    if (fd < 0) return;
    size_t off = 0;
    while (off < content.size()) {
        ssize_t n = write(fd, content.data() + off, content.size() - off);
        if (n <= 0) break;
        off += static_cast<size_t>(n);
    }
    close(fd);
    rename(tmp.c_str(), dst.c_str());
}

void set_prop(const char* key, const std::string& value) {
    const pid_t pid = fork();
    if (pid == 0) {
        execl("/system/bin/setprop", "setprop", key, value.c_str(), nullptr);
        _exit(127);
    }
    if (pid > 0) waitpid(pid, nullptr, 0);
}

void apply_sim_json(const std::string& json) {
    write_state_file("sim.json", json);
    const std::string state = nestbox::json::str(json, "state");
    if (state == "READY") {
        const std::string mcc = nestbox::json::str(json, "mcc");
        const std::string mnc = nestbox::json::str(json, "mnc");
        const std::string numeric = mcc + mnc;
        const std::string carrier = nestbox::json::str(json, "carrier");
        const std::string country = nestbox::json::str(json, "country");
        const std::string net = nestbox::json::str(json, "networkType");
        set_prop("gsm.sim.state", "READY");
        set_prop("gsm.sim.operator.numeric", numeric);
        set_prop("gsm.operator.numeric", numeric);
        set_prop("gsm.sim.operator.alpha", carrier);
        set_prop("gsm.operator.alpha", carrier);
        set_prop("gsm.sim.operator.iso-country", country);
        set_prop("gsm.operator.iso-country", country);
        set_prop("gsm.network.type", net.empty() ? "LTE" : net);
    } else if (state == "ABSENT") {
        set_prop("gsm.sim.state", "ABSENT");
        set_prop("gsm.network.type", "Unknown");
    }
}

void dispatch_frame(const nestbox::hw::Frame& f) {
    const std::string body(f.payload.begin(), f.payload.end());
    switch (f.hdr.channel) {
    case NB_CH_SIM:
        if (f.hdr.op == NB_OP_SIM_EVENT || f.hdr.op == NB_OP_SIM_GET_STATE) apply_sim_json(body);
        break;
    case NB_CH_WIFI:
        if (f.hdr.op == NB_OP_WIFI_EVENT || f.hdr.op == NB_OP_WIFI_GET_STATE) write_state_file("wifi.json", body);
        break;
    case NB_CH_GNSS:
        if (f.hdr.op == NB_OP_GNSS_FIX) write_state_file("gnss.json", body);
        break;
    case NB_CH_SYSTEM:
        if (f.hdr.op == NB_OP_SYS_CONFIG) write_state_file("config.json", body);
        break;
    default:
        break;
    }
}

} // namespace

int main(int argc, char** argv) {
    signal(SIGPIPE, SIG_IGN);
    signal(SIGTERM, on_signal);
    signal(SIGINT, on_signal);

    if (argc > 1 && std::strcmp(argv[1], "--oneshot") == 0) {
        nestbox::hw::Client c;
        if (!c.connect("agent")) {
            fprintf(stderr, "nestbox-hwd: failed to connect to host bridge\n");
            return 1;
        }
        nestbox::hw::Frame reply;
        if (c.request(NB_CH_SIM, NB_OP_SIM_GET_STATE, "{}", reply)) {
            printf("SIM: %.*s\n", (int)reply.payload.size(), reply.payload.data());
        }
        if (c.request(NB_CH_WIFI, NB_OP_WIFI_GET_STATE, "{}", reply)) {
            printf("WIFI: %.*s\n", (int)reply.payload.size(), reply.payload.data());
        }
        if (c.request(NB_CH_CAMERA, NB_OP_CAM_LIST, "{}", reply)) {
            printf("CAM: %.*s\n", (int)reply.payload.size(), reply.payload.data());
        }
        return 0;
    }

    while (!g_stop) {
        nestbox::hw::Client client;
        if (!client.connect("agent")) {
            sleep(2);
            continue;
        }
        fprintf(stderr, "nestbox-hwd: connected to host hardware bridge\n");

        nestbox::hw::Frame reply;
        if (client.request(NB_CH_SYSTEM, NB_OP_SYS_CONFIG, "{}", reply)) dispatch_frame(reply);
        if (client.request(NB_CH_SIM, NB_OP_SIM_GET_STATE, "{}", reply)) dispatch_frame(reply);
        if (client.request(NB_CH_WIFI, NB_OP_WIFI_GET_STATE, "{}", reply)) dispatch_frame(reply);

        while (!g_stop) {
            nestbox::hw::Frame msg;
            if (!client.recv(msg, 5000)) {
                if (!client.send(NB_CH_SYSTEM, NB_OP_SYS_PING, "{}")) break;
                continue;
            }
            dispatch_frame(msg);
        }
        fprintf(stderr, "nestbox-hwd: disconnected, retrying...\n");
        sleep(1);
    }
    return 0;
}
