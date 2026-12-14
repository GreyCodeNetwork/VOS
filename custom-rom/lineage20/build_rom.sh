#!/bin/bash
# Builds NestBox Custom ROM (LineageOS 20 / Android 13, 64-bit only) and packs a .vrom
# Run on a Linux/WSL2 build host with >= 300 GB free disk and 32 GB RAM.
#
# Usage: bash build_rom.sh <lineage-20-src-dir> <output.vrom>
set -euo pipefail

LOS_DIR="${1:?Usage: $0 <lineage-20-src-dir> <output.vrom>}"
OUT_VROM="${2:-NestBox-Lineage20-Custom.vrom}"
HERE="$(cd "$(dirname "$0")" && pwd)"
NESTBOX_ROOT="$(cd "$HERE/../.." && pwd)"

mkdir -p "$LOS_DIR/.repo/local_manifests"
cp "$HERE/local_manifests/nestbox.xml" "$LOS_DIR/.repo/local_manifests/nestbox.xml"

mkdir -p "$LOS_DIR/device/nestbox"
rm -rf "$LOS_DIR/device/nestbox/emulator"
cp -r "$HERE/device/nestbox/emulator" "$LOS_DIR/device/nestbox/emulator"
cp -r "$NESTBOX_ROOT/custom-rom/hals" "$LOS_DIR/device/nestbox/emulator/hals"
cp -r "$NESTBOX_ROOT/custom-rom/protocol" "$LOS_DIR/device/nestbox/emulator/protocol"
cp "$NESTBOX_ROOT/custom-rom/overlay/vendor/etc/vintf/manifest/nestbox-hals.xml" \
   "$LOS_DIR/device/nestbox/emulator/manifest_nestbox.xml"

cd "$LOS_DIR"
repo sync -c -j"$(nproc)" --no-tags --no-clone-bundle

# Apply Waydroid container patches if present
if [ -d vendor/waydroid/waydroid-patches ]; then
    bash vendor/waydroid/waydroid-patches/apply-patches.sh || true
fi

source build/envsetup.sh
lunch lineage_nestbox_arm64-userdebug
mka systemimage vendorimage -j"$(nproc)"

STAGE_IMG="$OUT/nestbox_vrom_stage"
mkdir -p "$STAGE_IMG"
cp "$OUT/system.img" "$STAGE_IMG/system.img"
cp "$OUT/vendor.img" "$STAGE_IMG/vendor.img"

python3 "$NESTBOX_ROOT/third_party/wayondroid/rom/package_vrom.py" \
    "$STAGE_IMG" "$OUT_VROM" \
    --kind waydroid \
    --name "NestBox Custom ROM (Android 13)" \
    --android-version 13 \
    --api-level 33 \
    --abis arm64-v8a \
    --description "LineageOS 20 64-bit custom ROM with NestBox SIM, Camera, Wi-Fi, GNSS and Sensors HALs" \
    --deflate

echo "Packed custom ROM -> $OUT_VROM"
