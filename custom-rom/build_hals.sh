#!/bin/bash
# Builds VOS's standalone NDK guest daemons (vos-hwd + vos-rild) and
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

"$BIN/aarch64-linux-android29-clang++" "${CXX_FLAGS[@]}" \
    -o "$OUT/vos-hwd" \
    "$HERE/hals/nb_hw_agent.cpp" \
    "$HERE/hals/common/nb_hw_client.cpp"
"$BIN/llvm-strip" "$OUT/vos-hwd"

"$BIN/aarch64-linux-android29-clang++" "${CXX_FLAGS[@]}" \
    -o "$OUT/vos-rild" \
    "$HERE/hals/ril/vos_rild_legacy.cpp" \
    "$HERE/hals/common/nb_hw_client.cpp" \
    -ldl -pthread
"$BIN/llvm-strip" "$OUT/vos-rild"

"$BIN/aarch64-linux-android33-clang++" "${CXX_FLAGS[@]}" \
    -o "$OUT/vos-rild-aidl" \
    "$HERE/hals/ril/vos_rild_aidl.cpp" \
    "$HERE/hals/common/nb_hw_client.cpp" \
    -lbinder_ndk -ldl -llog -pthread
"$BIN/llvm-strip" "$OUT/vos-rild-aidl"

"$BIN/aarch64-linux-android33-clang++" "${CXX_FLAGS[@]}" \
    -o "$OUT/vos-gnss" \
    "$HERE/hals/gnss/vos_gnss_ndk.cpp" \
    "$HERE/hals/common/nb_hw_client.cpp" \
    -lbinder_ndk -ldl -llog -pthread
"$BIN/llvm-strip" "$OUT/vos-gnss"

"$BIN/aarch64-linux-android33-clang++" "${CXX_FLAGS[@]}" \
    -o "$OUT/vos-fingerprint" \
    "$HERE/hals/fingerprint/vos_fingerprint_ndk.cpp" \
    "$HERE/hals/common/nb_hw_client.cpp" \
    -lbinder_ndk -ldl -llog -pthread
"$BIN/llvm-strip" "$OUT/vos-fingerprint"

"$BIN/aarch64-linux-android33-clang++" "${CXX_FLAGS[@]}" \
    -o "$OUT/vos-sensors" \
    "$HERE/hals/sensors/vos_sensors_ndk.cpp" \
    "$HERE/hals/common/nb_hw_client.cpp" \
    -lbinder_ndk -ldl -llog -pthread
"$BIN/llvm-strip" "$OUT/vos-sensors"

bash "$HERE/build_camera.sh" "$SDK"

"$BIN/aarch64-linux-android33-clang++" "${CXX_FLAGS[@]}" \
    -o "$OUT/vos-supplicant" \
    "$HERE/hals/wifi/vos_supplicant_ndk.cpp" \
    "$HERE/hals/common/nb_hw_client.cpp" \
    -lbinder_ndk -ldl -llog -pthread
"$BIN/llvm-strip" "$OUT/vos-supplicant"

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
    "$BT/apksigner" sign --ks "$KS" --ks-pass pass:android --out "$OUT/VosFrameworkOverlay.apk" "$RRO_OUT/aligned.apk"
else
    cp "$RRO_OUT/aligned.apk" "$OUT/VosFrameworkOverlay.apk"
fi

# Build static Settings RRO overlay APK (sets config_show_sim_info=true on Wi-Fi-tablet ROMs like A17 tangorpro)
RRO_SET_OUT="$OUT/rro-settings"
rm -rf "$RRO_SET_OUT"
mkdir -p "$RRO_SET_OUT"
"$BT/aapt2" compile --dir "$HERE/overlay/rro-settings/res" -o "$RRO_SET_OUT/res.zip"
"$BT/aapt2" link \
    -o "$RRO_SET_OUT/unsigned.apk" \
    --manifest "$HERE/overlay/rro-settings/AndroidManifest.xml" \
    -I "$ANDROID_JAR" \
    "$RRO_SET_OUT/res.zip"
"$BT/zipalign" -f 4 "$RRO_SET_OUT/unsigned.apk" "$RRO_SET_OUT/aligned.apk"
if [ -f "$KS" ]; then
    "$BT/apksigner" sign --ks "$KS" --ks-pass pass:android --out "$OUT/VosSettingsOverlay.apk" "$RRO_SET_OUT/aligned.apk"
else
    cp "$RRO_SET_OUT/aligned.apk" "$OUT/VosSettingsOverlay.apk"
fi

# Build guest clipboard daemon JAR (vos-clip.jar)
JAVAC="$(command -v javac || true)"
if [ -z "$JAVAC" ] && [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/javac" ]; then
    JAVAC="$JAVA_HOME/bin/javac"
fi
if [ -z "$JAVAC" ]; then
    for cand in /home/googa/sdk/jdk-*/bin/javac /home/googa/android-studio/jbr/bin/javac /usr/lib/jvm/*/bin/javac; do
        if [ -x "$cand" ]; then
            JAVAC="$cand"
            break
        fi
    done
fi
[ -n "$JAVAC" ] || { echo "javac not found; install JDK or set JAVA_HOME" >&2; exit 1; }
CLIP_OUT="$OUT/clip"
rm -rf "$CLIP_OUT"
mkdir -p "$CLIP_OUT/classes"
"$JAVAC" --release 11 -cp "$ANDROID_JAR" -d "$CLIP_OUT/classes" "$HERE/hals/clip/VosClip.java"
"$BT/d8" --min-api 29 --lib "$ANDROID_JAR" --output "$OUT/vos-clip.jar" $(find "$CLIP_OUT/classes" -name '*.class')

# Build guest bridge APK (VosBridge.apk: notification forwarding + launcher apps/icons/launch)
BRIDGE_OUT="$OUT/bridge"
rm -rf "$BRIDGE_OUT"
mkdir -p "$BRIDGE_OUT/classes" "$BRIDGE_OUT/dex"
"$JAVAC" --release 11 -cp "$ANDROID_JAR" -d "$BRIDGE_OUT/classes" \
    "$HERE/hals/bridge/src/io/greycode/vos/guestbridge/VosNotifService.java" \
    "$HERE/hals/bridge/src/io/greycode/vos/guestbridge/VosMockLocationReceiver.java"
"$BT/d8" --min-api 29 --lib "$ANDROID_JAR" --output "$BRIDGE_OUT/dex" $(find "$BRIDGE_OUT/classes" -name '*.class')
"$BT/aapt2" link \
    -o "$BRIDGE_OUT/unsigned.apk" \
    --manifest "$HERE/hals/bridge/AndroidManifest.xml" \
    -I "$ANDROID_JAR"
(cd "$BRIDGE_OUT/dex" && zip -q "$BRIDGE_OUT/unsigned.apk" classes.dex)
"$BT/zipalign" -f 4 "$BRIDGE_OUT/unsigned.apk" "$BRIDGE_OUT/aligned.apk"
if [ -f "$KS" ]; then
    "$BT/apksigner" sign --ks "$KS" --ks-pass pass:android --out "$OUT/VosBridge.apk" "$BRIDGE_OUT/aligned.apk"
else
    cp "$BRIDGE_OUT/aligned.apk" "$OUT/VosBridge.apk"
fi

STAGE="$ROOT/app/src/main/assets/guest/common"
rm -f "$STAGE/system/product/overlay/VosConnectivityOverlay.apk"
mkdir -p "$STAGE/vendor/bin" "$STAGE/vendor/etc/init" "$STAGE/vendor/etc/vintf/manifest" \
         "$STAGE/vendor/etc/permissions" "$STAGE/system/product/overlay" "$STAGE/system/framework" \
         "$STAGE/system/app/VosBridge" "$STAGE/system/etc/init" "$STAGE/system/bin"
cp "$OUT/vos-hwd" "$STAGE/vendor/bin/vos-hwd"
cp "$OUT/vos-rild" "$STAGE/vendor/bin/vos-rild"
cp "$OUT/vos-rild-aidl" "$STAGE/vendor/bin/vos-rild-aidl"
cp "$OUT/vos-gnss" "$STAGE/vendor/bin/vos-gnss"
cp "$OUT/vos-fingerprint" "$STAGE/vendor/bin/vos-fingerprint"
cp "$OUT/vos-sensors" "$STAGE/vendor/bin/vos-sensors"
cp "$OUT/vos-camera" "$STAGE/system/bin/vos-camera"
cp "$HERE/overlay/system/etc/init/vos-camera.rc" "$STAGE/system/etc/init/vos-camera.rc"
cp "$OUT/vos-supplicant" "$STAGE/vendor/bin/vos-supplicant"
cp "$OUT/vos-clip.jar" "$STAGE/system/framework/vos-clip.jar"
cp "$OUT/VosBridge.apk" "$STAGE/system/app/VosBridge/VosBridge.apk"
cp "$OUT/VosFrameworkOverlay.apk" "$STAGE/system/product/overlay/VosFrameworkOverlay.apk"
cp "$OUT/VosSettingsOverlay.apk" "$STAGE/system/product/overlay/VosSettingsOverlay.apk"
cp "$HERE/overlay/system/etc/apns-conf.xml" "$STAGE/system/etc/apns-conf.xml"
cp "$HERE/overlay/system/etc/media_profiles.xml" "$STAGE/system/etc/media_profiles.xml"
cp "$HERE/overlay/vendor/etc/init/init.vos-hals.rc" "$STAGE/vendor/etc/init/init.vos-hals.rc"
cp "$HERE/overlay/vendor/etc/init/android.hardware.sensors@1.0-service.waydroid.rc" "$STAGE/vendor/etc/init/android.hardware.sensors@1.0-service.waydroid.rc"
cp "$HERE/overlay/vendor/etc/vintf/manifest/vos-ril.xml" "$STAGE/vendor/etc/vintf/manifest/vos-ril.xml"
cp "$HERE/overlay/vendor/etc/vintf/manifest/vos-ril-aidl.xml" "$STAGE/vendor/etc/vintf/manifest/vos-ril-aidl.xml"
cp "$HERE/overlay/vendor/etc/vintf/manifest/vos-gnss.xml" "$STAGE/vendor/etc/vintf/manifest/vos-gnss.xml"
cp "$HERE/overlay/vendor/etc/vintf/manifest/vos-fingerprint.xml" "$STAGE/vendor/etc/vintf/manifest/vos-fingerprint.xml"
cp "$HERE/overlay/vendor/etc/vintf/manifest/vos-sensors.xml" "$STAGE/vendor/etc/vintf/manifest/vos-sensors.xml"
cp "$HERE/overlay/vendor/etc/vintf/manifest/vos-camera.xml" "$STAGE/vendor/etc/vintf/manifest/vos-camera.xml"
cp "$HERE/overlay/vendor/etc/vintf/manifest/vos-wifi.xml" "$STAGE/vendor/etc/vintf/manifest/vos-wifi.xml"
cp "$HERE/overlay/vendor/etc/permissions/android.hardware.telephony.gsm.xml" "$STAGE/vendor/etc/permissions/android.hardware.telephony.gsm.xml"
cp "$HERE/overlay/vendor/etc/permissions/android.hardware.fingerprint.xml" "$STAGE/vendor/etc/permissions/android.hardware.fingerprint.xml"
chmod 755 "$STAGE/vendor/bin/vos-hwd" "$STAGE/vendor/bin/vos-rild" "$STAGE/vendor/bin/vos-rild-aidl" \
          "$STAGE/vendor/bin/vos-gnss" "$STAGE/vendor/bin/vos-fingerprint" "$STAGE/vendor/bin/vos-sensors" \
          "$STAGE/system/bin/vos-camera" "$STAGE/vendor/bin/vos-supplicant"
chmod 644 "$STAGE/system/product/overlay/VosFrameworkOverlay.apk" \
          "$STAGE/system/product/overlay/VosSettingsOverlay.apk" \
          "$STAGE/system/framework/vos-clip.jar" \
          "$STAGE/system/app/VosBridge/VosBridge.apk" \
          "$STAGE/system/etc/apns-conf.xml" \
          "$STAGE/system/etc/media_profiles.xml" \
          "$STAGE/system/etc/init/vos-camera.rc" \
          "$STAGE/vendor/etc/init/init.vos-hals.rc" \
          "$STAGE/vendor/etc/init/android.hardware.sensors@1.0-service.waydroid.rc" \
          "$STAGE/vendor/etc/vintf/manifest/vos-ril.xml" \
          "$STAGE/vendor/etc/vintf/manifest/vos-ril-aidl.xml" \
          "$STAGE/vendor/etc/vintf/manifest/vos-gnss.xml" \
          "$STAGE/vendor/etc/vintf/manifest/vos-fingerprint.xml" \
          "$STAGE/vendor/etc/vintf/manifest/vos-sensors.xml" \
          "$STAGE/vendor/etc/vintf/manifest/vos-camera.xml" \
          "$STAGE/vendor/etc/vintf/manifest/vos-wifi.xml" \
          "$STAGE/vendor/etc/permissions/android.hardware.telephony.gsm.xml" \
          "$STAGE/vendor/etc/permissions/android.hardware.fingerprint.xml"

echo "Built and staged all 6 guest HAL binaries + vos-clip.jar + VosBridge.apk ($(stat -c %s "$STAGE/system/app/VosBridge/VosBridge.apk") bytes) + VosFrameworkOverlay.apk ($(stat -c %s "$STAGE/system/product/overlay/VosFrameworkOverlay.apk") bytes)"
