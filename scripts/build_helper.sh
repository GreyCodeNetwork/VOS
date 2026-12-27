#!/bin/bash
# Builds Wayondroid's rootless helper (GPL-3.0) for arm64 with VOS's patch and stages it as
# app/src/main/jniLibs/arm64-v8a/libvine_helper.so. Same CMake settings as Wayondroid's debug build.
#
# Usage: scripts/build_helper.sh <wayondroid-a45f80b-source> <android-sdk-dir>
#   needs the SDK's cmake;3.22.1 and ndk;28.2.13676358 packages
#   patch: scripts/patch_helper.py (Android 10 GSIs, overlay hooks, shared folder)
#   also builds scripts/nbsu.c (the guest su) as jniLibs/arm64-v8a/libnbsu.so
set -euo pipefail

SRC="$1/app/src/main/cpp"
SDK="$2"
HERE="$(cd "$(dirname "$0")" && pwd)"
NDK="$SDK/ndk/28.2.13676358"
OUT="$HERE/../build/helper"
JNI="$HERE/../app/src/main/jniLibs/arm64-v8a"
CMAKE="$SDK/cmake/3.22.1/bin/cmake"
[ -x "$CMAKE" ] || CMAKE="$SDK/cmake/3.22.1/bin/cmake.exe"
NINJA="$SDK/cmake/3.22.1/bin/ninja"
[ -x "$NINJA" ] || NINJA="$SDK/cmake/3.22.1/bin/ninja.exe"
BIN="$NDK/toolchains/llvm/prebuilt/windows-x86_64/bin"
[ -d "$BIN" ] || BIN="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
PY="$(command -v python3 || command -v python)"

# vine_hal_service and the *_shim ones run inside Android (hwc and apexd: 16 and 17, vold_q: 10).
LIBS=(vine_helper vine_gralloc vine_pulse vine_runtime vine_wl
  vine_hal_service vine_vold_shim vine_vold_q_shim vine_apexd_shim vine_hwc_shim)

"$PY" -I "$HERE/patch_helper.py" "$SRC/rootless"
"$CMAKE" -S "$SRC" -B "$OUT" -G Ninja -DCMAKE_MAKE_PROGRAM="$NINJA" \
  -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-26 -DANDROID_STL=c++_static \
  -DCMAKE_BUILD_TYPE=RelWithDebInfo "-DCMAKE_CXX_FLAGS=-std=c++17 -Wall -Wextra -Wpedantic" >/dev/null
"$CMAKE" --build "$OUT" --target "${LIBS[@]}"
for lib in "${LIBS[@]}"; do
  "$BIN/llvm-strip" -o "$JNI/lib$lib.so" "$OUT/lib$lib.so"
  echo "staged $(stat -c %s "$JNI/lib$lib.so") bytes at jniLibs/arm64-v8a/lib$lib.so"
done
"$BIN/clang" --target=aarch64-linux-android29 -O2 -fPIE -pie -Wall -o "$OUT/nbsu" "$HERE/nbsu.c"
"$BIN/llvm-strip" -o "$JNI/libnbsu.so" "$OUT/nbsu"
echo "staged $(stat -c %s "$JNI/libnbsu.so") bytes at jniLibs/arm64-v8a/libnbsu.so"
"$BIN/clang" --target=aarch64-linux-android29 -O2 -shared -fPIC -Wall -fvisibility=hidden -o "$OUT/libvine_vk_shim.so" "$HERE/vk_ahb_shim.c" -ldl -lnativewindow -lvulkan -Wl,-z,max-page-size=16384
"$BIN/llvm-strip" -o "$JNI/libvine_vk_shim.so" "$OUT/libvine_vk_shim.so"
echo "staged $(stat -c %s "$JNI/libvine_vk_shim.so") bytes at jniLibs/arm64-v8a/libvine_vk_shim.so"
"$BIN/clang" --target=aarch64-linux-android29 -O2 -shared -fPIC -Wall -fvisibility=hidden -o "$OUT/libnb_vk.so" "$HERE/nb_vk.c" -Wl,-soname,libnb_vk.so -Wl,--no-as-needed -lvulkan -Wl,-z,max-page-size=16384
"$BIN/llvm-strip" -o "$JNI/libnb_vk.so" "$OUT/libnb_vk.so"
echo "staged $(stat -c %s "$JNI/libnb_vk.so") bytes at jniLibs/arm64-v8a/libnb_vk.so"
