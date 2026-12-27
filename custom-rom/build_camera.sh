#!/bin/bash
# Builds vos-camera, the camera driver inside a machine (hals/camera/vos_camera.cpp), into out/vos-camera.
# From NestBox (scripts/build_guest_camera.sh). Android's camera interface files (Apache-2.0) are
# downloaded into out/aosp-camera once, from LineageOS's copy of Android 13.
#
# Usage: custom-rom/build_camera.sh <android-sdk-dir> [aarch64|x86_64]
set -euo pipefail
SDK="$1"
ARCH="${2:-aarch64}"
HERE="$(cd "$(dirname "$0")" && pwd)"
OUT="$HERE/out"; [ "$ARCH" = aarch64 ] || OUT="$OUT/$ARCH"
W="$HERE/out/aosp-camera"
NDK="$SDK/ndk/28.2.13676358/toolchains/llvm/prebuilt"
BIN="$NDK/windows-x86_64/bin"
[ -d "$BIN" ] || BIN="$NDK/linux-x86_64/bin"
HDR="$SDK/platforms/android-35/optional/libbinder_ndk_cpp"

if [ ! -f "$W/done" ]; then
  rm -rf "$W"; mkdir -p "$W"
  get() { # <repository> <directory> <paths...>
    git clone -q --depth 1 --filter=blob:none --sparse -b lineage-20.0 "https://github.com/LineageOS/$1" "$W/$2"
    git -C "$W/$2" sparse-checkout set "${@:3}"
  }
  get android_hardware_interfaces hardware camera graphics/common/aidl common
  get android_system_media media camera/include
  mkdir -p "$W/api" "$W/cpp" "$W/h"
  roots=(camera/common/aidl/aidl_api/android.hardware.camera.common/1
    camera/device/aidl/aidl_api/android.hardware.camera.device/1
    camera/metadata/aidl/aidl_api/android.hardware.camera.metadata/1
    camera/provider/aidl/aidl_api/android.hardware.camera.provider/1
    common/aidl/aidl_api/android.hardware.common/2
    common/fmq/aidl/aidl_api/android.hardware.common.fmq/1
    graphics/common/aidl/aidl_api/android.hardware.graphics.common/3)
  for r in "${roots[@]}"; do cp -r "$W/hardware/$r/android" "$W/api/"; done
  cd "$W/api"
  aidl="$SDK/build-tools/35.0.0/aidl"
  for r in "${roots[@]}"; do
    mapfile -t files < <(cd "$W/hardware/$r" && find ./android -name "*.aidl")
    # aidl.exe only knows its own import folder by backslashes
    [ -f "$aidl.exe" ] && files=("${files[@]//\//\\}")
    MSYS2_ARG_CONV_EXCL='*' "$aidl" --lang=ndk --structured --stability vintf --min_sdk_version 33 \
      --version "${r##*/}" --hash "$(tail -1 "$W/hardware/$r/.hash")" -I. -o ../cpp -h ../h "${files[@]}"
  done
  touch "$W/done"
fi

cd "$W"
CXX=("$BIN/clang++" --target=$ARCH-linux-android33 -std=c++20 -O2 -fPIC -fvisibility=hidden -ffunction-sections
  -fno-rtti -Wall -Werror=return-type -I"$HERE/hals/camera/include" -Ih -Imedia/camera/include -I"$HDR")
mkdir -p "$ARCH/lib"
# Link-time stand-ins: the NDK's libbinder_ndk and libnativewindow lack a few functions every Android's
# have, and it has no libcamera_metadata. At run time the guest's own libraries are used.
SYS="$NDK/$(basename "$(dirname "$BIN")")/sysroot/usr/lib/$ARCH-linux-android/33"
stub() { # <library> <additional functions>
  { [ ! -f "$SYS/$1.so" ] || "$BIN/llvm-nm" -D --defined-only --format=just-symbols "$SYS/$1.so" | tr -d '\r' | sed 's/@.*//'; printf '%s\n' "${@:2}"; } |
    sort -u | sed 's/.*/void &(void) {}/' > "$ARCH/$1.c"
  "$BIN/clang" --target=$ARCH-linux-android33 -w -fno-builtin -shared -nostdlib -Wl,-soname,"$1.so" -o "$ARCH/lib/$1.so" "$ARCH/$1.c"
}
stub libbinder_ndk AIBinder_markVintfStability AServiceManager_addService ABinderProcess_setThreadPoolMaxThreadCount \
  ABinderProcess_startThreadPool ABinderProcess_joinThreadPool
stub libnativewindow AHardwareBuffer_createFromHandle
stub libcamera_metadata allocate_camera_metadata free_camera_metadata add_camera_metadata_entry sort_camera_metadata \
  get_camera_metadata_size get_camera_metadata_entry_count get_camera_metadata_ro_entry validate_camera_metadata_structure
if [ ! -f $ARCH/api.a ]; then
  # eight files at a time
  find cpp -name "*.cpp" | while read -r f; do echo "$f"; done > $ARCH/list
  n=0
  while read -r f; do
    "${CXX[@]}" -w -c "$f" -o "$ARCH/$(echo "${f#cpp/}" | tr / _).o" &
    n=$((n + 1)); [ $((n % 8)) = 0 ] && wait
  done < $ARCH/list
  wait
  "$BIN/llvm-ar" rcs $ARCH/api.a $ARCH/*.o
fi
"${CXX[@]}" -fno-exceptions -c "$HERE/hals/camera/vos_camera.cpp" -o $ARCH/camera.obj
mkdir -p "$OUT"
"$BIN/clang++" --target=$ARCH-linux-android33 -static-libstdc++ -pie -Wl,--gc-sections -Wl,-z,max-page-size=16384 \
  -o $ARCH/vos-camera $ARCH/camera.obj $ARCH/api.a \
  $ARCH/lib/libbinder_ndk.so $ARCH/lib/libnativewindow.so $ARCH/lib/libcamera_metadata.so -llog
"$BIN/llvm-strip" -o "$OUT/vos-camera" $ARCH/vos-camera
