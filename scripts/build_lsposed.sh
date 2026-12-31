#!/bin/bash
# Builds LSPosed (v1.9.2 compatible with API 33 guest) + VOS's non-ptrace Riru loader
# from upstream GitHub release/source, falling back automatically to locally cached
# sources in third_party/lsposed and third_party/libxposed when offline or with --local.
#
# Usage: scripts/build_lsposed.sh [--local] [sdk-dir] [ndk-dir]
set -euo pipefail

LOCAL_ONLY=0
if [ "${1:-}" = "--local" ]; then
  LOCAL_ONLY=1
  shift
fi

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
SDK="${1:-${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/Android/Sdk}}}"
NDK="${2:-}"
if [ -z "$NDK" ]; then
  for v in 25.1.8937393 26.0.10792818 28.2.13676358 23.1.7779620; do
    if [ -d "$SDK/ndk/$v" ]; then NDK="$SDK/ndk/$v"; break; fi
  done
fi
[ -d "$NDK" ] || { echo "Android NDK not found under $SDK/ndk" >&2; exit 1; }
NDK_VER="$(basename "$NDK")"

JAVA17="${JAVA17_HOME:-}"
if [ -z "$JAVA17" ]; then
  for d in "$HOME/.gradle/jdks/"*17* /usr/lib/jvm/*17*; do
    if [ -x "$d/bin/java" ]; then JAVA17="$d"; break; fi
  done
fi
[ -n "$JAVA17" ] || JAVA17="${JAVA_HOME:-}"
[ -x "$JAVA17/bin/java" ] || { echo "JDK 17 not found (set JAVA17_HOME)" >&2; exit 1; }

LSP_DIR="$ROOT/third_party/lsposed"
LIBX_DIR="$ROOT/third_party/libxposed"
DEFAULT_TAG="v1.9.2"

if [ "$LOCAL_ONLY" -eq 0 ] && command -v curl >/dev/null 2>&1; then
  LATEST_TAG="$(curl -fsSL https://api.github.com/repos/LSPosed/LSPosed/releases/latest 2>/dev/null \
    | sed -n 's/.*"tag_name": *"\([^"]*\)".*/\1/p' | head -n 1 || true)"
  TAG="${LATEST_TAG:-$DEFAULT_TAG}"
  if [ ! -d "$LSP_DIR/magisk-loader" ]; then
    echo "Fetching LSPosed ($TAG)..."
    git clone --depth 1 --branch "$TAG" --recurse-submodules --shallow-submodules \
      https://github.com/LSPosed/LSPosed.git "$LSP_DIR" || true
  fi
  if [ ! -f "$LIBX_DIR/api/build.gradle.kts" ]; then
    mkdir -p "$LIBX_DIR"
    git clone --depth 1 https://github.com/libxposed/api.git "$LIBX_DIR/api" || true
    git -C "$LIBX_DIR/api" fetch --depth 1 origin a42f85d06eac3373d266a534ab3b31a584b30774 && \
      git -C "$LIBX_DIR/api" checkout FETCH_HEAD || true
  fi
  if [ ! -f "$LIBX_DIR/service/build.gradle.kts" ]; then
    mkdir -p "$LIBX_DIR"
    git clone --depth 1 https://github.com/libxposed/service.git "$LIBX_DIR/service" || true
    git -C "$LIBX_DIR/service" fetch --depth 1 origin 4351a735755c86c031a977a62e52005b23048c4d && \
      git -C "$LIBX_DIR/service" checkout FETCH_HEAD || true
  fi
fi

[ -d "$LSP_DIR/magisk-loader" ] || { echo "LSPosed source not found at $LSP_DIR" >&2; exit 1; }
[ -d "$LIBX_DIR/api" ] && [ -d "$LIBX_DIR/service" ] || { echo "libxposed sources not found at $LIBX_DIR" >&2; exit 1; }

# Ensure single-ABI & installed NDK match local toolchain without failing upstream config,
# and allow LogcatService to fall back to System.loadLibrary("daemon") from /system/lib64.
python3 - "$LSP_DIR" "$NDK_VER" <<'PY'
import os, sys
root, ndk = sys.argv[1], sys.argv[2]
p = os.path.join(root, "build.gradle.kts")
s = open(p).read()
s = s.replace('"arm64-v8a", "armeabi-v7a", "x86", "x86_64"', '"arm64-v8a"')
s = s.replace('"26.0.10792818"', f'"{ndk}"')
open(p, "w").write(s)

lc = os.path.join(root, "daemon/src/main/java/org/lsposed/lspd/service/LogcatService.java")
ls = open(lc).read()
old = 'System.load(classPath + "!/lib/" + abi + "/" + System.mapLibraryName("daemon"));'
if old in ls and 'System.loadLibrary("daemon")' not in ls:
    new = 'try {\n            ' + old + '\n        } catch (UnsatisfiedLinkError ignored) {\n            System.loadLibrary("daemon");\n        }'
    open(lc, "w").write(ls.replace(old, new, 1))

sm = os.path.join(root, "daemon/src/main/java/org/lsposed/lspd/service/ServiceManager.java")
ss = open(sm).read()
sm_old = 'Log.e(TAG, "Uncaught exception", e);'
if sm_old in ss and 'e.printStackTrace(System.err);' not in ss:
    open(sm, "w").write(ss.replace(sm_old, 'e.printStackTrace(System.err);\n            ' + sm_old, 1))

cm = os.path.join(root, "daemon/src/main/java/org/lsposed/lspd/service/ConfigManager.java")
cs = open(cm).read()
cm_old = 'if (!SELinux.checkSELinuxAccess("u:r:system_server:s0"'
if cm_old in cs:
    open(cm, "w").write(cs.replace(cm_old, 'if (!new java.io.File("/system/lib64/libvos_riru.so").exists() && !SELinux.checkSELinuxAccess("u:r:system_server:s0"', 1))

ms = os.path.join(root, "daemon/src/main/java/org/lsposed/lspd/service/LSPManagerService.java")
mss = open(ms).read()
ms_old = 'public boolean isSepolicyLoaded() {\n        return SELinux.checkSELinuxAccess('
if ms_old in mss:
    open(ms, "w").write(mss.replace(ms_old, 'public boolean isSepolicyLoaded() {\n        return new java.io.File("/system/lib64/libvos_riru.so").exists() || SELinux.checkSELinuxAccess(', 1))
PY

if [ ! -d "$HOME/.m2/repository/io/github/libxposed/api" ]; then
  (cd "$LIBX_DIR/api" && JAVA_HOME="$JAVA17" ANDROID_SDK_ROOT="$SDK" \
    "$LSP_DIR/gradlew" publishApiPublicationToMavenLocal -x javaDocReleaseGeneration -Dorg.gradle.jvmargs="-Xmx2g" --no-daemon)
fi
if [ ! -d "$HOME/.m2/repository/io/github/libxposed/interface" ]; then
  (cd "$LIBX_DIR/service" && JAVA_HOME="$JAVA17" ANDROID_SDK_ROOT="$SDK" \
    "$LSP_DIR/gradlew" publishInterfacePublicationToMavenLocal -x javaDocReleaseGeneration -Dorg.gradle.jvmargs="-Xmx2g" --no-daemon)
fi

(cd "$LSP_DIR" && JAVA_HOME="$JAVA17" ANDROID_SDK_ROOT="$SDK" \
  ./gradlew :magisk-loader:prepareMagiskFilesRiruRelease -Dorg.gradle.jvmargs="-Xmx2g -XX:MaxMetaspaceSize=768m" --no-daemon)

DOBBY_A="$(find "$LSP_DIR/magisk-loader/.cxx" -name libdobby.a | grep arm64-v8a | head -n 1)"
[ -f "$DOBBY_A" ] || { echo "libdobby.a not found under $LSP_DIR/magisk-loader/.cxx" >&2; exit 1; }

BIN="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
[ -d "$BIN" ] || BIN="$NDK/toolchains/llvm/prebuilt/windows-x86_64/bin"

RIRU_DIR="$LSP_DIR/magisk-loader/build/magisk/rirurelease"
DAEMON_SO="$LSP_DIR/daemon/build/intermediates/stripped_native_libs/release/out/lib/arm64-v8a/libdaemon.so"
JNI="$ROOT/app/src/main/jniLibs/arm64-v8a"
ASSET="$ROOT/app/src/main/assets/guest/lsposed"
mkdir -p "$JNI" "$ASSET/framework"

"$BIN/clang++" --target=aarch64-linux-android29 -std=c++17 -O2 -shared -fPIC \
  -static-libstdc++ -fno-exceptions -fno-rtti -fvisibility=hidden -Wl,--exclude-libs,ALL \
  -I"$LSP_DIR/external/dobby/include" \
  -I"$LSP_DIR/magisk-loader/src/main/jni/api" \
  "$HERE/vos_riru_loader.cpp" "$DOBBY_A" -llog -ldl -o "$JNI/libvos_riru.so"
"$BIN/llvm-strip" "$JNI/libvos_riru.so"

cp -f "$RIRU_DIR/lib/arm64-v8a/liblspd.so" "$JNI/libvos_lspd.so"
cp -f "$DAEMON_SO" "$JNI/libvos_daemon.so"
cp -f "$RIRU_DIR/daemon.apk" "$ASSET/daemon.apk"
cp -f "$RIRU_DIR/manager.apk" "$ASSET/manager.apk"
cp -f "$RIRU_DIR/framework/lspd.dex" "$ASSET/framework/lspd.dex"

echo "staged LSPosed binaries in $JNI and assets in $ASSET"
