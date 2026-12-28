#!/bin/bash
# Builds VOS Custom ROM (LineageOS 24.0 / Android 17, API 37, arm64-only) and packs a .vrom.
# Run on a Linux build host with >= 450 GB free NVMe disk and 32-64 GB RAM.
#
# Usage: bash build_rom.sh <lineage-24.0-src-dir> <output.vrom>
set -euo pipefail

LOS_DIR="${1:?Usage: $0 <lineage-24.0-src-dir> <output.vrom>}"
OUT_VROM="${2:-VOS-Lineage24-Custom.vrom}"
HERE="$(cd "$(dirname "$0")" && pwd)"
VOS_ROOT="$(cd "$HERE/../.." && pwd)"
STAGE_COMMON="$VOS_ROOT/app/src/main/assets/guest/common"

# Ensure guest HALs/RROs/VosBridge are staged (set ANDROID_HOME to rebuild them first)
if [ ! -f "$STAGE_COMMON/vendor/bin/vos-rild-aidl" ]; then
    bash "$VOS_ROOT/custom-rom/build_hals.sh" "${ANDROID_HOME:?Set ANDROID_HOME to build guest HALs}"
fi

mkdir -p "$LOS_DIR/.repo/local_manifests"
cp "$HERE/local_manifests/vos.xml" "$LOS_DIR/.repo/local_manifests/vos.xml"

DEV_OUT="$LOS_DIR/device/vos/emulator"
rm -rf "$DEV_OUT"
mkdir -p "$DEV_OUT/prebuilt" "$DEV_OUT/vintf"
cp -r "$HERE/device/vos/emulator/." "$DEV_OUT/"

# Stage prebuilt HALs/overlays/bridge (using AIDL v4 RIL for Android 17)
cp "$STAGE_COMMON/system/product/overlay/VosFrameworkOverlay.apk" "$DEV_OUT/prebuilt/"
cp "$STAGE_COMMON/system/product/overlay/VosSettingsOverlay.apk" "$DEV_OUT/prebuilt/"
cp "$STAGE_COMMON/system/app/VosBridge/VosBridge.apk" "$DEV_OUT/prebuilt/"
cp "$STAGE_COMMON/system/framework/vos-clip.jar" "$DEV_OUT/prebuilt/"
cp "$STAGE_COMMON/system/bin/vos-camera" "$DEV_OUT/prebuilt/"
cp "$STAGE_COMMON/system/etc/init/vos-camera.rc" "$DEV_OUT/prebuilt/"
cp "$STAGE_COMMON/system/etc/apns-conf.xml" "$DEV_OUT/prebuilt/"
cp "$STAGE_COMMON/system/etc/media_profiles.xml" "$DEV_OUT/prebuilt/"
cp "$STAGE_COMMON/vendor/bin/vos-hwd" "$DEV_OUT/prebuilt/"
cp "$STAGE_COMMON/vendor/bin/vos-rild-aidl" "$DEV_OUT/prebuilt/"
cp "$STAGE_COMMON/vendor/bin/vos-gnss" "$DEV_OUT/prebuilt/"
cp "$STAGE_COMMON/vendor/bin/vos-sensors" "$DEV_OUT/prebuilt/"
cp "$STAGE_COMMON/vendor/bin/vos-supplicant" "$DEV_OUT/prebuilt/"
sed 's|/vendor/bin/vos-rild|/vendor/bin/vos-rild-aidl|g' \
    "$STAGE_COMMON/vendor/etc/init/init.vos-hals.rc" > "$DEV_OUT/prebuilt/init.vos-hals.rc"

cp "$STAGE_COMMON/vendor/etc/vintf/manifest/vos-ril-aidl.xml" "$DEV_OUT/vintf/"
cp "$STAGE_COMMON/vendor/etc/vintf/manifest/vos-gnss.xml" "$DEV_OUT/vintf/"
cp "$STAGE_COMMON/vendor/etc/vintf/manifest/vos-camera.xml" "$DEV_OUT/vintf/"
cp "$STAGE_COMMON/vendor/etc/vintf/manifest/vos-wifi.xml" "$DEV_OUT/vintf/"
cp "$STAGE_COMMON/vendor/etc/vintf/manifest/vos-sensors.xml" "$DEV_OUT/vintf/"

cd "$LOS_DIR"
repo sync -c -j"$(nproc)" --no-tags --no-clone-bundle

if [ -d vendor/waydroid/waydroid-patches ]; then
    bash vendor/waydroid/waydroid-patches/apply-patches.sh || true
fi

source build/envsetup.sh
lunch lineage_vos_arm64-userdebug
mka systemimage vendorimage -j"$(nproc)"

STAGE_IMG="$OUT/vos_vrom_stage"
mkdir -p "$STAGE_IMG"
cp "$OUT/system.img" "$STAGE_IMG/system.img"
cp "$OUT/vendor.img" "$STAGE_IMG/vendor.img"

python3 "$VOS_ROOT/third_party/wayondroid/rom/package_vrom.py" \
    "$STAGE_IMG" "$OUT_VROM" \
    --kind waydroid \
    --name "VOS Custom ROM (Android 17)" \
    --android-version 17 \
    --api-level 37 \
    --abis arm64-v8a \
    --description "LineageOS 24.0 arm64-only custom ROM with VOS AIDL v4 RIL, Camera, Wi-Fi, GNSS, Sensors, VosBridge, and Settings RRO" \
    --deflate

echo "Packed custom ROM -> $OUT_VROM"
