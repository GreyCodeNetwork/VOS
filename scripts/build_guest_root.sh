#!/bin/bash
# Builds VOS's per-app guest root manager (scripts/guest_root) into
# app/src/main/assets/guest/common/system/product/app/VosRoot/VosRoot.apk.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
SRC="$HERE/guest_root"
SDK="${ANDROID_HOME:-$HOME/Android/Sdk}"
BT="$SDK/build-tools/$(ls -1 "$SDK/build-tools" | sort -V | tail -1)"
PLAT="$SDK/platforms/android-33/android.jar"
[ -f "$PLAT" ] || PLAT="$(ls -1 "$SDK/platforms"/android-*/android.jar | sort -V | tail -1)"
JAVA17="${JAVA_HOME:-/home/googa/sdk/jdk-17.0.10+7}"
WORK="$ROOT/build/guest_root"
OUT="$ROOT/app/src/main/assets/guest/common/system/product/app/VosRoot/VosRoot.apk"

rm -rf "$WORK"
mkdir -p "$WORK/gen" "$WORK/classes" "$WORK/dex" "$(dirname "$OUT")"

"$BT/aapt2" compile --dir "$SRC/res" -o "$WORK/res.zip"
"$BT/aapt2" link -o "$WORK/unaligned.apk" \
  -I "$PLAT" \
  --manifest "$SRC/AndroidManifest.xml" \
  --java "$WORK/gen" \
  --auto-add-overlay \
  "$WORK/res.zip"

"$JAVA17/bin/javac" --release 8 -cp "$PLAT" -d "$WORK/classes" \
  $(find "$SRC/src" "$WORK/gen" -name '*.java')

"$BT/d8" --lib "$PLAT" --min-api 26 --output "$WORK/dex" \
  $(find "$WORK/classes" -name '*.class')

(cd "$WORK/dex" && zip -q -j "$WORK/unaligned.apk" classes.dex)
"$BT/zipalign" -f 4 "$WORK/unaligned.apk" "$WORK/aligned.apk"

KS="$HOME/.android/debug.keystore"
if [ ! -f "$KS" ]; then
  mkdir -p "$(dirname "$KS")"
  "$JAVA17/bin/keytool" -genkeypair -keystore "$KS" -storepass android \
    -alias androiddebugkey -keypass android -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Android Debug,O=Android,C=US"
fi

"$BT/apksigner" sign --ks "$KS" --ks-pass pass:android --key-pass pass:android \
  --out "$OUT" "$WORK/aligned.apk"
"$BT/apksigner" verify "$OUT"
echo "built $OUT ($(stat -c%s "$OUT") bytes)"
