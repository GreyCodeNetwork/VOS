#!/bin/bash
# Builds NestBox's standalone NDK guest daemons (nestbox-hwd + nestbox-rild) and
# static RRO framework overlay APK, and stages everything into app/src/main/assets/guest/common/.
#
# Usage: bash custom-rom/build_hals.sh [android-sdk-dir]
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
SDK="${1:-/home/googa/Android/Sdk}"
NDK="$SDK/ndk/28.2.13676358"
BIN="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
[ -d "$BIN" ] || BIN="$NDK/toolchains/llvm/prebuilt/windows-x86_64/bin"
BT="$SDK/build-tools/35.0.0"
ANDROID_JAR="$SDK/platforms/android-33/android.jar"
[ -f "$ANDROID_JAR" ] || ANDROID_JAR="$SDK/platforms/android-35/android.jar"

OUT="$HERE/out"
mkdir -p "$OUT"

CXX_FLAGS=(-std=c++17 -O2 -Wall -Wextra -fPIE -pie -static-libstdc++ -I"$HERE/protocol" -I"$HERE/hals/common" -Wl,-z,max-page-size=16384)

"$BIN/aarch64-linux-android33-clang++" "${CXX_FLAGS[@]}" \
    -o "$OUT/nestbox-hwd" \
    "$HERE/hals/nb_hw_agent.cpp" \
    "$HERE/hals/common/nb_hw_client.cpp"
"$BIN/llvm-strip" "$OUT/nestbox-hwd"

"$BIN/aarch64-linux-android33-clang++" "${CXX_FLAGS[@]}" \
    -o "$OUT/nestbox-rild" \
    "$HERE/hals/ril/nestbox_rild_legacy.cpp" \
    "$HERE/hals/common/nb_hw_client.cpp" \
    -ldl -pthread
"$BIN/llvm-strip" "$OUT/nestbox-rild"

# Build static RRO overlay APK (sets config_num_physical_slots=1, config_voice_capable=true, etc.)
RRO_OUT="$OUT/rro"
rm -rf "$RRO_OUT"
mkdir -p "$RRO_OUT"
"$BT/aapt2" compile --dir "$HERE/overlay/rro/res" -o "$RRO_OUT/res.zip"
"$BT/aapt2" link \
    -o "$RRO_OUT/unsigned.apk" \
    --manifest "$HERE/overlay/rro/AndroidManifest.xml" \
    -I "$ANDROID_JAR" \
    "$RRO_OUT/res.zip"
"$BT/zipalign" -f 4 "$RRO_OUT/unsigned.apk" "$RRO_OUT/aligned.apk"
KS="$ROOT/third_party/wayondroid/app/ci-debug.keystore"
if [ -f "$KS" ]; then
    "$BT/apksigner" sign --ks "$KS" --ks-pass pass:android --out "$OUT/NestboxFrameworkOverlay.apk" "$RRO_OUT/aligned.apk"
else
    cp "$RRO_OUT/aligned.apk" "$OUT/NestboxFrameworkOverlay.apk"
fi

STAGE="$ROOT/app/src/main/assets/guest/common"
mkdir -p "$STAGE/vendor/bin" "$STAGE/vendor/etc/init" "$STAGE/vendor/etc/vintf/manifest" \
         "$STAGE/vendor/etc/permissions" "$STAGE/system/product/overlay"
cp "$OUT/nestbox-hwd" "$STAGE/vendor/bin/nestbox-hwd"
cp "$OUT/nestbox-rild" "$STAGE/vendor/bin/nestbox-rild"
cp "$OUT/NestboxFrameworkOverlay.apk" "$STAGE/system/product/overlay/NestboxFrameworkOverlay.apk"
cp "$HERE/overlay/vendor/etc/init/init.nestbox-hals.rc" "$STAGE/vendor/etc/init/init.nestbox-hals.rc"
cp "$HERE/overlay/vendor/etc/vintf/manifest/nestbox-ril.xml" "$STAGE/vendor/etc/vintf/manifest/nestbox-ril.xml"
cp "$HERE/overlay/vendor/etc/permissions/android.hardware.telephony.gsm.xml" "$STAGE/vendor/etc/permissions/android.hardware.telephony.gsm.xml"
chmod 755 "$STAGE/vendor/bin/nestbox-hwd" "$STAGE/vendor/bin/nestbox-rild"
chmod 644 "$STAGE/system/product/overlay/NestboxFrameworkOverlay.apk" \
          "$STAGE/vendor/etc/init/init.nestbox-hals.rc" \
          "$STAGE/vendor/etc/vintf/manifest/nestbox-ril.xml" \
          "$STAGE/vendor/etc/permissions/android.hardware.telephony.gsm.xml"

echo "Built and staged nestbox-hwd + nestbox-rild + NestboxFrameworkOverlay.apk ($(stat -c %s "$STAGE/system/product/overlay/NestboxFrameworkOverlay.apk") bytes)"
