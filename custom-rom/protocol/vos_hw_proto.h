#pragma once
/*
 * VOS Host <-> Guest Hardware Bridge Wire Protocol (v1)
 *
 * Transport: AF_UNIX SOCK_STREAM on abstract socket "\0vos-hw-<vm_id>"
 * (or ro.vos.hw_socket property).
 *
 * Frame layout (little-endian):
 *   struct NbHwHeader {
 *       uint32_t magic;       // NB_HW_MAGIC ('NBHW' = 0x4E424857)
 *       uint16_t version;     // 1
 *       uint16_t channel;     // NbHwChannel
 *       uint16_t op;          // channel-specific opcode
 *       uint16_t flags;       // NB_HW_FLAG_*
 *       uint32_t seq;         // request sequence number (0 for async push)
 *       uint32_t payload_len; // byte length of payload immediately following
 *   }; // 20 bytes
 *
 * Control / state payloads are UTF-8 JSON objects for forward compatibility.
 * Camera frames (NB_CH_CAMERA / NB_OP_CAM_FRAME) carry a binary NbCamFrameHeader
 * followed by tight I420/NV21 pixel bytes (or a zero-copy memfd passed via SCM_RIGHTS
 * when NB_HW_FLAG_HAS_FD is set).
 */

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#define NB_HW_MAGIC      0x4E424857u /* "NBHW" */
#define NB_HW_VERSION    1u
#define NB_HW_MAX_FRAME  (16u * 1024u * 1024u)

#define NB_HW_FLAG_REPLY  (1u << 0)
#define NB_HW_FLAG_ERROR  (1u << 1)
#define NB_HW_FLAG_PUSH   (1u << 2)
#define NB_HW_FLAG_HAS_FD (1u << 3)

enum NbHwChannel {
    NB_CH_SYSTEM  = 0,
    NB_CH_SIM     = 1,
    NB_CH_CAMERA  = 2,
    NB_CH_WIFI    = 3,
    NB_CH_GNSS    = 4,
    NB_CH_SENSORS    = 5,
    NB_CH_BT         = 6,
    NB_CH_BIOMETRICS = 7,
};

/* NB_CH_SYSTEM ops */
enum NbSystemOp {
    NB_OP_SYS_HELLO      = 1, /* guest -> host: {"role":"gnss|camera|ril|wifi|sensors|agent|bridge"} */
    NB_OP_SYS_CONFIG     = 2, /* host <-> guest: current hardware profile snapshot */
    NB_OP_SYS_PING       = 3,
    NB_OP_SYS_CLIPBOARD  = 4, /* bidirectional clipboard sync */
    NB_OP_SYS_NOTIF      = 5, /* guest -> host push: posted/removed guest notification */
    NB_OP_SYS_APPS       = 6, /* host -> guest RPC: list apps, fetch icon PNG, launch app */
};

/* NB_CH_SIM ops */
enum NbSimOp {
    NB_OP_SIM_GET_STATE  = 1, /* returns full SIM/operator/IMEI/IMSI/ICCID/signal JSON */
    NB_OP_SIM_EVENT      = 2, /* host -> guest push when SIM/signal/SMS changes */
    NB_OP_SIM_SEND_SMS   = 3, /* guest -> host: send SMS via host/log */
    NB_OP_SIM_SET_DATA   = 4, /* guest -> host: data registration query */
    NB_OP_SIM_UICC_APDU  = 5, /* guest -> host: OMAPI / UICC APDU exchange (real SIM share) */
};

/* NB_CH_CAMERA ops */
enum NbCamOp {
    NB_OP_CAM_LIST       = 1, /* guest -> host: list virtual cameras & capabilities */
    NB_OP_CAM_OPEN       = 2, /* guest -> host: {"id":"0","width":1280,"height":720,"fps":30,"fmt":"nv21"} */
    NB_OP_CAM_CLOSE      = 3, /* guest -> host: {"id":"0"} */
    NB_OP_CAM_REQ_FRAME  = 4, /* guest -> host: {"id":"0"} */
    NB_OP_CAM_FRAME      = 5, /* host -> guest: NbCamFrameHeader + pixel bytes (or memfd) */
    NB_OP_CAM_EVENT      = 6, /* host -> guest: camera source changed / stream status */
};

/* NB_CH_WIFI ops */
enum NbWifiOp {
    NB_OP_WIFI_GET_STATE = 1, /* guest -> host: current Wi-Fi connection, IP, RSSI, SSID, BSSID */
    NB_OP_WIFI_SCAN      = 2, /* guest -> host: trigger / fetch AP scan results */
    NB_OP_WIFI_CONNECT   = 3, /* guest -> host: connect to simulated/mirrored AP */
    NB_OP_WIFI_DISCONNECT= 4,
    NB_OP_WIFI_EVENT     = 5, /* host -> guest push when host Wi-Fi state changes */
};

/* NB_CH_GNSS ops */
enum NbGnssOp {
    NB_OP_GNSS_START     = 1, /* guest -> host: start fix stream (interval_ms) */
    NB_OP_GNSS_STOP      = 2, /* guest -> host: stop fix stream */
    NB_OP_GNSS_FIX       = 3, /* host -> guest: lat, lng, alt, speed, bearing, acc, time_ms, nmea, svs */
    NB_OP_GNSS_GET_FIX   = 4, /* guest -> host: pull latest fix immediately */
};

/* NB_CH_SENSORS ops */
enum NbSensorOp {
    NB_OP_SENS_ENABLE    = 1, /* guest -> host: {"type":1,"rate_hz":50,"enabled":true} */
    NB_OP_SENS_BATCH     = 2, /* host -> guest: batched sensor events */
};

/* NB_CH_BT ops */
enum NbBtOp {
    NB_OP_BT_GET_STATE   = 1,
    NB_OP_BT_HCI_PACKET  = 2, /* raw H4 HCI packet passthrough */
};

/* NB_CH_BIOMETRICS ops (virtual software fingerprint sensor for testing) */
enum NbBioOp {
    NB_OP_BIO_TOUCH      = 1, /* host -> guest push: {"fingerId":1} */
    NB_OP_BIO_FAIL       = 2, /* host -> guest push: simulate non-matching touch */
};

enum NbCamPixelFormat {
    NB_CAM_FMT_NV21    = 1,
    NB_CAM_FMT_I420    = 2,
    NB_CAM_FMT_RGBA8888= 3,
};

#pragma pack(push, 1)
struct NbHwHeader {
    uint32_t magic;
    uint16_t version;
    uint16_t channel;
    uint16_t op;
    uint16_t flags;
    uint32_t seq;
    uint32_t payload_len;
};

struct NbCamFrameHeader {
    uint32_t camera_id;
    uint32_t width;
    uint32_t height;
    uint32_t stride;
    uint32_t format;      /* NbCamPixelFormat */
    uint32_t data_bytes;  /* 0 when pixels are in attached memfd */
    int64_t  timestamp_ns;
};
#pragma pack(pop)

#ifdef __cplusplus
}
#endif
