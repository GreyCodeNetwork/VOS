<div align="center">

<img src="docs/logo.svg" alt="VOS logo" width="112" />

# VOS

### A second Android inside your phone — no root, no PC

[![Latest release](https://img.shields.io/github/v/release/GreyCodeNetwork/VOS?include_prereleases&label=release&color=4C8DFF)](https://github.com/GreyCodeNetwork/VOS/releases)
[![Downloads](https://img.shields.io/github/downloads/GreyCodeNetwork/VOS/total?color=4C8DFF)](https://github.com/GreyCodeNetwork/VOS/releases)
[![Android](https://img.shields.io/badge/Android-10%2B-3DDC84?logo=android&logoColor=white)](#-device-compatibility)
[![Guest](https://img.shields.io/badge/guest-LineageOS%2020%20%C2%B7%20Android%2013-1f2f4d)](#-engine)
[![Tested](https://img.shields.io/badge/tested-OnePlus%2012R%20%C2%B7%20ColorOS%2017-2ea043)](#-device-compatibility)
[![License: GPL v3](https://img.shields.io/badge/License-GPL_v3-blue.svg)](LICENSE)
[![Stars](https://img.shields.io/github/stars/GreyCodeNetwork/VOS?style=flat&logo=github&color=ffb300)](https://github.com/GreyCodeNetwork/VOS/stargazers)

</div>

VOS runs full virtual Android machines inside a normal app, in the style of VMOS — **no root on the phone, no PC required**. It boots **LineageOS 20 (Android 13) with Google apps** on your phone's own Vulkan GPU through a rootless userspace container (`tawcroot` + `binderd` + `gfxstream`), custom NDK hardware HALs, and OEM background-survival tuning for **ColorOS** and **HyperOS**.

> [!NOTE]
> **Tested on OnePlus 12R (CPH2585 · ColorOS 17 · Android 17 · Snapdragon 8 Gen 2 · Adreno 740 · 16 GB RAM)** and **Redmi Note 14 Pro+ (HyperOS 3 · Android 16 · Snapdragon 7s Gen 3 · Adreno 810)**.
> Still in active alpha — do not keep irreplaceable data solely inside a virtual machine yet.

## 📑 Contents

- [Features](#-features)
- [Screenshots](#-screenshots)
- [Engine](#-engine)
- [Device compatibility](#-device-compatibility)
- [Download and install](#-download-and-install)
- [First-time setup](#-first-time-setup)
- [Using VOS](#-using-vos)
- [How VOS was built (Architecture & Build Guide)](#-how-vos-was-built-architecture--build-guide)
- [FAQ and troubleshooting](#-faq-and-troubleshooting)
- [Roadmap](#-roadmap)
- [Credits and acknowledgments](#-credits-and-acknowledgments)

## ✨ Features

- **No root needed** — machines run as isolated app processes (`:vm1`…`:vm4`) on the phone's own kernel via `tawcroot` seccomp syscall trapping
- **Android 13 with Google Play** — LineageOS 20 (`arm64_only`) with Play Services, Play Store, and custom `.vrom` support
- **More systems, marked TEST** — Android 10, 16 and 17 (LineageOS 17.1, 23.2, 24.2; with Google or without) and newer 64-bit builds of Android 13. They start on a Linux test bench with VOS's engine but have not been tried on a phone. The simulated SIM works on Android 13 only, LSPosed too; Android 10 has software rendering and no camera
- **Hardware-accelerated GPU (`gfxstream` + Vulkan)** — runs guest GLES/Vulkan on the phone's Vulkan driver, with VOS's `libvine_vk_shim.so` AHB-import & `vkQueueSubmit2` compatibility wrapper for Adreno drivers (including Adreno 740 on ColorOS 17 and Adreno 630), cross-process ASG futex wakeups, and performance-core CPU pinning
- **Full-screen machines + Floating Hover Sidebar** — VMOS-style full-screen view (three-finger tap to minimize) plus an optional sleek edge sidebar (`HoverService`) for live system stats, quick ADB APK installs, and shared-folder transfers while a guest runs
- **Host hardware bridge & 6 custom guest HAL daemons** (`vos-hw-<vmId>`):
  - **SIM & RIL (`vos-rild`)** — simulated SIM profiles (carrier, MCC/MNC, phone number, ICCID/IMSI/IMEI, 5G/LTE/3G) or host SIM metadata sharing
  - **Camera (`vos-camera`)** — host back/front `Camera2` passthrough with the phone's own picture sizes, flash and zoom, local video/`MediaCodec` streaming, or SMPTE test pattern
  - **Wi-Fi & Networking (`vos-supplicant` + `tawcroot` `netemu`)** — host Wi-Fi scan/connection mirroring, simulated APs, virtual Ethernet (`eth0`), or mobile-data fallback
  - **GNSS / GPS (`vos-gnss`)** — host GPS passthrough or OpenStreetMap + Nominatim map-picker location spoofing with synthesized NMEA
  - **Sensors (`vos-sensors`)** — host accelerometer/gyroscope/magnetometer passthrough or simulated IMU
  - **Bidirectional Clipboard (`vos-clip.jar`)** and **Audio (`vine_pulse` → AAudio)**
  - **Guest Notifications & App Launcher (`VosBridge.apk`)** — forwards guest notifications to your phone and lets you browse, launch, and pin guest apps directly to your phone's home screen (`AppsScreen`, `LauncherShortcuts`)
- **OEM background survival (ColorOS & HyperOS)** — OEM-aware first-run setup (`ColorOS setup` / `Xiaomi setup`), kill detection via heartbeat files with **Resume**, and built-in **Wireless debugging ADB pairing** (`libadb-android`) to lift Android's 32-process child limit without a PC
- **Resource presets, custom CPU/RAM/resolution/refresh-rate caps & thermal guard** — Battery (2 cores, 2 GB, 30 fps), Balanced (4 cores, 3 GB, 60 fps), Performance (6 cores, 4 GB, 90 fps), custom per-machine CPU, RAM, resolution (`360–2160 × 640–4096`), and refresh rate (up to host max Hz, e.g. 120 Hz), Low memory mode, live PSS RAM & temperature readout, and thermal throttling (`42°C`)
- **Guest Root (`su`) & LSPosed (Riru) without `ptrace`** — guest-only set-uid `su` (`libnbsu.so`) and `LSPosed` v1.9.2 (`libvos_riru.so` `LD_PRELOAD` + Dobby Zygote bridge, `libvos_lspd.so`, `libvos_daemon.so`) inside the rootless container while the host stays unrooted
- **Host App-Drawer Stub APKs & Shortcuts** — package guest apps into signed standalone mini launcher stub APKs (`:stub` + `StubApkBuilder` / `HostStubManager`, installed via `HostAdb` or `PackageInstaller`) so guest apps appear in your phone's App Drawer alongside launcher shortcuts
- **Real Container Snapshots** — capture, restore, and delete snapshots of guest `/data` + `tawcroot` ownership/ID metadata (`SnapshotManager`) preserving POSIX permissions and symlinks
- **App & File Transfer + Built-in Guest ADB** — copy installed phone apps (including split APKs) or local APKs into a guest, and live-share phone `/sdcard/VOS` ↔ guest `/sdcard/Host`
- **Automatic boot diagnostics** — saves guest logcat, crash reports, kernel log, and engine logs to `/sdcard/VOS/logs` on boot failure

## 📸 Screenshots

### Tested on OnePlus 12R · ColorOS 17 (Android 17 · Snapdragon 8 Gen 2 · Adreno 740)

<p align="center">
  <img src="docs/screenshots/oneplus-home.png" width="30%" alt="VOS Machines screen on OnePlus 12R ColorOS 17" />
  <img src="docs/screenshots/oneplus-detail.png" width="30%" alt="VOS Machine detail screen on OnePlus 12R ColorOS 17" />
  <img src="docs/screenshots/oneplus-guest.png" width="30%" alt="Android 13 LineageOS 20 guest with Google Play running inside VOS on OnePlus 12R" />
</p>

<p align="center"><sub>Real device screenshots on OnePlus 12R (ColorOS 17, 16 GB RAM): Machines dashboard · Machine controls &amp; 90 fps Performance profile · Running Android 13 + GApps guest</sub></p>

<details>
<summary>Additional UI screens (Wizard · Setup · Boot console · Settings)</summary>

<p align="center">
  <img src="docs/screenshots/new-machine.png" width="23%" alt="New machine wizard" />
  <img src="docs/screenshots/setup.png" width="23%" alt="First-time phone setup" />
  <img src="docs/screenshots/boot.png" width="23%" alt="Boot console" />
  <img src="docs/screenshots/settings.png" width="23%" alt="Settings" />
</p>

</details>

## 🧩 Engine

| | |
|---|---|
| Container runtime | [Wayondroid](https://github.com/yoro1836/wayondroid) (`tawcroot` seccomp runtime + `binderd` userspace binder + `vine_wl` + `vine_pulse`) |
| GPU stack | `gfxstream` + `Mesa` (`vulkan.gfxstream.so`) + `rutabaga_gfx` (`vine_kumquat`) + VOS `libvine_vk_shim.so` |
| Guest OS | LineageOS 20 · Android 13 (`arm64_only`, with Google apps) or custom repacked `.vrom`; for testing, Android 10, 16 and 17 |
| Guest HAL layer | 6 NDK daemons (`vos-hwd`, `vos-rild`, `vos-gnss`, `vos-sensors`, `vos-camera`, `vos-supplicant`), `vos-clip.jar`, `VosFrameworkOverlay.apk` |
| Download size | ~1.2 GB with Google apps · ~750 MB without |
| Storage per machine | ~6 GB while installing; the unpacked system images (~2 GB) are deleted after the first complete start |
| Concurrent machines | Multiple (`:vm1`…`:vm4` foreground service processes) |

## 📱 Device compatibility

| Phone | Status |
|---|---|
| **OnePlus 12R (`CPH2585`) · Snapdragon 8 Gen 2 · Adreno 740 · 16 GB · ColorOS 17 (Android 17)** | ✅ **Tested** — Android 13 + GApps boots and runs (up to 90 fps, GPU accelerated, Wi-Fi/SIM/GNSS/Camera/Clipboard/ADB) |
| **Redmi Note 14 Pro+ · Snapdragon 7s Gen 3 · Adreno 810 · HyperOS 3 (Android 16)** | ✅ **Tested** — Android 13 + GApps boots and runs |
| Other Snapdragon (Adreno) arm64 phones | ❔ Expected to work (Adreno AHB shim included for Adreno 630/740/810 class drivers) |
| MediaTek, Exynos, Tensor and Kirin arm64 phones (Mali / Xclipse / PowerVR) | ❔ Untested; if the GPU cannot start a machine, VOS retries with software rendering where the CPU supports it |
| Phones running with 16 KB memory pages | ❌ The Android 13 guest cannot load; VOS says so before downloading |
| x86_64 emulators | 🧪 Demo engine only (UI testing) |

**Minimum:** `arm64-v8a` phone, Android 10 (API 29+), 6 GB RAM, 8 GB free storage.
**Recommended:** 12–16 GB RAM, Adreno GPU, Wi-Fi for the one-time Wireless debugging setup.

VOS adapts to the phone it runs on:

- **Graphics:** a machine starts on the phone's GPU. If the GPU driver stops it from booting, VOS starts it again with software rendering and remembers that until the phone or VOS is updated. Software rendering is slower, and is not used on Armv9 chips that hide SVE, where it crashes. *Settings › GPU acceleration* off and on tries the GPU again.
- **Memory:** presets give a machine at most 2 GB on 4 GB phones and 3 GB on 6 GB phones, and new machines default to a smaller screen there.
- **Setup:** the steps match Samsung, vivo/iQOO, Huawei/Honor, Tecno/Infinix/itel and ASUS as well as ColorOS and Xiaomi. Steps a phone does not have are left out.

> [!NOTE]
> 32-bit-only guest systems (such as Android 4.4) cannot run: modern SoCs like Snapdragon 8 Gen 2 / 7s Gen 3 and `waydroid_arm64_only` guests are 64-bit only.

## ⬇️ Download and install

1. Download `VOS-<version>.apk` from [Releases](https://github.com/GreyCodeNetwork/VOS/releases).
2. Install the APK on your phone (allow installing from your browser or file manager).
3. Open VOS (`io.greycode.vos`) and complete the first-time setup checklist.

## 🛠 First-time setup

VOS detects your phone's maker and opens the matching setup screen on first launch. **Skip for now** leaves it at any point. For ColorOS and Xiaomi the steps are:

| Check | ColorOS (OnePlus / OPPO / realme) | HyperOS / MIUI (Xiaomi / Redmi / POCO) |
|---|---|---|
| **Auto-launch / Autostart** | App info › Battery usage › Allow auto-launch | Security › Permissions › Autostart |
| **Battery** | Allow background activity & disable optimization | App info › Battery saver › No restrictions |
| **Lock in Recents** | Open Recents › `⋮` › Lock | Long-press VOS card in Recents › Lock |
| **Floating windows** | Settings › Apps › Display over other apps | Other permissions › Display pop-up windows |
| **Background process limit** | Developer options › Wireless debugging | Developer options › Wireless debugging |

**Lifting Android's 32-process limit (no PC required):**
Android 12 and newer kill apps whose child processes exceed 32 (`max_phantom_processes`), while a guest Android runs 60+ processes. On Android 14+, turn on **Disable child process restrictions** in Developer options if your phone has it. Otherwise VOS disables this limit via local Wireless debugging:

1. Connect to Wi-Fi and tap **Fix** on **Background process limit**.
2. Enable **Wireless debugging** in Developer options and tap **Pair device with pairing code**.
3. Enter the 6-digit pairing code into the **VOS notification** (on HyperOS, also enable *USB debugging (Security settings)* if prompted).

## 🚀 Using VOS

- **Create a machine:** Tap **+ New machine** → pick **Android 13 + Google**, or **Android 13** without Google apps for phones with little memory (or **Import ROM** for a custom `.vrom`) → choose a preset & resolution → **Create and start**. Placing a `.vrom` in `/sdcard/Download` or `/sdcard/VOS/roms` skips downloading; VOS matches it by size and SHA-256.
- **Navigation inside a machine:** Phone Back goes to the guest. **Tap with three fingers** (or press Home) to minimize to the machine card.
- **Floating Hover Sidebar:** Enable **Floating hover button** in Settings to get a collapsible edge tab over running guests with quick stats, APK copy/install, and shared file actions.
- **Map joystick:** Turn on **Map joystick** in **Machine card › Spoof** (then **Apply to machine**) or in the sidebar's **Location** tab. Hold the stick to walk the pin, tap the speed (Walk, Run, Bike, Drive) to change it, and drag the bar on top to move the joystick. It needs the *Display over other apps* permission.
- **Transfer & Shared Storage:** Open **Machine card › Transfer** to copy installed host apps (including split APKs) or install any `.apk`, or exchange files via phone `/sdcard/VOS` ↔ guest `/sdcard/Host`.
- **Spoof & Hardware:** Open **Machine card › Spoof** to configure region (carrier, MCC/MNC, timezone, locale), device model (`ro.product.*`), and GPS coordinates via the interactive OpenStreetMap picker, or configure SIM / Camera / Wi-Fi / GNSS / Sensors modes.
- **Guest Root (`su`):** Toggle **Root** on the machine card and restart the machine to enable `/system/xbin/su` inside the container only.

---

## 🏗 How VOS was built (Architecture & Build Guide)

VOS is a multi-layer system combining a **Jetpack Compose Android host app**, a **freestanding C/Assembly seccomp container runtime (`tawcroot`)**, a **C++/Rust Vulkan-over-virtgpu graphics stack (`gfxstream` + `Mesa` + `kumquat`)**, and **custom NDK Android guest HAL daemons** compiled against the Android NDK and packaged into the APK and `.vrom` images.

### System Architecture

```text
┌─────────────────────────────────────────────────────────────────────────────┐
│ VOS Android App (io.greycode.vos · Kotlin + Jetpack Compose · minSdk 29)    │
│  ├─ UI & State        : Home / Wizard / Detail / Run / Apps / Spoof / Transfer │
│  ├─ HoverService      : Collapsible edge overlay sidebar over running VMs   │
│  ├─ Host Stubs        : StubApkBuilder + HostStubManager -> App Drawer APKs │
│  ├─ VosAdb / HostAdb  : libadb-android + Conscrypt (Wireless debugging)     │
│  └─ VmService (:vm1…) : Isolated foreground service process per VM          │
│       ├─ ModernEngine : Lifecycle, .vrom unpack, snapshots, vos.* overlay   │
│       ├─ HwBridgeServer (abstract AF_UNIX socket \0vos-hw-<vmId>)           │
│       │    └─ SimBridge · GuestCamera · WifiBridge · GnssBridge · Sensors   │
│       └─ libvine_runtime.so (JNI display SurfaceView + input bridge)        │
├─────────────────────────────────────────────────────────────────────────────┤
│ Native Host Engine & GPU Stack (app/src/main/jniLibs/arm64-v8a/)            │
│  ├─ libvine_helper.so  : Rootless orchestrator + VOS overlay & shim loader  │
│  ├─ libtawcroot.so     : Freestanding seccomp systrap chroot + netemu       │
│  ├─ libbinderd.so      : Userspace binder/hwbinder/vndbinder daemon         │
│  ├─ libvine_wl.so      : Wayland compositor -> vinefb (futex + inotify)     │
│  ├─ libvine_pulse.so   : PulseAudio server -> AAudio                        │
│  ├─ libvine_kumquat.so : Rust rutabaga_gfx virtgpu/gralloc server           │
│  ├─ libgfxstream_backend.so : Host Vulkan decoder (ASG shared-futex ring)   │
│  └─ libvine_vk_shim.so : Vulkan AHB-import & vkQueueSubmit2 Adreno shim     │
├─────────────────────────────────────────────────────────────────────────────┤
│ Guest Container (LineageOS 20 · Android 13 · arm64_only)                    │
│  ├─ init / SurfaceFlinger (GLES RenderEngine) / zygote64 / system_server    │
│  ├─ libvine_vk_gfxstream.so : Mesa gfxstream Vulkan ICD inside guest        │
│  ├─ libnbsu.so              : Guest-only set-uid su & nb-runas              │
│  ├─ LSPosed (optional)      : libvos_riru.so (Dobby) + libvos_lspd.so +     │
│  │                            libvos_daemon.so + daemon.apk / manager.apk   │
│  └─ VOS Guest Overlay (app/src/main/assets/guest/common/)                   │
│       ├─ vos-hwd · vos-rild · vos-gnss · vos-sensors · vos-camera · vos-supplicant
│       ├─ vos-clip.jar (guest clipboard daemon)                              │
│       ├─ VosBridge.apk (guest notification listener + app list/icon/launch) │
│       └─ VosFrameworkOverlay.apk (static RRO for telephony/SIM flags)       │
└─────────────────────────────────────────────────────────────────────────────┘
```

### How Each Layer Is Built

#### 1. Rootless Runtime (`libtawcroot.so`) — `scripts/build_tawcroot.sh`
- Built from `third_party/wayondroid/tawcroot/` as a **freestanding static executable with no libc and no `PT_INTERP`** (`-ffreestanding -static -nostdlib -nostartfiles -Wl,--image-base=0x2000000000`), compiled with NDK Clang (`aarch64-linux-android29`).
- Before compiling, `scripts/patch_tawcroot.py` applies VOS's patches:
  1. **HyperOS `/proc/self/fd` dead-FD filter (`syscalls_fd.c`)**: filters out unreachable fd entries (such as HyperOS 3's phantom fd 4) that otherwise cause guest Zygote to abort with `Unable to stat 4`.
  2. **Binder fastpath & direct syscall bypasses (`binder.c`, `fastpath.c`)**: lowers `FP_MIN_TRAPS` from 64 to 8 and enables fast-path handling for `ioctl`, `sendto`, and `sendmsg`, plus `tawcroot_binder_ioctl_fast` avoiding redundant `ucontext_t` mask copies.
- `netemu` (`tawcroot/src/netemu.c`) provides virtual `lo`, `eth0`, and `wlan0` interfaces and reads live host Wi-Fi state synced by `WifiBridge`.

#### 2. Rootless Helper, Display, Audio & Shims — `scripts/build_helper.sh`
- Applies `scripts/patch_helper.py` to `third_party/wayondroid/app/src/main/cpp/rootless/`:
  - **`rootless_prep.cpp`**: runs `nb_apply_overlay()` on every boot to process `vos.remove` (strip bloat / disable `su` / clean legacy paths), inject `vos.prop` into `/system/product/etc/build.prop`, copy `vos.files/` with exact permissions (including `04755` for `su`), and generate `vos-shared.rc` to bind `/sdcard/VOS` into `/sdcard/Host`.
  - **`rootless_instance.cpp`**: mounts `vos.shared` into `/vos_host` and sets `ANDROID_EMU_VK_LOADER_PATH` to `libvine_vk_shim.so` when launching `libvine_kumquat.so`.
- Builds CMake targets `vine_helper`, `vine_gralloc`, `vine_pulse`, `vine_runtime`, `vine_wl`, `vine_hal_service`, `vine_vold_shim`, and the shims for other Android versions: `vine_apexd_shim` and `vine_hwc_shim` (16, 17), `vine_vold_q_shim` (10) (`RelWithDebInfo`, `c++_static`, Android API 26) with VOS's low-latency display upgrades:
  - **Shared-futex framebuffer sync**: `VineFbWriter` (`vinefb_writer.h`) wakes `VineFbReader::wait_for_frame()` (`vinefb_reader.cpp`) via `SYS_futex` instead of fixed polling loops.
  - **Inotify buffer release & CPU pinning**: `vine_wl` uses an `inotify` fd (`VineFbSink`) to release GPU buffers as soon as the host advances and pins itself + `vine_kumquat` to big/performance CPU cores at priority `-10`.
- Compiles three C binaries/libraries:
  - **`libnbsu.so` (`scripts/nbsu.c`)**: guest-side `su` / `nb-runas` binary.
  - **`libvine_vk_shim.so` (`scripts/vk_ahb_shim.c`)**: intercepts `libvulkan.so` for `libvine_kumquat.so`. On Adreno drivers (such as Adreno 740 on ColorOS 17 and Adreno 630) where `vkAllocateMemory` with `VK_EXTERNAL_MEMORY_HANDLE_TYPE_ANDROID_HARDWARE_BUFFER_BIT_ANDROID` fails or crashes for formats like `VK_FORMAT_R8_UNORM` / `BGRA_8888`, it allocates via `AHardwareBuffer_allocate()` and imports via `VkImportAndroidHardwareBufferInfoANDROID` (or strips export flags for non-AHB formats), and translates `vkQueueSubmit2` / `KHR` calls to `vkQueueSubmit` when absent.
  - **`libnb_vk.so` (`scripts/nb_vk.c`, from NestBox)**: loaded by the shim in place of `libvulkan.so`; supplies the Vulkan 1.2/1.3 functions that Vulkan 1.1 drivers (many MediaTek phones, older Snapdragons) lack.

#### 3. Vulkan GPU Stack (`gfxstream` + `Mesa` + `rutabaga_gfx`) — `third_party/wayondroid/scripts/gpu/build-gpu.sh`
- Prebuilt `.so` libraries are checked into `app/src/main/jniLibs/arm64-v8a/` so normal app builds work out of the box, and can be rebuilt from `third_party/wayondroid/deps/` (pinned commits in `deps/deps.list`):
  - **`libgfxstream_backend.so`**: Google `gfxstream` compiled via Meson + NDK Clang (API 28) with patches `01`–`06` (including VOS's `04-asg-futex-and-ring-tuning.patch` & `05-asg-futex-fastpath.patch` for 2 MB ASG write buffers and cross-process shared futex wakeups).
  - **`libvine_vk_gfxstream.so`**: Mesa `vulkan.gfxstream.so` ICD + Cargo static `virtgpu_kumquat_ffi` compiled for `aarch64-linux-android33` with patches `01`–`09` (including `06-asg-futex-backoff.patch`, `07-reduce-sync-vk-rpc.patch` to cache `vkGet*MemoryRequirements2` and poll sync fds non-blockingly, and `08-disable-noop-mesa-trace-scope.patch`).
  - **`libvine_kumquat.so`**: Rust `rutabaga_gfx` Kumquat server built with Cargo (`--cfg gfxstream_unstable`, `-Wl,-z,max-page-size=16384`, patches `01`–`08`), pinned to performance cores at nice `-10`.

#### 4. Guest Hardware HAL Daemons, Clipboard & RRO — `custom-rom/build_hals.sh`
- Compiles **6 standalone `aarch64-linux-android33` C++17 NDK daemons** (with `16 KB` page-size alignment `-Wl,-z,max-page-size=16384`) speaking the 20-byte `NBHW` binary protocol (`custom-rom/protocol/vos_hw_proto.h`) over abstract Unix socket `\0vos-hw-<vmId>`:
  - `vos-hwd` (`nb_hw_agent.cpp`) — properties & system bridge
  - `vos-rild` (`ril/vos_rild_legacy.cpp`) — telephony / SIM RIL bridge
  - `vos-gnss` (`gnss/vos_gnss_ndk.cpp`) — `IGnss` binder NDK HAL (non-mock fixes + NMEA)
  - `vos-sensors` (`sensors/vos_sensors_ndk.cpp`) — `ISensors` binder NDK HAL
  - `vos-camera` (`camera/vos_camera.cpp`, NestBox's driver; built by `build_camera.sh` into `/system/bin`) — `ICameraProvider` binder NDK HAL
  - `vos-supplicant` (`wifi/vos_supplicant_ndk.cpp`) — Wi-Fi / supplicant bridge
- Compiles **`vos-clip.jar`** (`custom-rom/hals/clip/VosClip.java`) with `javac --release 11` + `d8 --min-api 33` for guest clipboard synchronization.
- Builds **`VosBridge.apk`** (`custom-rom/hals/bridge/`) with `javac --release 11` + `d8 --min-api 29` + `aapt2` + `zipalign` + `apksigner` for guest notification forwarding (`NB_OP_SYS_NOTIF`) and guest app list/icon/launch RPCs (`NB_OP_SYS_APPS`).
- Builds **`VosFrameworkOverlay.apk`** (`custom-rom/overlay/rro/`) with `aapt2` + `zipalign` + `apksigner` (enabling `config_num_physical_slots=1`, `config_voice_capable=true`, `config_sms_capable=true`).
- Stages all outputs plus VINTF manifests, init `.rc` files, `apns-conf.xml`, and `media_profiles.xml` into `app/src/main/assets/guest/common/`.

#### 5. LSPosed (Non-Ptrace Riru Bridge) & Host Stub APKs — `scripts/build_lsposed.sh` & `:stub`
- **`scripts/build_lsposed.sh` + `scripts/vos_riru_loader.cpp`**: clones and patches `LSPosed` (`v1.9.2`) + `libxposed` (`api` & `service`), builds the Riru loader `libvos_riru.so` using **Dobby** (`LD_PRELOAD` in Zygote without requiring `ptrace` inside `tawcroot`), and stages `libvos_lspd.so`, `libvos_daemon.so`, `daemon.apk`, `manager.apk`, and `lspd.dex` into `jniLibs/` and `assets/guest/lsposed/`. Prebuilt artifacts are already checked into the repo; pass `--local` if rebuilding offline from cached `third_party/lsposed`.
- **Host App-Drawer Stub APKs (`:stub` + `StubApkBuilder.kt`)**: Gradle builds `:stub` into `stub_template.apk`; at runtime VOS patches the binary AXML (`package` and `android:label`), embeds the guest app's icon, and signs an APK Signature Scheme v2 mini stub (`StubSigner`) for direct installation to the host phone's App Drawer via `HostAdb` or `PackageInstaller`.

#### 6. Custom `.vrom` Packaging & Full LineageOS 20 ROM — `custom-rom/`
- **Fast offline `.vrom` repack (`custom-rom/repack_vrom.py`)**: injects the VOS guest HALs, `vos-clip.jar`, RRO overlay, and config into an existing `.vrom` or Waydroid OTA image using `e2fsck`, `resize2fs`, and `debugfs` (no full AOSP checkout needed). See [docs/CUSTOM_ROM.md](docs/CUSTOM_ROM.md).
- **Full LineageOS 20 ROM build (`custom-rom/lineage20/build_rom.sh`)**: builds `lineage_vos_arm64-userdebug` (`core_64_bit_only.mk`) from LineageOS 20 + Waydroid device/vendor/hardware trees (`local_manifests/vos.xml`) on a 32 GB RAM / 300+ GB disk Linux host.

---

### Build from Source (Step-by-Step)

#### Requirements
- **JDK 17**
- **Android SDK** (`platforms;android-35`, `platforms;android-33`, `build-tools;35.0.0`)
- **Android NDK `28.2.13676358`** (r28c) & **CMake `3.22.1`**
- **Python 3** and **Bash** (Git Bash on Windows)
- *(Optional, only if rebuilding the GPU stack)* `meson`, `ninja`, `pkg-config`, and Rust `cargo` with `aarch64-linux-android` target; *(optional, for `.vrom` repacking)* `e2fsprogs` (`e2fsck`, `resize2fs`, `debugfs`)

#### Commands

```sh
git clone https://github.com/GreyCodeNetwork/VOS.git vos
cd vos
export ANDROID_HOME=/path/to/Android/Sdk
echo "sdk.dir=$ANDROID_HOME" > local.properties

# 1. Build guest HAL daemons (6 NDK binaries), vos-clip.jar, and VosFrameworkOverlay.apk
bash custom-rom/build_hals.sh "$ANDROID_HOME"

# 2. (Optional) Re-fetch base Wayondroid prebuilt libraries into app/src/main/jniLibs/arm64-v8a/
python3 scripts/fetch_engines.py

# 3. Rebuild libtawcroot.so, libvine_helper.so, libvine_runtime.so, libvine_wl.so,
#    libvine_pulse.so, libvine_gralloc.so, libnbsu.so, and libvine_vk_shim.so
bash scripts/build_tawcroot.sh third_party/wayondroid "$ANDROID_HOME/ndk/28.2.13676358"
bash scripts/build_helper.sh third_party/wayondroid "$ANDROID_HOME"

# 4. (Optional) Rebuild gfxstream + Mesa gfxstream-vk + kumquat GPU stack from source
# ANDROID_HOME="$ANDROID_HOME" bash third_party/wayondroid/scripts/gpu/build-gpu.sh

# 5. (Optional) Rebuild LSPosed + Riru Zygote bridge (already staged in jniLibs/ and assets/guest/lsposed/)
# bash scripts/build_lsposed.sh "$ANDROID_HOME"

# 6. Run unit tests and build the debug APK (also builds :stub template APK)
./gradlew :app:testDebugUnitTest :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

On Windows, write `sdk.dir=C\:/Users/you/AppData/Local/Android/Sdk` and run the shell scripts in Git Bash.

#### CI Workflows (`.github/workflows/`)

None of these runs on a push. Start one from **Actions** › the workflow › **Run workflow**.

- [`build-rom-and-apk.yml`](.github/workflows/build-rom-and-apk.yml) — builds guest HALs, `libtawcroot.so`, `libvine_helper.so` + shims, runs the engine on arm64 Linux (`scripts/test_engine.sh`) and `tawcroot` network, binder and socket host tests, builds `app-debug.apk` & runs Gradle unit tests, and optionally repacks & publishes `VOS-Custom-a13gapps.vrom`.
- **Signing key:** published APKs are signed with one fixed key, so updates install over each other and keep the machines. The workflow reads it from the repository secrets `VOS_KEYSTORE_BASE64` and `VOS_KEYSTORE_PASSWORD`; for a local build, set `VOS_KEYSTORE_FILE` and `VOS_KEYSTORE_PASSWORD`. Never commit the key. Certificate SHA-256: `822ECD53210AC79EE7CD05A36D833E0364D43A2B38CC1904BF1940688A8EFAD6`.
- **Publishing only the APK:** run `build-rom-and-apk.yml` with `apk_release_tag` set. Without the secrets the release stays a draft.
- [`build-rom.yml`](.github/workflows/build-rom.yml) — standalone `.vrom` repacker from Wayondroid, Waydroid's 64-bit images without Google apps, or official Waydroid OTA (`GAPPS`/`VANILLA`/`FOSS`).
- [`build-lineage20-rom.yml`](.github/workflows/build-lineage20-rom.yml) — full LineageOS 20 (`lineage_vos_arm64-userdebug`) build on a self-hosted/large runner.

## ❓ FAQ and troubleshooting

<details>
<summary><b>A machine fails to start</b></summary>

VOS saves diagnostics to `/sdcard/VOS/logs/<machine>-<time>/` (or `Android/data/io.greycode.vos/files/logs` without storage permission) containing guest logcat, crash reports, kernel logs, and engine logs (`vine_kumquat.log`, etc.). Open an issue and attach the folder.
</details>

<details>
<summary><b>The machine was closed in the background</b></summary>

Complete every item in **ColorOS setup** or **Xiaomi setup**, especially Auto-launch/Autostart, unrestricted background battery, Lock in Recents, and lifting the **Background process limit** via Wireless debugging. Killed machines display a **Resume** banner on the home screen.
</details>

<details>
<summary><b>Memory usage or performance</b></summary>

Use **Balanced** (or **Performance** on high-RAM phones like OnePlus 12R 16 GB) with **720×1600**, keep **GPU acceleration** enabled, and toggle **Low memory mode** in Settings › Engine for 6–8 GB devices. The first Android 13 boot compiles ART/dex profiles and takes several minutes; subsequent boots are much faster.
</details>

<details>
<summary><b>Banking apps or Play Integrity / anti-cheat apps</b></summary>

Apps that enforce Play Integrity hardware attestation or detect userspace container environments will not run in a rootless VM.
</details>

## 🗺 Roadmap

- [x] Machines, setup wizard, OEM-aware setup (ColorOS & HyperOS), kill detection, and notifications
- [x] Android 13 engine (`LineageOS 20`), Vulkan `gfxstream` GPU, Adreno AHB shim, and futex display/ring tuning
- [x] Full-screen VMOS-style view + collapsible Floating Hover Sidebar
- [x] Guest-only root (`su`), APK/split-APK & live shared-folder transfer, guest ADB
- [x] 6 custom guest HAL daemons (SIM/RIL, Camera, Wi-Fi, GNSS, Sensors, System) + bidirectional clipboard sync (`vos-clip.jar`)
- [x] Region, device identity, and OpenStreetMap location spoofing + thermal guard
- [x] LSPosed (Riru via `LD_PRELOAD` + Dobby) inside the guest container
- [x] Guest notifications forwarding, app drawer launcher & host App-Drawer stub APKs
- [x] Container filesystem snapshots (capture, restore, delete)
- [x] Location joystick overlay
- [ ] `.nbx` export/import backup archives, repair, and factory reset
- [ ] Custom Android 12 (`LineageOS 19.1`) container ROM — see [docs/ANDROID12.md](docs/ANDROID12.md)

## 🙏 Credits and acknowledgments

VOS would not exist without the open-source projects and authors it builds upon. Huge thanks to all of them:

| Author / Project | Role in VOS | License | Link |
|---|---|---|---|
| **rifatrajbd** — **NestBox** | The Android app VOS began as (forked at 0.8.0), and later engine fixes: MediaTek start-up, binder waits and file handling, buffer layouts, non-blocking guest commands, the camera driver, Android 10, 16 and 17 support, graphics fixes, the list of systems | GPL-3.0 | [github.com/rifatrajbd/NestBox](https://github.com/rifatrajbd/NestBox-An-Android-Emulator-Support-Lineage-OS) |
| **yoro1836** — **Wayondroid** | Rootless Android-on-Android engine (`libvine_helper`, `vine_wl`, `vine_pulse`, `vine_runtime`, `vine_gralloc`, `vine_lmkd`, `vine_mediascan`, `vine_vold_shim`, `.vrom` format, GPU build scripts) | GPL-3.0 | [github.com/yoro1836/wayondroid](https://github.com/yoro1836/wayondroid) |
| **Sophie Winter (`yoro1836`)** — **TAWC / tawcroot** | Freestanding seccomp systrap rootless chroot runtime (`libtawcroot.so`), `netemu`, and userspace `binderd` | MIT | [github.com/yoro1836/tawc](https://github.com/yoro1836/tawc) |
| **Waydroid Contributors** | Container-ready Android patches, `hwcomposer`, and `lineage-20.0` device/vendor/hardware trees | GPL-3.0 | [github.com/waydroid/waydroid](https://github.com/waydroid/waydroid) · [waydro.id](https://waydro.id) |
| **LineageOS Team** | LineageOS 20 (Android 13) guest system base | Apache-2.0 / GPL | [lineageos.org](https://lineageos.org) · [github.com/LineageOS](https://github.com/LineageOS) |
| **WayDroid-ATV**, **webOS-ports** and **Waydroid** | The Android 16, 17, and 10 and 13 system images that VOS downloads from them | Apache-2.0 / GPL | [WayDroid-ATV](https://github.com/WayDroid-ATV/waydroid-builds) · [webOS-ports](https://github.com/webOS-ports/waydroid-images) · [waydro.id](https://waydro.id) |
| **Google gfxstream Authors** | Host Vulkan command decoder (`libgfxstream_backend.so`) & ASG ring transport | Apache-2.0 | [github.com/google/gfxstream](https://github.com/google/gfxstream) |
| **Mesa 3D & gfxstream-vk Authors** | Guest `vulkan.gfxstream.so` ICD driver & `virtgpu_kumquat_ffi` | MIT | [gitlab.freedesktop.org/mesa/mesa](https://gitlab.freedesktop.org/mesa/mesa) |
| **crosvm / magma-gpu Authors (`rutabaga_gfx`)** | Kumquat virtgpu/gralloc server (`libvine_kumquat.so`) | BSD-3-Clause / Apache-2.0 | [github.com/magma-gpu/rutabaga_gfx](https://github.com/magma-gpu/rutabaga_gfx) |
| **sphi (`cleat`)** | Test orchestrator for the `tawcroot` test suite | Open Source | [codeberg.org/sphi/cleat](https://codeberg.org/sphi/cleat) |
| **Anbox & redroid Authors** | Foundational Android-in-a-container architecture | GPL-3.0 / Apache-2.0 | [github.com/anbox/anbox](https://github.com/anbox/anbox) · [github.com/remote-android/redroid-doc](https://github.com/remote-android/redroid-doc) |
| **Muntashir Akon (`MuntashirAkon`)** | `libadb-android` & `sun-security-android` for on-device Wireless debugging ADB pairing & guest/host ADB | GPL-3.0 / Apache-2.0 | [github.com/MuntashirAkon/libadb-android](https://github.com/MuntashirAkon/libadb-android) |
| **LSPosed & libxposed Developers** | Xposed framework (`LSPosed` v1.9.2, `libxposed/api`, `libxposed/service`) running inside the guest | GPL-3.0 / Apache-2.0 | [github.com/LSPosed/LSPosed](https://github.com/LSPosed/LSPosed) · [github.com/libxposed](https://github.com/libxposed) |
| **RikkaApps (`Riru`) & jmpews (`Dobby`)** | Riru module ABI and Dobby inline hooking library powering VOS's non-ptrace `libvos_riru.so` Zygote loader | MIT / Apache-2.0 | [github.com/RikkaApps/Riru](https://github.com/RikkaApps/Riru) · [github.com/jmpews/Dobby](https://github.com/jmpews/Dobby) |
| **Google Conscrypt Authors** | TLS security provider used during Wireless debugging ADB pairing | Apache-2.0 | [github.com/google/conscrypt](https://github.com/google/conscrypt) |
| **OpenStreetMap & Nominatim Contributors / Esri** | Map tiles and geocoding search in the location picker | ODbL / Attribution | [openstreetmap.org](https://www.openstreetmap.org) |
| **Jetpack Compose, Roboto Flex & JetBrains Mono** | Material 3 UI toolkit and typography | Apache-2.0 / SIL OFL | [developer.android.com/jetpack/compose](https://developer.android.com/jetpack/compose) |

VOS is licensed under the **[GNU GPL v3.0](LICENSE)** in accordance with Wayondroid and `libadb-android`.

> [!CAUTION]
> VOS is an independent project and is not affiliated with OnePlus, OPPO, Xiaomi, VMOS, Waydroid, LineageOS, or Google.
> Spoofing features may violate the terms of service of certain games and apps; use them responsibly.
