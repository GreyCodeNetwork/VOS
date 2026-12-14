#include "nb_hw_client.h"

#include <cerrno>
#include <cstdlib>
#include <cstring>
#include <poll.h>
#include <sys/socket.h>
#include <sys/system_properties.h>
#include <sys/un.h>
#include <unistd.h>

namespace nestbox::hw {

Frame::~Frame() {
    if (fd >= 0) close(fd);
}

Frame::Frame(Frame&& other) noexcept
    : hdr(other.hdr), payload(std::move(other.payload)), fd(other.fd) {
    other.fd = -1;
}

Frame& Frame::operator=(Frame&& other) noexcept {
    if (this != &other) {
        if (fd >= 0) close(fd);
        hdr = other.hdr;
        payload = std::move(other.payload);
        fd = other.fd;
        other.fd = -1;
    }
    return *this;
}

Client::~Client() { disconnect(); }

std::string Client::get_prop(const char* name) {
    char buf[PROP_VALUE_MAX] = {};
    int len = __system_property_get(name, buf);
    return len > 0 ? std::string(buf, static_cast<size_t>(len)) : std::string();
}

static bool write_all(int fd, const void* buf, size_t len) {
    const auto* p = static_cast<const uint8_t*>(buf);
    size_t sent = 0;
    while (sent < len) {
        ssize_t n = ::send(fd, p + sent, len - sent, MSG_NOSIGNAL);
        if (n < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        if (n == 0) return false;
        sent += static_cast<size_t>(n);
    }
    return true;
}

static bool read_all(int fd, void* buf, size_t len, int* out_fd) {
    auto* p = static_cast<uint8_t*>(buf);
    size_t got = 0;
    while (got < len) {
        iovec iov{p + got, len - got};
        char cbuf[CMSG_SPACE(sizeof(int))] = {};
        msghdr msg{};
        msg.msg_iov = &iov;
        msg.msg_iovlen = 1;
        if (out_fd) {
            msg.msg_control = cbuf;
            msg.msg_controllen = sizeof(cbuf);
        }
        ssize_t n = ::recvmsg(fd, &msg, 0);
        if (n < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        if (n == 0) return false;
        if (out_fd) {
            for (cmsghdr* c = CMSG_FIRSTHDR(&msg); c; c = CMSG_NXTHDR(&msg, c)) {
                if (c->cmsg_level == SOL_SOCKET && c->cmsg_type == SCM_RIGHTS &&
                    c->cmsg_len >= CMSG_LEN(sizeof(int))) {
                    int rfd = -1;
                    std::memcpy(&rfd, CMSG_DATA(c), sizeof(int));
                    if (*out_fd < 0) *out_fd = rfd;
                    else if (rfd >= 0) close(rfd);
                }
            }
        }
        got += static_cast<size_t>(n);
    }
    return true;
}

bool Client::connect(const std::string& role) {
    disconnect();

    std::string target = get_prop("ro.nestbox.hw_socket");
    if (target.empty()) {
        if (const char* env = std::getenv("NB_HW_SOCKET")) target = env;
    }
    if (target.empty()) {
        const std::string vm_id = get_prop("ro.nestbox.vm_id");
        if (!vm_id.empty()) target = "nestbox-hw-" + vm_id;
    }

    const int s = ::socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (s < 0) return false;

    sockaddr_un sa{};
    sa.sun_family = AF_UNIX;
    socklen_t addr_len = 0;

    if (!target.empty() && target[0] != '/') {
        // Abstract Unix socket: "\0<name>"
        const size_t n = std::min(target.size(), sizeof(sa.sun_path) - 1);
        sa.sun_path[0] = '\0';
        std::memcpy(sa.sun_path + 1, target.data(), n);
        addr_len = static_cast<socklen_t>(offsetof(sockaddr_un, sun_path) + 1 + n);
    } else {
        const std::string path = target.empty() ? "/run/user/1000/nestbox-hw.sock" : target;
        if (path.size() >= sizeof(sa.sun_path)) {
            close(s);
            return false;
        }
        std::memcpy(sa.sun_path, path.c_str(), path.size() + 1);
        addr_len = static_cast<socklen_t>(sizeof(sa));
    }

    if (::connect(s, reinterpret_cast<sockaddr*>(&sa), addr_len) != 0) {
        close(s);
        return false;
    }

    fd_ = s;
    const std::string hello = "{\"role\":\"" + role + "\"}";
    Frame reply;
    if (!request(NB_CH_SYSTEM, NB_OP_SYS_HELLO, hello, reply)) {
        disconnect();
        return false;
    }
    return true;
}

void Client::disconnect() {
    if (fd_ >= 0) {
        close(fd_);
        fd_ = -1;
    }
}

bool Client::send_locked(uint16_t channel, uint16_t op, const void* data, size_t len,
                         uint16_t flags, uint32_t seq) {
    if (fd_ < 0 || len > NB_HW_MAX_FRAME) return false;
    NbHwHeader hdr{};
    hdr.magic = NB_HW_MAGIC;
    hdr.version = NB_HW_VERSION;
    hdr.channel = channel;
    hdr.op = op;
    hdr.flags = flags;
    hdr.seq = seq;
    hdr.payload_len = static_cast<uint32_t>(len);
    if (!write_all(fd_, &hdr, sizeof(hdr))) return false;
    if (len > 0 && !write_all(fd_, data, len)) return false;
    return true;
}

bool Client::send(uint16_t channel, uint16_t op, const std::string& json_payload,
                  uint16_t flags, uint32_t seq) {
    std::lock_guard<std::mutex> lock(send_mu_);
    return send_locked(channel, op, json_payload.data(), json_payload.size(), flags, seq);
}

bool Client::recv_locked(Frame& out_frame, int timeout_ms) {
    if (fd_ < 0) return false;
    if (timeout_ms >= 0) {
        pollfd pfd{fd_, POLLIN, 0};
        const int pr = ::poll(&pfd, 1, timeout_ms);
        if (pr <= 0) return false;
    }
    int rfd = -1;
    if (!read_all(fd_, &out_frame.hdr, sizeof(out_frame.hdr), &rfd)) {
        if (rfd >= 0) close(rfd);
        return false;
    }
    if (out_frame.hdr.magic != NB_HW_MAGIC || out_frame.hdr.version != NB_HW_VERSION ||
        out_frame.hdr.payload_len > NB_HW_MAX_FRAME) {
        if (rfd >= 0) close(rfd);
        return false;
    }
    out_frame.payload.resize(out_frame.hdr.payload_len);
    if (out_frame.hdr.payload_len > 0) {
        if (!read_all(fd_, out_frame.payload.data(), out_frame.payload.size(),
                      rfd < 0 ? &rfd : nullptr)) {
            if (rfd >= 0) close(rfd);
            return false;
        }
    }
    if (out_frame.fd >= 0) close(out_frame.fd);
    out_frame.fd = rfd;
    return true;
}

bool Client::recv(Frame& out_frame, int timeout_ms) {
    std::lock_guard<std::mutex> lock(recv_mu_);
    return recv_locked(out_frame, timeout_ms);
}

bool Client::request(uint16_t channel, uint16_t op, const std::string& json_payload,
                     Frame& out_reply) {
    const uint32_t seq = next_seq();
    {
        std::lock_guard<std::mutex> lock(send_mu_);
        if (!send_locked(channel, op, json_payload.data(), json_payload.size(), 0, seq)) {
            return false;
        }
    }
    std::lock_guard<std::mutex> rlock(recv_mu_);
    for (;;) {
        Frame f;
        if (!recv_locked(f, 5000)) return false;
        if ((f.hdr.flags & NB_HW_FLAG_REPLY) && f.hdr.seq == seq) {
            out_reply = std::move(f);
            return (out_reply.hdr.flags & NB_HW_FLAG_ERROR) == 0;
        }
        // Ignore interleaved async push frames while waiting for synchronous reply
    }
}

} // namespace nestbox::hw
