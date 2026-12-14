#pragma once

#include "nestbox_hw_proto.h"

#include <atomic>
#include <cstdint>
#include <mutex>
#include <string>
#include <vector>

namespace nestbox::hw {

struct Frame {
    NbHwHeader hdr{};
    std::vector<uint8_t> payload;
    int fd = -1; // optional memfd received via SCM_RIGHTS (caller owns)

    Frame() = default;
    ~Frame();
    Frame(const Frame&) = delete;
    Frame& operator=(const Frame&) = delete;
    Frame(Frame&& other) noexcept;
    Frame& operator=(Frame&& other) noexcept;
};

/**
 * Thread-safe Unix socket client connecting a guest HAL/daemon to NestBox's HwBridgeServer.
 * Resolves abstract socket name from system property "ro.nestbox.hw_socket" (or env NB_HW_SOCKET),
 * falling back to "/run/user/1000/nestbox-hw.sock".
 */
class Client {
public:
    Client() = default;
    ~Client();

    Client(const Client&) = delete;
    Client& operator=(const Client&) = delete;

    bool connect(const std::string& role);
    void disconnect();
    bool is_connected() const { return fd_ >= 0; }

    bool send(uint16_t channel, uint16_t op, const std::string& json_payload,
              uint16_t flags = 0, uint32_t seq = 0);

    bool request(uint16_t channel, uint16_t op, const std::string& json_payload,
                 Frame& out_reply);

    bool recv(Frame& out_frame, int timeout_ms = -1);

    uint32_t next_seq() { return seq_.fetch_add(1, std::memory_order_relaxed); }

    static std::string get_prop(const char* name);

private:
    bool send_locked(uint16_t channel, uint16_t op, const void* data, size_t len,
                     uint16_t flags, uint32_t seq);
    bool recv_locked(Frame& out_frame, int timeout_ms);

    int fd_ = -1;
    std::atomic<uint32_t> seq_{1};
    std::mutex send_mu_;
    std::mutex recv_mu_;
};

} // namespace nestbox::hw
