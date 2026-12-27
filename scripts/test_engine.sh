#!/bin/bash
# Builds tawcroot and binderd for this Linux computer and runs guest programs under them. On an arm64
# computer that covers the code phones run (the fast path too), which tawcroot/test.sh on x86_64 can't.
# Run it as an ordinary user: an app is not root either. Needs clang and lld.
#
# Usage: scripts/test_engine.sh [wayondroid-source-dir]
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
SRC="$(cd "${1:-$HERE/../third_party/wayondroid}" && pwd)/tawcroot"
OUT="$(mktemp -d)"
trap 'kill $(jobs -p) 2>/dev/null || true; rm -rf "$OUT"' EXIT
CC="${CC:-clang}"

# The list of sources is build_tawcroot.sh's
eval "$(sed -n '/^SOURCES=(/,/)/p' "$HERE/build_tawcroot.sh")"
case "$(uname -m)" in
  aarch64) ASM=(aarch64_stub aarch64_loader_jump aarch64_fastpath); ARCH=(-mno-outline-atomics -fpie); BASE=0x2000000000 ;;
  x86_64) ASM=(x86_64_stub x86_64_loader_jump); ARCH=(-fno-pie); BASE=0x40000000 ;;
esac
CFLAGS=(-O2 -D_GNU_SOURCE -fno-strict-aliasing -fno-stack-protector -fvisibility=hidden -fno-exceptions
  -fno-asynchronous-unwind-tables -ffreestanding -Wall -Wextra "${ARCH[@]}" -I"$SRC/include")
objs=()
for s in "${SOURCES[@]}"; do "$CC" "${CFLAGS[@]}" -c "$SRC/src/$s.c" -o "$OUT/$s.o"; objs+=("$OUT/$s.o"); done
for s in "${ASM[@]}"; do "$CC" "${CFLAGS[@]}" -c "$SRC/src/arch/$s.S" -o "$OUT/$s.o"; objs+=("$OUT/$s.o"); done
"$CC" -fuse-ld=lld -static -nostdlib -nostartfiles -Wl,--build-id=none -Wl,-z,noexecstack \
  -Wl,--image-base="$BASE" "${objs[@]}" -o "$OUT/tawcroot"
"$CC" -std=gnu11 -O2 -I"$SRC/include" "$SRC/binderd/binderd.c" -o "$OUT/binderd"

# tawcroot keeps its session files beside the root folder, so that gets a folder of its own
ROOT="$OUT/guest/root"
mkdir -p "$ROOT"/{bin,proc,sys,dev/binderfs} "$OUT/guest/tawcroot"
for p in static_binder_check static_android_boot_check; do
  "$CC" -std=gnu11 -O2 -static -I"$SRC/include" "$SRC/tests/integration/programs/$p.c" -o "$ROOT/bin/$p"
done

failed=0
check() { # name, exit code
  if [ "$2" = 42 ]; then echo "ok      $1"; else echo "FAILED  $1 (exit $2)"; failed=1; fi
}
binder() { # program arguments
  local dir="$OUT/binder" rc=0
  rm -rf "$dir"; mkdir "$dir"
  "$OUT/binderd" "$dir" & local daemon=$!
  for _ in $(seq 100); do [ -e "$dir/ready" ] && break; sleep 0.05; done
  timeout 60 "$OUT/tawcroot" -r "$ROOT" -b "$dir:/dev/binderfs" -- /bin/static_binder_check "$@" || rc=$?
  check "binder $*" "$rc"
  kill "$daemon"; wait "$daemon" 2>/dev/null || true
}
for _ in 1 2 3; do
  binder; binder dead /dead-ok; binder dropref; binder asyncref; binder vfork
done
rc=0
: > "$ROOT/dev/kmsg"
timeout 60 "$OUT/tawcroot" -r "$ROOT" -b /proc:/proc -b /sys:/sys --init --all-caps --fake-net -- /bin/static_android_boot_check || rc=$?
check "android boot" "$rc"
exit $failed
