#!/bin/bash
# Complete offline-friendly build of VOS from this repository's own sources:
#   1. Guest HAL daemons, VosBridge.apk, vos-clip.jar, RRO overlays
#   2. libtawcroot.so & libbinderd.so (with VOS patches)
#   3. libvine_helper.so, libvine_runtime.so, libvine_wl.so, libvine_pulse.so,
#      libvine_gralloc.so, libvine_hal_service.so, libvine_lmkd.so,
#      libvine_mediascan.so, *_shim.so, libc++_shared.so, libnbsu.so,
#      libvine_vk_shim.so, libnb_vk.so
#   4. Unit tests & debug APK
#
# Usage: bash scripts/build_all.sh [android-sdk-dir]
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
SDK="${1:-${ANDROID_HOME:-$HOME/Android/Sdk}}"
NDK="$SDK/ndk/28.2.13676358"

echo "=== [1/4] Guest HAL daemons & overlays ==="
bash "$ROOT/custom-rom/build_hals.sh" "$SDK"

echo "=== [2/4] tawcroot & binderd ==="
bash "$ROOT/scripts/build_tawcroot.sh" "$ROOT/third_party/wayondroid" "$NDK"

echo "=== [3/4] Helper, runtime, audio, display, lmkd, mediascan & shims ==="
bash "$ROOT/scripts/build_helper.sh" "$ROOT/third_party/wayondroid" "$SDK"

echo "=== [4/4] Unit tests & debug APK ==="
cd "$ROOT"
./gradlew :app:testDebugUnitTest :app:assembleDebug
echo "=== DONE: app/build/outputs/apk/debug/app-debug.apk ==="
