# NestBox Custom ROM & Hardware Bridge (LineageOS 20 · Android 13)

This guide documents the **Hybrid Overlay + Full Custom ROM** architecture for running a custom Android 13 (`lineage-20.0`, `arm64_only`) `.vrom` inside NestBox's rootless Wayondroid engine with simulated and host-shared hardware.

## Architecture Overview

```
NestBox Host App (:vmN process, Android SDK)
 └─ HwBridgeServer (abstract AF_UNIX socket: \0nestbox-hw-<vmId>)
     ├─ SimBridge      (Simulated SIM + Host TelephonyManager/SubscriptionManager sharing)
     ├─ CameraBridge   (Host Camera2 YUV_420_888 + MediaCodec MP4/RTSP/stream + test pattern)
     ├─ WifiBridge     (Host WifiManager/ConnectivityManager mirror + simulated APs)
     ├─ GnssBridge     (Host LocationManager GPS + spoofed pin with synthesized NMEA)
     └─ SensorBridge   (Host SensorManager IMU + simulated resting/motion sensors)
            ▲
            │  20-byte NBHW binary header + JSON / NV21 frames (custom-rom/protocol/nestbox_hw_proto.h)
            ▼
Guest Container (tawcroot + binderd + gfxstream)
 ├─ Hybrid Overlay (app/src/main/assets/guest/common/ -> /vendor/bin/nestbox-hwd)
 └─ Full Custom ROM HALs (/vendor/bin/hw/*, LineageOS 20)
     ├─ android.hardware.gnss-service.nestbox            (IGnss -> non-mock GPS + NMEA)
     ├─ android.hardware.camera.provider-service.nestbox (ICameraProvider -> Camera2)
     ├─ android.hardware.radio-service.nestbox           (IRadioSim/Network/Modem -> RIL)
     ├─ android.hardware.wifi-service.nestbox            (IWifi + wlan0)
     └─ android.hardware.sensors-service.nestbox         (ISensors -> IMU)
```

## Subsystems

### 1. SIM Simulation & Real Device SIM Sharing (`NB_CH_SIM`)
- **Simulated mode (`simMode = "simulated"`)**: `SimBridge` serves carrier name, MCC/MNC, ISO country, phone number, ICCID, IMSI, IMEI, network type (`LTE`/`NR`), and signal dBm.
- **Host SIM sharing (`simMode = "host_share"`)**: `SimBridge` reads the phone's active `TelephonyManager` and `SubscriptionManager` metadata (`READ_PHONE_STATE`, `READ_PHONE_NUMBERS`) and mirrors it into the guest.
- **Guest side**:
  - Hybrid overlay: `nestbox-hwd` keeps `gsm.*` system properties updated live and writes `/run/user/1000/nestbox/sim.json`.
  - Full ROM: `android.hardware.radio-service.nestbox` implements `IRadioSim` and enables `com.android.phone` via `config_voice_capable=true` and `android.hardware.telephony.gsm.xml`.
  - *Android security note*: Unrooted host apps cannot open raw cellular voice channels or forward arbitrary UICC APDUs without carrier privileges/OMAPI or root/Shizuku, so host SIM sharing mirrors subscription/operator/network state and metadata while simulated mode provides full synthetic SIM identity.

### 2. Camera (`NB_CH_CAMERA`)
- **Host Camera (`host_back`, `host_front`)**: `CameraBridge` opens `CameraManager` (`Camera2`), captures `ImageFormat.YUV_420_888` frames via `ImageReader`, and converts them to tight `NV21`.
- **Custom Streaming (`stream`)**: `CameraBridge` decodes local video files / `content://` URIs or streams via `MediaExtractor` + `MediaCodec` (with an animated SMPTE color-bars NV21 fallback if no stream URI is set).
- **Full ROM requirement**: `a13gapps` (64_32 Waydroid image) strips 32-bit `mediaserver`/camera binaries on 64-bit-only hosts (`rootless_prep.cpp`). Building `lineage_nestbox_arm64-userdebug` (`core_64_bit_only.mk`) ensures `cameraserver` and `mediaserver` are native 64-bit binaries alongside `android.hardware.camera.provider-service.nestbox`.

### 3. Wi-Fi (`NB_CH_WIFI`)
- **Host Mirror (`wifiMode = "host_mirror"`)**: `WifiBridge` reads the host's `ConnectivityManager`/`WifiInfo` (SSID when `ACCESS_FINE_LOCATION` is granted, BSSID, RSSI, frequency, link speed).
- **Simulated (`wifiMode = "simulated"`)**: Emulates a configurable SSID/BSSID/RSSI and scan list.
- **Full ROM + `tawcroot`**: `tawcroot/src/netemu.c` (`--fake-net`) exposes `lo` (index 1), `eth0` (index 2), and `wlan0` (index 3, `DEVTYPE=wlan`) over `rtnetlink`, `SIOC*` ioctls, `/sys/class/net/wlan0`, and `/proc/sys/net/*/wlan0`. Full framework `TRANSPORT_WIFI` pairs this with `android.hardware.wifi-service.nestbox` (and `nl80211`/wificond support in the ROM).

### 4. Location / GNSS (`NB_CH_GNSS`)
- **Stock `.vrom` fallback**: `ModernEngine.startLocation()` injects coordinates via `cmd location providers add-test-provider` (detectable via `Location.isMock()`).
- **Custom ROM (`android.hardware.gnss-service.nestbox`)**: Registers `IGnss/default`, streams `GnssLocation` fixes + valid `$GPGGA` NMEA from `GnssBridge` (`auto`, `host_gps`, `spoof`), and reports genuine hardware GNSS fixes with `isFromMockProvider() == false`.

### 5. Sensors & Extras (`NB_CH_SENSORS`, `NB_CH_BT`, `NB_CH_SYSTEM`)
- `SensorBridge` forwards host `SensorManager` accelerometer/gyroscope/magnetometer events or provides simulated resting IMU values to `android.hardware.sensors-service.nestbox` (replacing `waydroid.stub_sensors_hal=1`).

---

## Step 1: Build & Test the Hybrid Overlay (Immediate)

Compiles `nestbox-hwd`, `nestbox-rild`, and `NestboxFrameworkOverlay.apk` (static RRO enabling `config_num_physical_slots=1`, `config_voice_capable=true`, `config_sms_capable=true`) using the local Android SDK/NDK and stages them into `app/src/main/assets/guest/common/` (deployed automatically by `GuestProps.writeOverlay()`):

```bash
bash custom-rom/build_hals.sh /home/googa/Android/Sdk
```

To bake the overlay directly into a standalone `.vrom` offline (without a 300 GB LineageOS source checkout, using `e2fsck`/`resize2fs`/`debugfs`):

```bash
python3 custom-rom/repack_vrom.py waydroid-lineage20-gapps.vrom NestBox-Custom.vrom
```

Inside a running guest shell (`adb` or `exec`), test the connection to the host bridge:
```sh
/vendor/bin/nestbox-hwd --oneshot
```

---

## Step 2: Build the Full LineageOS 20 Custom ROM (`.vrom`)

Requires a Linux / WSL2 build machine with ~300 GB free disk and 32 GB RAM:

```bash
mkdir -p ~/lineage20 && cd ~/lineage20
repo init -u https://github.com/LineageOS/android.git -b lineage-20.0 --git-lfs
bash /path/to/NestBox/custom-rom/lineage20/build_rom.sh ~/lineage20 ~/NestBox-Lineage20-Custom.vrom
```

Import `NestBox-Lineage20-Custom.vrom` in NestBox (`New machine` -> `Import ROM`).
