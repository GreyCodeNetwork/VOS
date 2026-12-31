/*
 * vos-fingerprint: Standalone NDK AIDL IFingerprint v2 virtual software sensor
 * ("android.hardware.biometrics.fingerprint.IFingerprint/default")
 *
 * Designed for app/developer testing inside the guest container (similar to Android
 * Studio Emulator's virtual `finger touch`). Reports SensorStrength::WEAK (Class 2)
 * because a rootless container has no hardware TEE/StrongBox keystore attestation.
 *
 * Wire ABI matches AOSP android13-release frozen v2:
 *   android.hardware.biometrics.fingerprint (hash: c2f3b863b6dff925bc4451473ee6caa1aa304b8f)
 */

#include "../common/nb_aidl_util.h"
#include "../common/nb_hw_client.h"
#include "../common/nb_json.h"

#include <android/log.h>
#include <atomic>
#include <cinttypes>
#include <csignal>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <fstream>
#include <mutex>
#include <sstream>
#include <string>
#include <sys/stat.h>
#include <thread>
#include <time.h>
#include <unistd.h>
#include <vector>

#define ALOGI(...) __android_log_print(ANDROID_LOG_INFO, "vos-fingerprint", __VA_ARGS__)
#define ALOGW(...) __android_log_print(ANDROID_LOG_WARN, "vos-fingerprint", __VA_ARGS__)

namespace {

constexpr const char* kIfpDesc = "android.hardware.biometrics.fingerprint.IFingerprint";
constexpr const char* kSessionDesc = "android.hardware.biometrics.fingerprint.ISession";
constexpr const char* kCbDesc = "android.hardware.biometrics.fingerprint.ISessionCallback";
constexpr const char* kCancelDesc = "android.hardware.biometrics.common.ICancellationSignal";
constexpr const char* kIfpHash = "c2f3b863b6dff925bc4451473ee6caa1aa304b8f";
constexpr int32_t kIfpVersion = 2;

constexpr int32_t kSensorId = 1;
constexpr int32_t kSensorStrengthWeak = 1;     // SensorStrength::WEAK (Class 2; no TEE)
constexpr int32_t kSensorTypeRear = 1;         // FingerprintSensorType::REAR
constexpr int32_t kMaxEnrollments = 5;
constexpr int32_t kEnrollSteps = 3;

constexpr int32_t kAcquiredGood = 1;
constexpr int32_t kErrCanceled = 5;
constexpr int32_t kHwAuthFingerprint = 2;      // HardwareAuthenticatorType::FINGERPRINT

// IFingerprint v2 transaction codes
enum IfpTx : transaction_code_t {
    FP_GET_SENSOR_PROPS = FIRST_CALL_TRANSACTION + 0,
    FP_CREATE_SESSION = FIRST_CALL_TRANSACTION + 1,
};

// ISession v2 transaction codes
enum SessionTx : transaction_code_t {
    SES_GENERATE_CHALLENGE = FIRST_CALL_TRANSACTION + 0,
    SES_REVOKE_CHALLENGE = FIRST_CALL_TRANSACTION + 1,
    SES_ENROLL = FIRST_CALL_TRANSACTION + 2,
    SES_AUTHENTICATE = FIRST_CALL_TRANSACTION + 3,
    SES_DETECT_INTERACTION = FIRST_CALL_TRANSACTION + 4,
    SES_ENUMERATE_ENROLLMENTS = FIRST_CALL_TRANSACTION + 5,
    SES_REMOVE_ENROLLMENTS = FIRST_CALL_TRANSACTION + 6,
    SES_GET_AUTHENTICATOR_ID = FIRST_CALL_TRANSACTION + 7,
    SES_INVALIDATE_AUTHENTICATOR_ID = FIRST_CALL_TRANSACTION + 8,
    SES_RESET_LOCKOUT = FIRST_CALL_TRANSACTION + 9,
    SES_CLOSE = FIRST_CALL_TRANSACTION + 10,
    SES_ON_POINTER_DOWN = FIRST_CALL_TRANSACTION + 11,
    SES_ON_POINTER_UP = FIRST_CALL_TRANSACTION + 12,
    SES_ON_UI_READY = FIRST_CALL_TRANSACTION + 13,
    SES_AUTHENTICATE_WITH_CONTEXT = FIRST_CALL_TRANSACTION + 14,
    SES_ENROLL_WITH_CONTEXT = FIRST_CALL_TRANSACTION + 15,
    SES_DETECT_INTERACTION_WITH_CONTEXT = FIRST_CALL_TRANSACTION + 16,
    SES_ON_POINTER_DOWN_WITH_CONTEXT = FIRST_CALL_TRANSACTION + 17,
    SES_ON_POINTER_UP_WITH_CONTEXT = FIRST_CALL_TRANSACTION + 18,
    SES_ON_CONTEXT_CHANGED = FIRST_CALL_TRANSACTION + 19,
};

// ISessionCallback v2 transaction codes
enum CbTx : transaction_code_t {
    CB_ON_CHALLENGE_GENERATED = FIRST_CALL_TRANSACTION + 0,
    CB_ON_CHALLENGE_REVOKED = FIRST_CALL_TRANSACTION + 1,
    CB_ON_ACQUIRED = FIRST_CALL_TRANSACTION + 2,
    CB_ON_ERROR = FIRST_CALL_TRANSACTION + 3,
    CB_ON_ENROLLMENT_PROGRESS = FIRST_CALL_TRANSACTION + 4,
    CB_ON_AUTH_SUCCEEDED = FIRST_CALL_TRANSACTION + 5,
    CB_ON_AUTH_FAILED = FIRST_CALL_TRANSACTION + 6,
    CB_ON_LOCKOUT_TIMED = FIRST_CALL_TRANSACTION + 7,
    CB_ON_LOCKOUT_PERMANENT = FIRST_CALL_TRANSACTION + 8,
    CB_ON_LOCKOUT_CLEARED = FIRST_CALL_TRANSACTION + 9,
    CB_ON_INTERACTION_DETECTED = FIRST_CALL_TRANSACTION + 10,
    CB_ON_ENROLLMENTS_ENUMERATED = FIRST_CALL_TRANSACTION + 11,
    CB_ON_ENROLLMENTS_REMOVED = FIRST_CALL_TRANSACTION + 12,
    CB_ON_AUTH_ID_RETRIEVED = FIRST_CALL_TRANSACTION + 13,
    CB_ON_AUTH_ID_INVALIDATED = FIRST_CALL_TRANSACTION + 14,
    CB_ON_SESSION_CLOSED = FIRST_CALL_TRANSACTION + 15,
};

enum class ActiveOp { None, Enroll, Auth, Detect };

struct SessionState {
    std::mutex mu;
    int32_t user_id = 0;
    AIBinder* cb = nullptr;
    ActiveOp op = ActiveOp::None;
    int64_t op_id = 0;
    int64_t challenge = 0;
    int64_t auth_id = 0x564F53465031ULL;
    int32_t enrolling_id = 0;
    int32_t enroll_remaining = 0;
    std::vector<int32_t> enrolled;
};

SessionState g_ses;
AIBinder_Class* g_ifp_cls = nullptr;
AIBinder_Class* g_ses_cls = nullptr;
AIBinder_Class* g_cb_cls = nullptr;
AIBinder_Class* g_cancel_cls = nullptr;
std::atomic<bool> g_alive{true};

int64_t now_ms() {
    timespec ts{};
    clock_gettime(CLOCK_BOOTTIME, &ts);
    return static_cast<int64_t>(ts.tv_sec) * 1000LL + ts.tv_nsec / 1000000LL;
}

std::string store_path(int32_t user_id) {
    return "/data/system/vos_fp_u" + std::to_string(user_id) + ".txt";
}

void load_enrolled_locked() {
    g_ses.enrolled.clear();
    std::ifstream f(store_path(g_ses.user_id));
    int32_t id = 0;
    while (f >> id) {
        if (id > 0) g_ses.enrolled.push_back(id);
    }
}

void save_enrolled_locked() {
    std::ofstream f(store_path(g_ses.user_id), std::ios::trunc);
    if (!f) return;
    for (int32_t id : g_ses.enrolled) f << id << '\n';
}

int32_t next_enroll_id_locked() {
    int32_t id = 1;
    for (int32_t cur : g_ses.enrolled) {
        if (cur >= id) id = cur + 1;
    }
    return id;
}

AIBinder* acquire_cb() {
    std::lock_guard<std::mutex> lock(g_ses.mu);
    if (g_ses.cb) {
        if (g_cb_cls) AIBinder_associateClass(g_ses.cb, g_cb_cls);
        AIBinder_incStrong(g_ses.cb);
    }
    return g_ses.cb;
}

template <typename WriteArgs>
void call_cb(transaction_code_t tx, WriteArgs&& write_args) {
    AIBinder* cb = acquire_cb();
    if (!cb) return;
    AParcel* in = nullptr;
    AParcel* out = nullptr;
    if (AIBinder_prepareTransaction(cb, &in) == STATUS_OK) {
        if (write_args(in) == STATUS_OK) {
            AIBinder_transact(cb, tx, &in, &out, 0);
        } else {
            AParcel_delete(in);
        }
        if (out) AParcel_delete(out);
    }
    AIBinder_decStrong(cb);
}

binder_status_t write_hat(AParcel* p, int64_t challenge, int64_t auth_id) {
    // Non-null parcelable marker
    binder_status_t st = AParcel_writeInt32(p, 1);
    if (st != STATUS_OK) return st;
    return vos::aidl::write_parcelable(p, [&](AParcel* h) {
        binder_status_t r = AParcel_writeInt64(h, challenge);
        if (r == STATUS_OK) r = AParcel_writeInt64(h, static_cast<int64_t>(g_ses.user_id));
        if (r == STATUS_OK) r = AParcel_writeInt64(h, auth_id);
        if (r == STATUS_OK) r = AParcel_writeInt32(h, kHwAuthFingerprint);
        // Timestamp parcelable (non-null, 1x int64 millis)
        if (r == STATUS_OK) r = AParcel_writeInt32(h, 1);
        if (r == STATUS_OK) r = vos::aidl::write_parcelable(h, [](AParcel* ts) {
            return AParcel_writeInt64(ts, now_ms());
        });
        // Virtual software sensor: empty MAC (no hardware TEE key)
        if (r == STATUS_OK) {
            static const int8_t kZeroMac[32] = {};
            r = AParcel_writeByteArray(h, kZeroMac, 32);
        }
        return r;
    });
}

void write_sensor_props(AParcel* out) {
    AParcel_writeInt32(out, 1); // array length = 1
    AParcel_writeInt32(out, 1); // element[0] non-null
    vos::aidl::write_parcelable(out, [](AParcel* sp) {
        // CommonProps (non-null)
        AParcel_writeInt32(sp, 1);
        vos::aidl::write_parcelable(sp, [](AParcel* cp) {
            AParcel_writeInt32(cp, kSensorId);
            AParcel_writeInt32(cp, kSensorStrengthWeak);
            AParcel_writeInt32(cp, kMaxEnrollments);
            AParcel_writeInt32(cp, 0); // ComponentInfo[] length = 0
            return STATUS_OK;
        });
        AParcel_writeInt32(sp, kSensorTypeRear);
        // SensorLocation[] (length = 1)
        AParcel_writeInt32(sp, 1);
        AParcel_writeInt32(sp, 1);
        vos::aidl::write_parcelable(sp, [](AParcel* loc) {
            AParcel_writeInt32(loc, 0);  // displayId
            AParcel_writeInt32(loc, 0);  // x
            AParcel_writeInt32(loc, 0);  // y
            AParcel_writeInt32(loc, 0);  // radius
            vos::aidl::write_str(loc, "");
            return STATUS_OK;
        });
        AParcel_writeBool(sp, false); // supportsNavigationGestures
        AParcel_writeBool(sp, true);  // supportsDetectInteraction
        AParcel_writeBool(sp, false); // halHandlesDisplayTouches
        AParcel_writeBool(sp, false); // halControlsIllumination
        return STATUS_OK;
    });
}

void handle_virtual_touch(int32_t finger_id, bool match) {
    ActiveOp op = ActiveOp::None;
    int32_t enroll_id = 0;
    int32_t remaining = 0;
    int32_t auth_fid = 0;
    int64_t op_id = 0;
    int64_t auth_id = 0;
    {
        std::lock_guard<std::mutex> lock(g_ses.mu);
        op = g_ses.op;
        if (op == ActiveOp::Enroll) {
            if (g_ses.enroll_remaining > 0) g_ses.enroll_remaining--;
            enroll_id = g_ses.enrolling_id;
            remaining = g_ses.enroll_remaining;
            if (remaining == 0) {
                g_ses.enrolled.push_back(enroll_id);
                save_enrolled_locked();
                g_ses.op = ActiveOp::None;
            }
        } else if (op == ActiveOp::Auth) {
            op_id = g_ses.op_id;
            auth_id = g_ses.auth_id;
            if (match && !g_ses.enrolled.empty()) {
                auth_fid = (finger_id > 0) ? g_ses.enrolled.front() : g_ses.enrolled.front();
                for (int32_t e : g_ses.enrolled) {
                    if (e == finger_id) { auth_fid = e; break; }
                }
            }
            if (auth_fid > 0) g_ses.op = ActiveOp::None;
        } else if (op == ActiveOp::Detect) {
            g_ses.op = ActiveOp::None;
        }
    }

    if (op == ActiveOp::None) {
        ALOGI("Virtual touch ignored (no active enroll/auth/detect session)");
        return;
    }

    call_cb(CB_ON_ACQUIRED, [](AParcel* p) {
        binder_status_t st = AParcel_writeInt32(p, kAcquiredGood);
        if (st == STATUS_OK) st = AParcel_writeInt32(p, 0);
        return st;
    });

    if (op == ActiveOp::Enroll) {
        ALOGI("Enroll progress id=%d remaining=%d", enroll_id, remaining);
        call_cb(CB_ON_ENROLLMENT_PROGRESS, [enroll_id, remaining](AParcel* p) {
            binder_status_t st = AParcel_writeInt32(p, enroll_id);
            if (st == STATUS_OK) st = AParcel_writeInt32(p, remaining);
            return st;
        });
    } else if (op == ActiveOp::Auth) {
        if (auth_fid > 0) {
            ALOGI("Auth succeeded id=%d", auth_fid);
            call_cb(CB_ON_AUTH_SUCCEEDED, [auth_fid, op_id, auth_id](AParcel* p) {
                binder_status_t st = AParcel_writeInt32(p, auth_fid);
                if (st == STATUS_OK) st = write_hat(p, op_id, auth_id);
                return st;
            });
        } else {
            ALOGI("Auth failed (no matching enrollment)");
            call_cb(CB_ON_AUTH_FAILED, [](AParcel*) { return STATUS_OK; });
        }
    } else if (op == ActiveOp::Detect) {
        ALOGI("Interaction detected");
        call_cb(CB_ON_INTERACTION_DETECTED, [](AParcel*) { return STATUS_OK; });
    }
}

void* noop_on_create(void* a) { return a; }
void noop_on_destroy(void*) {}

binder_status_t cancel_on_transact(AIBinder*, transaction_code_t code, const AParcel*, AParcel*) {
    if (code == FIRST_CALL_TRANSACTION + 0) {
        ActiveOp prev = ActiveOp::None;
        {
            std::lock_guard<std::mutex> lock(g_ses.mu);
            prev = g_ses.op;
            g_ses.op = ActiveOp::None;
        }
        if (prev != ActiveOp::None) {
            std::thread([] {
                call_cb(CB_ON_ERROR, [](AParcel* p) {
                    binder_status_t st = AParcel_writeInt32(p, kErrCanceled);
                    if (st == STATUS_OK) st = AParcel_writeInt32(p, 0);
                    return st;
                });
            }).detach();
        }
        return STATUS_OK;
    }
    return STATUS_UNKNOWN_TRANSACTION;
}

binder_status_t write_cancel_signal(AParcel* out) {
    AIBinder* sig = AIBinder_new(g_cancel_cls, nullptr);
    binder_status_t st = vos::aidl::write_ok(out);
    if (st == STATUS_OK) st = AParcel_writeStrongBinder(out, sig);
    if (sig) AIBinder_decStrong(sig);
    return st;
}

binder_status_t session_on_transact(AIBinder*, transaction_code_t code, const AParcel* in, AParcel* out) {
    binder_status_t meta = STATUS_OK;
    if (vos::aidl::handle_meta_tx(code, out, kIfpVersion, kIfpHash, meta)) return meta;

    switch (code) {
        case SES_GENERATE_CHALLENGE: {
            int64_t ch = now_ms() ^ 0x564F5342494FLL;
            {
                std::lock_guard<std::mutex> lock(g_ses.mu);
                g_ses.challenge = ch;
            }
            std::thread([ch] {
                call_cb(CB_ON_CHALLENGE_GENERATED, [ch](AParcel* p) { return AParcel_writeInt64(p, ch); });
            }).detach();
            return vos::aidl::write_ok(out);
        }
        case SES_REVOKE_CHALLENGE: {
            int64_t ch = 0;
            AParcel_readInt64(in, &ch);
            std::thread([ch] {
                call_cb(CB_ON_CHALLENGE_REVOKED, [ch](AParcel* p) { return AParcel_writeInt64(p, ch); });
            }).detach();
            return vos::aidl::write_ok(out);
        }
        case SES_ENROLL:
        case SES_ENROLL_WITH_CONTEXT: {
            {
                std::lock_guard<std::mutex> lock(g_ses.mu);
                g_ses.op = ActiveOp::Enroll;
                g_ses.enrolling_id = next_enroll_id_locked();
                g_ses.enroll_remaining = kEnrollSteps;
            }
            ALOGI("Enroll started (awaiting virtual touch via sidebar)");
            return write_cancel_signal(out);
        }
        case SES_AUTHENTICATE:
        case SES_AUTHENTICATE_WITH_CONTEXT: {
            int64_t op_id = 0;
            AParcel_readInt64(in, &op_id);
            {
                std::lock_guard<std::mutex> lock(g_ses.mu);
                g_ses.op = ActiveOp::Auth;
                g_ses.op_id = op_id;
            }
            ALOGI("Authenticate started opId=%" PRId64, op_id);
            return write_cancel_signal(out);
        }
        case SES_DETECT_INTERACTION:
        case SES_DETECT_INTERACTION_WITH_CONTEXT: {
            {
                std::lock_guard<std::mutex> lock(g_ses.mu);
                g_ses.op = ActiveOp::Detect;
            }
            return write_cancel_signal(out);
        }
        case SES_ENUMERATE_ENROLLMENTS: {
            std::vector<int32_t> ids;
            {
                std::lock_guard<std::mutex> lock(g_ses.mu);
                ids = g_ses.enrolled;
            }
            std::thread([ids] {
                call_cb(CB_ON_ENROLLMENTS_ENUMERATED, [&ids](AParcel* p) {
                    return AParcel_writeInt32Array(p, ids.empty() ? nullptr : ids.data(), static_cast<int32_t>(ids.size()));
                });
            }).detach();
            return vos::aidl::write_ok(out);
        }
        case SES_REMOVE_ENROLLMENTS: {
            std::vector<int32_t> rem;
            int32_t len = 0;
            if (AParcel_readInt32(in, &len) == STATUS_OK && len > 0 && len < 64) {
                rem.resize(static_cast<size_t>(len));
                for (int32_t i = 0; i < len; ++i) AParcel_readInt32(in, &rem[static_cast<size_t>(i)]);
            }
            {
                std::lock_guard<std::mutex> lock(g_ses.mu);
                std::vector<int32_t> kept;
                for (int32_t id : g_ses.enrolled) {
                    bool del = false;
                    for (int32_t r : rem) if (r == id) { del = true; break; }
                    if (!del) kept.push_back(id);
                }
                g_ses.enrolled = std::move(kept);
                save_enrolled_locked();
            }
            std::thread([rem] {
                call_cb(CB_ON_ENROLLMENTS_REMOVED, [&rem](AParcel* p) {
                    return AParcel_writeInt32Array(p, rem.empty() ? nullptr : rem.data(), static_cast<int32_t>(rem.size()));
                });
            }).detach();
            return vos::aidl::write_ok(out);
        }
        case SES_GET_AUTHENTICATOR_ID: {
            int64_t aid = 0;
            {
                std::lock_guard<std::mutex> lock(g_ses.mu);
                aid = g_ses.auth_id;
            }
            std::thread([aid] {
                call_cb(CB_ON_AUTH_ID_RETRIEVED, [aid](AParcel* p) { return AParcel_writeInt64(p, aid); });
            }).detach();
            return vos::aidl::write_ok(out);
        }
        case SES_INVALIDATE_AUTHENTICATOR_ID: {
            int64_t aid = 0;
            {
                std::lock_guard<std::mutex> lock(g_ses.mu);
                g_ses.auth_id = (now_ms() ^ 0x4E424650ULL) | 1LL;
                aid = g_ses.auth_id;
            }
            std::thread([aid] {
                call_cb(CB_ON_AUTH_ID_INVALIDATED, [aid](AParcel* p) { return AParcel_writeInt64(p, aid); });
            }).detach();
            return vos::aidl::write_ok(out);
        }
        case SES_RESET_LOCKOUT: {
            std::thread([] {
                call_cb(CB_ON_LOCKOUT_CLEARED, [](AParcel*) { return STATUS_OK; });
            }).detach();
            return vos::aidl::write_ok(out);
        }
        case SES_CLOSE: {
            {
                std::lock_guard<std::mutex> lock(g_ses.mu);
                g_ses.op = ActiveOp::None;
            }
            std::thread([] {
                call_cb(CB_ON_SESSION_CLOSED, [](AParcel*) { return STATUS_OK; });
                std::lock_guard<std::mutex> lock(g_ses.mu);
                if (g_ses.cb) {
                    AIBinder_decStrong(g_ses.cb);
                    g_ses.cb = nullptr;
                }
            }).detach();
            return vos::aidl::write_ok(out);
        }
        case SES_ON_POINTER_DOWN:
        case SES_ON_POINTER_UP:
        case SES_ON_UI_READY:
        case SES_ON_POINTER_DOWN_WITH_CONTEXT:
        case SES_ON_POINTER_UP_WITH_CONTEXT:
        case SES_ON_CONTEXT_CHANGED:
            return vos::aidl::write_ok(out);
        default:
            return STATUS_UNKNOWN_TRANSACTION;
    }
}

binder_status_t ifp_on_transact(AIBinder*, transaction_code_t code, const AParcel* in, AParcel* out) {
    binder_status_t meta = STATUS_OK;
    if (vos::aidl::handle_meta_tx(code, out, kIfpVersion, kIfpHash, meta)) return meta;

    switch (code) {
        case FP_GET_SENSOR_PROPS: {
            binder_status_t st = vos::aidl::write_ok(out);
            if (st == STATUS_OK) write_sensor_props(out);
            return st;
        }
        case FP_CREATE_SESSION: {
            int32_t sensor_id = 0, user_id = 0;
            AIBinder* cb = nullptr;
            AParcel_readInt32(in, &sensor_id);
            AParcel_readInt32(in, &user_id);
            if (AParcel_readStrongBinder(in, &cb) != STATUS_OK) return STATUS_BAD_VALUE;
            size_t count = 0;
            {
                std::lock_guard<std::mutex> lock(g_ses.mu);
                if (g_ses.cb) AIBinder_decStrong(g_ses.cb);
                g_ses.cb = cb;
                g_ses.user_id = user_id;
                g_ses.op = ActiveOp::None;
                load_enrolled_locked();
                count = g_ses.enrolled.size();
            }
            ALOGI("createSession sensor=%d user=%d enrolled=%zu", sensor_id, user_id, count);
            AIBinder* ses = AIBinder_new(g_ses_cls, nullptr);
            binder_status_t st = vos::aidl::write_ok(out);
            if (st == STATUS_OK) st = AParcel_writeStrongBinder(out, ses);
            if (ses) AIBinder_decStrong(ses);
            return st;
        }
        default:
            return STATUS_UNKNOWN_TRANSACTION;
    }
}

void bridge_loop() {
    vos::hw::Client client;
    while (g_alive.load()) {
        if (!client.is_connected()) {
            if (!client.connect("biometrics")) {
                usleep(500000);
                continue;
            }
            ALOGI("Connected to host HwBridge (role=biometrics)");
        }
        vos::hw::Frame f;
        if (!client.recv(f, 1000)) {
            continue;
        }
        if (f.hdr.channel == NB_CH_BIOMETRICS) {
            std::string body(f.payload.begin(), f.payload.end());
            int32_t fid = static_cast<int32_t>(vos::json::num(body, "fingerId", 1));
            handle_virtual_touch(fid, f.hdr.op == NB_OP_BIO_TOUCH);
        }
    }
}

void on_signal(int) { g_alive.store(false); }

} // namespace

int main() {
    signal(SIGTERM, on_signal);
    signal(SIGINT, on_signal);

    g_ifp_cls = AIBinder_Class_define(kIfpDesc, noop_on_create, noop_on_destroy, ifp_on_transact);
    g_ses_cls = AIBinder_Class_define(kSessionDesc, noop_on_create, noop_on_destroy, session_on_transact);
    g_cb_cls = AIBinder_Class_define(kCbDesc, noop_on_create, noop_on_destroy, nullptr);
    g_cancel_cls = AIBinder_Class_define(kCancelDesc, noop_on_create, noop_on_destroy, cancel_on_transact);

    AIBinder* svc = AIBinder_new(g_ifp_cls, nullptr);
    binder_status_t st = vos::aidl::add_service(svc, "android.hardware.biometrics.fingerprint.IFingerprint/default");
    if (st != STATUS_OK) {
        ALOGW("Failed to register IFingerprint/default: %d", st);
        return 1;
    }
    ALOGI("Registered virtual IFingerprint/default (Class 2 WEAK software sensor)");

    std::thread bridge(bridge_loop);
    vos::aidl::start_thread_pool(2);
    vos::aidl::join_thread_pool();
    g_alive.store(false);
    if (bridge.joinable()) bridge.join();
    if (svc) AIBinder_decStrong(svc);
    return 0;
}
