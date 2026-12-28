# VOS Custom ROM, Guest HALs & Hardware Bridge (LineageOS 20 · Android 13)

This guide documents VOS's **Hybrid Overlay + Full Custom ROM** architecture for running LineageOS 20 (`lineage-20.0`, `arm64_only`) `.vrom` images inside VOS's rootless `tawcroot` + `binderd` + `gfxstream` engine with host-shared and simulated hardware.

## Architecture Overview

```text
VOS Host App (:vmN process, Android SDK)
 └─ HwBridgeServer (abstract AF_UNIX socket: \0vos-hw-<vmId>)
     ├─ SimBridge      (Simulated SIM + Host TelephonyManager/SubscriptionManager sharing)
     ├─ GuestCamera    (Host Camera2 YUV_420_888 + MediaCodec video/stream + SMPTE pattern)
     ├─ WifiBridge     (Host WifiManager/ConnectivityManager mirror + simulated APs)
     ├─ GnssBridge     (Host LocationManager GPS + OSM map-picker spoof with NMEA)
     └─ SensorBridge   (Host SensorManager IMU + simulated resting/motion sensors)
            ▲
            │  20-byte NBHW binary header + JSON / NV21 frames (custom-rom/protocol/vos_hw_proto.h)
            ▼
Guest Container (tawcroot + binderd + gfxstream + libvine_vk_shim.so)
 └─ Guest Overlay (app/src/main/assets/guest/common/) & Custom ROM HALs (/vendor/bin/*)
     ├─ vos-hwd          (System properties, shared state, agent channel)
     ├─ vos-rild         (Legacy/HIDL/AIDL RIL bridge -> SIM/operator/signal state)
     ├─ vos-gnss         (IGnss binder NDK service -> non-mock GPS + $GPGGA NMEA)
     ├─ vos-camera       (ICameraProvider binder NDK service, in /system/bin -> Camera2)
     ├─ vos-supplicant   (Wi-Fi / supplicant binder NDK service + netemu wlan0)
     ├─ vos-sensors      (ISensors binder NDK service -> host/simulated IMU)
     ├─ vos-clip.jar     (Guest clipboard sync daemon)
     ├─ VosBridge.apk    (Guest notification listener + app list/icon/launch RPCs)
     └─ VosFrameworkOverlay.apk (Static RRO: voice/SMS/SIM slot config)
```

## Subsystems

### 1. SIM Simulation & Real Device SIM Sharing (`NB_CH_SIM`)
- **Simulated mode (`simMode = "simulated"`)**: `SimBridge` serves carrier name, MCC/MNC, ISO country, phone number, ICCID, IMSI, IMEI, network type (`LTE`/`NR`), and signal dBm.
- **Host SIM sharing (`simMode = "host_share"`)**: `SimBridge` reads the phone's active `TelephonyManager` and `SubscriptionManager` metadata (`READ_PHONE_STATE`, `READ_PHONE_NUMBERS`) and mirrors it into the guest.
- **Guest side**: `vos-hwd` and `vos-rild` keep `gsm.*` properties and RIL state updated live alongside `VosFrameworkOverlay.apk` (`config_num_physical_slots=1`, `config_voice_capable=true`, `config_sms_capable=true`) and `android.hardware.telephony.gsm.xml`.
- *Android security note*: Unrooted host apps cannot open raw cellular voice channels or forward arbitrary UICC APDUs without carrier privileges/OMAPI or root/Shizuku, so host SIM sharing mirrors subscription/operator/network state while simulated mode provides a synthetic SIM identity.

### 2. Camera (`/data/local/vos-cam`)
- **Host Camera (`host_both`, `host_back`, `host_front`)**: `GuestCamera` lists the phone's cameras in `/system/etc/vos-cameras` before the start, listens on the guest's `/data/local/vos-cam` socket and opens `Camera2` when a guest app opens a camera: preview frames in the sizes the phone supports, photos as the phone's own JPEGs, flash and zoom.
- **Custom Streaming (`stream`)**: `VirtualCamera` decodes local video files or `content://` URIs via `MediaExtractor` + `MediaCodec` (falling back to animated SMPTE color bars if no stream URI is set).
- **Guest side**: `vos-camera` (`custom-rom/hals/camera/vos_camera.cpp`, NestBox's driver) is in `/system/bin`, because from Android 14 on programs in `/vendor` cannot use `libcamera_metadata.so`. Android 10 has no camera.
- **Full ROM note**: `a13gapps` (`64_32` Waydroid image) strips 32-bit `mediaserver`/camera binaries on 64-bit-only hosts (`rootless_prep.cpp`). Building `lineage_vos_arm64-userdebug` (`core_64_bit_only.mk`) keeps `cameraserver` and `mediaserver` native 64-bit binaries.

### 3. Wi-Fi & Networking (`NB_CH_WIFI`)
- **Host Mirror (`wifiMode = "host_mirror"`)**: `WifiBridge` reads the host's `ConnectivityManager` / `WifiInfo` (SSID when `ACCESS_FINE_LOCATION` is granted, BSSID, RSSI, frequency, link speed) and syncs state to `tawcroot`'s `netemu` as well as `vos-supplicant`.
- **Simulated / Ethernet / Mobile (`simulated`, `ethernetEnabled`)**: Emulates configurable SSID/BSSID/RSSI scan lists, switches to virtual `eth0`, or falls back to cellular data via `tawcroot/src/netemu.c` (`lo`, `eth0`, `wlan0`).

### 4. Location / GNSS (`NB_CH_GNSS`)
- **Custom HAL (`vos-gnss`)**: Registers `IGnss` via NDK binder (`libbinder_ndk`), streams `GnssLocation` fixes and `$GPGGA` NMEA sentences from `GnssBridge` (`auto`, `host_gps`, `spoof`), and reports hardware GNSS fixes (`isFromMockProvider() == false`). Host location polling is gated on active guest GNSS requests.
- **Stock `.vrom` fallback**: `ModernEngine` can also inject coordinates via `cmd location` when needed.

### 5. Sensors, Clipboard & GPU (`NB_CH_SENSORS`, `NB_OP_SYS_CLIPBOARD`, `gfxstream`)
- **Sensors (`vos-sensors`)**: `SensorBridge` forwards host `SensorManager` accelerometer/gyroscope/magnetometer events or provides simulated resting IMU values.
- **Clipboard (`vos-clip.jar`)**: Bidirectional text clipboard sync between host `ClipboardManager` and guest Android via `NB_OP_SYS_CLIPBOARD`.
- **GPU & Adreno Compatibility (`scripts/vk_ahb_shim.c`)**: `libvine_vk_shim.so` is loaded via `ANDROID_EMU_VK_LOADER_PATH` for `libvine_kumquat.so`. On drivers such as Adreno 740 (ColorOS 17) and Adreno 630 where `vkAllocateMemory` with AHardwareBuffer export fails on formats like `VK_FORMAT_R8_UNORM` or `BGRA_8888`, it allocates an `AHardwareBuffer` directly and imports it via `VkImportAndroidHardwareBufferInfoANDROID`, and falls back `vkQueueSubmit2` to `vkQueueSubmit` when absent. `GuestProps` defaults SurfaceFlinger to `debug.renderengine.backend=gles` (unless Skia Vulkan HWUI is enabled) to avoid ANGLE `EGLImage`/`VkImageView` churn.

---

## Step 1: Build & Stage the Guest HAL Daemons, Bridge & RRO

Compiles all 6 NDK binaries (`vos-hwd`, `vos-rild`, `vos-gnss`, `vos-sensors`, `vos-camera`, `vos-supplicant`), `vos-clip.jar`, `VosBridge.apk`, and `VosFrameworkOverlay.apk` using your local Android SDK + NDK `28.2.13676358`, and stages everything into `app/src/main/assets/guest/common/` (deployed automatically on boot by `GuestProps.writeOverlay()`):

```bash
bash custom-rom/build_hals.sh "$ANDROID_HOME"
```

## Step 2: Repack a Standalone `.vrom` Offline (No AOSP Checkout Required)

Uses `e2fsck`, `resize2fs`, and `debugfs` (`e2fsprogs`) to inject VOS's guest overlay directly into an existing `.vrom` or official Waydroid OTA images:

```bash
# Repack an existing .vrom
python3 custom-rom/repack_vrom.py waydroid-lineage20-gapps.vrom VOS-Custom-a13gapps.vrom

# Or download Waydroid OTA images, rebuild HALs, and pack a .vrom directly
python3 custom-rom/repack_vrom.py --waydroid-ota --arch arm64 --system-type GAPPS --build-hals --sdk "$ANDROID_HOME" -o VOS-Custom-a13gapps.vrom

# Inspect HALs and properties inside a .vrom
python3 custom-rom/repack_vrom.py --inspect VOS-Custom-a13gapps.vrom
```

Inside a running guest shell (`adb` or helper `exec`), verify the hardware bridge connection:
```sh
/vendor/bin/vos-hwd --oneshot
```

## Step 3: Build the Full Custom ROM (`.vrom`)

Requires a Linux / WSL2 build machine with ~300–450+ GB free NVMe disk and 32–64 GB RAM:

```bash
# LineageOS 20 (Android 13)
mkdir -p ~/lineage20 && cd ~/lineage20
repo init -u https://github.com/LineageOS/android.git -b lineage-20.0 --git-lfs
bash /path/to/NestBox/custom-rom/lineage20/build_rom.sh ~/lineage20 ~/VOS-Lineage20-Custom.vrom

# LineageOS 23.2 (Android 16, arm64-only, AIDL v4 RIL)
mkdir -p ~/lineage23 && cd ~/lineage23
repo init -u https://github.com/LineageOS/android.git -b lineage-23.2 --git-lfs
bash /path/to/NestBox/custom-rom/lineage23/build_rom.sh ~/lineage23 ~/VOS-Lineage23-Custom.vrom

# LineageOS 24.0 (Android 17, arm64-only, AIDL v4 RIL)
mkdir -p ~/lineage24 && cd ~/lineage24
repo init -u https://github.com/LineageOS/android.git -b lineage-24.0 --git-lfs
bash /path/to/NestBox/custom-rom/lineage24/build_rom.sh ~/lineage24 ~/VOS-Lineage24-Custom.vrom
```

Import the `.vrom` in VOS (`New machine` -> `Import ROM`), or publish it to GitHub Releases and update `roms/catalog.json` (which Gradle automatically embeds into the APK as `assets/catalog.json` and `Catalog.init()` loads on startup).

## GitHub Actions CI

- `.github/workflows/build-rom-and-apk.yml`: builds guest HALs, `libtawcroot.so`, `libvine_helper.so` (+ runtime/Wayland/pulse/gralloc/shims), runs `tawcroot` netemu host tests, builds `app-debug.apk` + Gradle unit tests, and optionally repacks & publishes `VOS-Custom-a13gapps.vrom`.
- `.github/workflows/build-rom.yml`: manual workflow to repack a `.vrom` from Wayondroid or Waydroid OTA (`GAPPS` / `VANILLA` / `FOSS`).
- `.github/workflows/build-lineage20-rom.yml`: manual workflow to build the full LineageOS 20 (Android 13) custom ROM on a self-hosted/large runner.
- `.github/workflows/build-lineage23-rom.yml`: manual workflow to build the full LineageOS 23.2 (Android 16) custom ROM on a self-hosted/large runner.
- `.github/workflows/build-lineage24-rom.yml`: manual workflow to build the full LineageOS 24.0 (Android 17) custom ROM on a self-hosted/large runner.
