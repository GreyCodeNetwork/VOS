#!/usr/bin/env python3
"""Rebuilds a Waydroid / Wayondroid ROM (.vrom, OTA zips, or .img files) with NestBox guest HALs.

Supports:
  1. Legacy .vrom repacking (used by CI):
       python3 custom-rom/repack_vrom.py <input.vrom> <output.vrom>
  2. Waydroid OTA zip inputs (local files or URLs from SourceForge / ota.waydro.id):
       python3 custom-rom/repack_vrom.py --system-zip sys.zip --vendor-zip ven.zip -o NestBox.vrom --build-hals
  3. Direct Waydroid OTA download + rebuild:
       python3 custom-rom/repack_vrom.py --waydroid-ota --arch arm64 --system-type GAPPS -o NestBox.vrom --build-hals
  4. Raw or sparse system.img / vendor.img inputs:
       python3 custom-rom/repack_vrom.py --system-img system.img --vendor-img vendor.img -o NestBox.vrom
  5. Building only the NDK guest HAL daemons + RRO overlay APK:
       python3 custom-rom/repack_vrom.py --build-only
  6. Inspecting a ROM (.vrom, OTA zips, or .img files) for existing HALs and properties:
       python3 custom-rom/repack_vrom.py --inspect <input.vrom>
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import shutil
import struct
import subprocess
import sys
import tempfile
import urllib.error
import urllib.request
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
CUSTOM_ROM_DIR = ROOT / "custom-rom"
DEFAULT_OVERLAY = ROOT / "app/src/main/assets/guest/common"
PACKAGE_VROM = ROOT / "third_party/wayondroid/rom/package_vrom.py"
DEFAULT_CACHE = ROOT / "build/rom-cache"
DEFAULT_KEYSTORE = ROOT / "third_party/wayondroid/app/ci-debug.keystore"

SPARSE_MAGIC = 0xED26FF3A
SPARSE_CHUNK_RAW = 0xCAC1
SPARSE_CHUNK_FILL = 0xCAC2
SPARSE_CHUNK_DONT_CARE = 0xCAC3
SPARSE_CHUNK_CRC32 = 0xCAC4

WAYDROID_OTA_SYSTEM_URL = "https://ota.waydro.id/system/lineage/waydroid_{arch}/{system_type}.json"
WAYDROID_OTA_VENDOR_URL = "https://ota.waydro.id/vendor/lineage/waydroid_{arch}/{vendor_type}.json"

DEFAULT_VENDOR_PROPS = {
    "ro.radio.noril": "no",
    "telephony.lteOnGsmDevice": "1",
    "sys.use_memfd": "true",
}


def log(msg: str) -> None:
    print(f"[repack_vrom] {msg}", file=sys.stderr, flush=True)


def run(cmd: list[str], input_text: str | None = None, capture: bool = False) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        cmd,
        input=input_text,
        text=True,
        check=True,
        capture_output=capture,
    )


def require_ext4_tools() -> None:
    missing = [t for t in ("e2fsck", "resize2fs", "debugfs") if not shutil.which(t)]
    if missing:
        raise SystemExit(
            f"Missing required ext4 tools: {', '.join(missing)}. "
            "Install e2fsprogs (e.g. `sudo apt install e2fsprogs`)."
        )


def is_url(value: str) -> bool:
    return value.startswith("http://") or value.startswith("https://")


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        while chunk := f.read(1 << 20):
            h.update(chunk)
    return h.hexdigest()


def download_file(url: str, dest: Path, expected_sha256: str | None = None) -> Path:
    dest.parent.mkdir(parents=True, exist_ok=True)
    if dest.is_file():
        if not expected_sha256 or sha256_file(dest).lower() == expected_sha256.lower():
            log(f"Using cached {dest.name}")
            return dest
        log(f"Cached {dest.name} checksum mismatch; re-downloading")
        dest.unlink()

    log(f"Downloading {url}")
    req = urllib.request.Request(url, headers={"User-Agent": "NestBox-RomBuilder/1.0"})
    part = dest.with_suffix(dest.suffix + ".part")
    with urllib.request.urlopen(req) as resp, part.open("wb") as out:
        total = int(resp.headers.get("Content-Length") or 0)
        done = 0
        last_pct = -10
        while chunk := resp.read(1 << 20):
            out.write(chunk)
            done += len(chunk)
            if total > 0:
                pct = int(done * 100 / total)
                if pct >= last_pct + 10:
                    last_pct = pct
                    log(f"  {dest.name}: {pct}% ({done // (1024 * 1024)} / {total // (1024 * 1024)} MiB)")
    os.replace(part, dest)
    if expected_sha256:
        actual = sha256_file(dest)
        if actual.lower() != expected_sha256.lower():
            dest.unlink(missing_ok=True)
            raise SystemExit(f"SHA-256 mismatch for {dest.name}: expected {expected_sha256}, got {actual}")
    return dest


def fetch_waydroid_ota_entry(url: str, label: str) -> tuple[str, str | None, str]:
    log(f"Fetching Waydroid OTA manifest ({label}): {url}")
    req = urllib.request.Request(url, headers={"User-Agent": "NestBox-RomBuilder/1.0"})
    try:
        with urllib.request.urlopen(req) as resp:
            data = json.loads(resp.read().decode("utf-8"))
    except urllib.error.URLError as exc:
        raise SystemExit(f"Failed to fetch Waydroid OTA manifest {url}: {exc}") from exc

    entries = data.get("response") or []
    if not entries:
        raise SystemExit(f"No OTA entries found in {url}")
    latest = max(entries, key=lambda e: int(e.get("datetime") or 0))
    dl_url = latest.get("url")
    if not dl_url:
        raise SystemExit(f"OTA entry in {url} has no 'url'")
    return dl_url, latest.get("id"), latest.get("filename") or Path(dl_url).name


def is_sparse_image(img: Path) -> bool:
    with img.open("rb") as f:
        magic_bytes = f.read(4)
    if len(magic_bytes) < 4:
        return False
    (magic,) = struct.unpack("<I", magic_bytes)
    return magic == SPARSE_MAGIC


def unsparse_image(src: Path, dst: Path) -> None:
    """Converts an Android sparse image (magic 0xED26FF3A) to a raw ext4 image in pure Python."""
    log(f"Converting Android sparse image {src.name} -> raw ext4")
    with src.open("rb") as fin:
        hdr = fin.read(28)
        if len(hdr) < 28:
            raise SystemExit(f"{src}: truncated sparse header")
        magic, maj, min_, file_hdr_sz, chunk_hdr_sz, blk_sz, total_blks, total_chunks, _ = struct.unpack(
            "<IHHHHIIII", hdr
        )
        if magic != SPARSE_MAGIC or maj != 1:
            raise SystemExit(f"{src}: unsupported sparse image header (magic={magic:#x}, ver={maj}.{min_})")
        if file_hdr_sz > 28:
            fin.seek(file_hdr_sz - 28, os.SEEK_CUR)

        with dst.open("wb") as fout:
            out_pos = 0
            for _ in range(total_chunks):
                chdr = fin.read(12)
                if len(chdr) < 12:
                    raise SystemExit(f"{src}: truncated sparse chunk header")
                ctype, _, chunk_sz, total_sz = struct.unpack("<HHII", chdr)
                if chunk_hdr_sz > 12:
                    fin.seek(chunk_hdr_sz - 12, os.SEEK_CUR)
                payload_sz = total_sz - chunk_hdr_sz
                out_bytes = chunk_sz * blk_sz

                if ctype == SPARSE_CHUNK_RAW:
                    remaining = payload_sz
                    while remaining > 0:
                        buf = fin.read(min(remaining, 1 << 20))
                        if not buf:
                            raise SystemExit(f"{src}: unexpected EOF in RAW chunk")
                        fout.write(buf)
                        remaining -= len(buf)
                    out_pos += payload_sz
                elif ctype == SPARSE_CHUNK_FILL:
                    if payload_sz != 4:
                        raise SystemExit(f"{src}: invalid FILL chunk payload size {payload_sz}")
                    pattern = fin.read(4)
                    block_pattern = pattern * (blk_sz // 4)
                    for _ in range(chunk_sz):
                        fout.write(block_pattern)
                    out_pos += out_bytes
                elif ctype == SPARSE_CHUNK_DONT_CARE:
                    if payload_sz > 0:
                        fin.seek(payload_sz, os.SEEK_CUR)
                    out_pos += out_bytes
                    fout.seek(out_pos)
                elif ctype == SPARSE_CHUNK_CRC32:
                    if payload_sz > 0:
                        fin.seek(payload_sz, os.SEEK_CUR)
                else:
                    raise SystemExit(f"{src}: unknown sparse chunk type {ctype:#x}")

            expected_size = total_blks * blk_sz
            fout.truncate(expected_size)


def ensure_raw_ext4(img: Path, work_dir: Path) -> Path:
    if not is_sparse_image(img):
        return img
    raw = work_dir / f"{img.stem}.raw.img"
    unsparse_image(img, raw)
    os.replace(raw, img)
    return img


def _parse_version_key(name: str) -> tuple[int, ...]:
    nums = re.findall(r"\d+", name)
    return tuple(int(n) for n in nums) if nums else (0,)


def find_android_sdk(explicit_sdk: Path | None) -> Path:
    candidates: list[Path] = []
    if explicit_sdk:
        candidates.append(explicit_sdk)
    for env_key in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        val = os.environ.get(env_key)
        if val:
            candidates.append(Path(val))
    local_props = ROOT / "local.properties"
    if local_props.is_file():
        for line in local_props.read_text(encoding="utf-8", errors="ignore").splitlines():
            if line.startswith("sdk.dir="):
                sdk_val = line.split("=", 1)[1].strip().replace("\\:", ":")
                candidates.append(Path(sdk_val))
    candidates.extend([
        Path.home() / "Android/Sdk",
        Path("/usr/local/lib/android/sdk"),
    ])
    for cand in candidates:
        if cand.is_dir() and (cand / "build-tools").is_dir():
            return cand
    raise SystemExit(
        "Could not locate Android SDK. Pass --sdk <path> or set ANDROID_HOME."
    )


def find_ndk_clang(sdk: Path) -> tuple[Path, Path]:
    ndk_root = sdk / "ndk"
    if not ndk_root.is_dir():
        raise SystemExit(f"No NDK directory found at {ndk_root}")

    preferred = ndk_root / "28.2.13676358"
    ndk_dirs = [preferred] if preferred.is_dir() else []
    ndk_dirs.extend(sorted((p for p in ndk_root.iterdir() if p.is_dir() and p != preferred),
                           key=lambda p: _parse_version_key(p.name), reverse=True))

    for ndk in ndk_dirs:
        prebuilt = ndk / "toolchains/llvm/prebuilt"
        if not prebuilt.is_dir():
            continue
        for host_tag in ("linux-x86_64", "darwin-x86_64", "darwin-arm64", "windows-x86_64"):
            bin_dir = prebuilt / host_tag / "bin"
            if not bin_dir.is_dir():
                continue
            for api in (33, 34, 35, 31, 30):
                clang = bin_dir / f"aarch64-linux-android{api}-clang++"
                if clang.is_file():
                    strip = bin_dir / "llvm-strip"
                    return clang, strip
    raise SystemExit(f"Could not find aarch64-linux-android*-clang++ in {ndk_root}")


def find_build_tools(sdk: Path) -> tuple[Path, Path]:
    bt_root = sdk / "build-tools"
    preferred = bt_root / "35.0.0"
    bt_dirs = [preferred] if preferred.is_dir() else []
    bt_dirs.extend(sorted((p for p in bt_root.iterdir() if p.is_dir() and p != preferred),
                          key=lambda p: _parse_version_key(p.name), reverse=True))
    bt_dir = next((d for d in bt_dirs if (d / "aapt2").is_file()), None)
    if not bt_dir:
        raise SystemExit(f"Could not find build-tools with aapt2 under {bt_root}")

    platforms_root = sdk / "platforms"
    jar: Path | None = None
    for api in (33, 35, 34, 36, 32, 31):
        cand = platforms_root / f"android-{api}/android.jar"
        if cand.is_file():
            jar = cand
            break
    if not jar and platforms_root.is_dir():
        for plat in sorted(platforms_root.iterdir(), key=lambda p: _parse_version_key(p.name), reverse=True):
            cand = plat / "android.jar"
            if cand.is_file():
                jar = cand
                break
    if not jar:
        raise SystemExit(f"Could not find android.jar under {platforms_root}")
    return bt_dir, jar


def build_hals_and_overlay(sdk_dir: Path | None, stage_dir: Path) -> None:
    """Compiles nestbox-hwd, nestbox-rild, and NestboxFrameworkOverlay.apk and stages them."""
    sdk = find_android_sdk(sdk_dir)
    clang, strip = find_ndk_clang(sdk)
    bt, android_jar = find_build_tools(sdk)
    log(f"Building NestBox guest binaries with NDK {clang.parents[5].name} & build-tools {bt.name}")

    out_dir = CUSTOM_ROM_DIR / "out"
    out_dir.mkdir(parents=True, exist_ok=True)

    cxx_flags = [
        "-std=c++17", "-O2", "-Wall", "-Wextra",
        "-fPIE", "-pie", "-static-libstdc++",
        f"-I{CUSTOM_ROM_DIR / 'protocol'}",
        f"-I{CUSTOM_ROM_DIR / 'hals/common'}",
        "-Wl,-z,max-page-size=16384",
    ]

    hwd_out = out_dir / "nestbox-hwd"
    run([
        str(clang), *cxx_flags,
        "-o", str(hwd_out),
        str(CUSTOM_ROM_DIR / "hals/nb_hw_agent.cpp"),
        str(CUSTOM_ROM_DIR / "hals/common/nb_hw_client.cpp"),
    ])
    if strip.is_file():
        run([str(strip), str(hwd_out)])

    rild_out = out_dir / "nestbox-rild"
    run([
        str(clang), *cxx_flags,
        "-o", str(rild_out),
        str(CUSTOM_ROM_DIR / "hals/ril/nestbox_rild_legacy.cpp"),
        str(CUSTOM_ROM_DIR / "hals/common/nb_hw_client.cpp"),
        "-ldl", "-pthread",
    ])
    if strip.is_file():
        run([str(strip), str(rild_out)])

    optional_ndk_hals = [
        ("nestbox-gnss", CUSTOM_ROM_DIR / "hals/gnss/nestbox_gnss_ndk.cpp", ["-lbinder_ndk", "-ldl", "-llog", "-pthread"]),
        ("nestbox-sensors", CUSTOM_ROM_DIR / "hals/sensors/nestbox_sensors_ndk.cpp", ["-lbinder_ndk", "-ldl", "-llog", "-pthread"]),
        ("nestbox-camera", CUSTOM_ROM_DIR / "hals/camera/nestbox_camera_ndk.cpp", ["-lbinder_ndk", "-ldl", "-llog", "-pthread"]),
        ("nestbox-supplicant", CUSTOM_ROM_DIR / "hals/wifi/nestbox_supplicant_ndk.cpp", ["-lbinder_ndk", "-ldl", "-llog", "-pthread"]),
    ]
    built_optional: list[tuple[Path, Path, int]] = []
    for bin_name, src_cpp, extra_libs in optional_ndk_hals:
        if src_cpp.is_file():
            out_bin = out_dir / bin_name
            run([
                str(clang), *cxx_flags,
                "-o", str(out_bin),
                str(src_cpp),
                str(CUSTOM_ROM_DIR / "hals/common/nb_hw_client.cpp"),
                *extra_libs,
            ])
            if strip.is_file():
                run([str(strip), str(out_bin)])
            built_optional.append((out_bin, stage_dir / f"vendor/bin/{bin_name}", 0o755))

    rro_out = out_dir / "rro"
    shutil.rmtree(rro_out, ignore_errors=True)
    rro_out.mkdir(parents=True, exist_ok=True)

    res_zip = rro_out / "res.zip"
    unsigned_apk = rro_out / "unsigned.apk"
    aligned_apk = rro_out / "aligned.apk"
    final_apk = out_dir / "NestboxFrameworkOverlay.apk"

    run([str(bt / "aapt2"), "compile", "--dir", str(CUSTOM_ROM_DIR / "overlay/rro/res"), "-o", str(res_zip)])
    run([
        str(bt / "aapt2"), "link",
        "-o", str(unsigned_apk),
        "--manifest", str(CUSTOM_ROM_DIR / "overlay/rro/AndroidManifest.xml"),
        "-I", str(android_jar),
        str(res_zip),
    ])
    run([str(bt / "zipalign"), "-f", "4", str(unsigned_apk), str(aligned_apk)])
    if DEFAULT_KEYSTORE.is_file():
        run([
            str(bt / "apksigner"), "sign",
            "--ks", str(DEFAULT_KEYSTORE),
            "--ks-pass", "pass:android",
            "--out", str(final_apk),
            str(aligned_apk),
        ])
    else:
        shutil.copy2(aligned_apk, final_apk)

    # Stage binaries, APK, and vendor config files into stage_dir
    targets: list[tuple[Path, Path, int]] = [
        (hwd_out, stage_dir / "vendor/bin/nestbox-hwd", 0o755),
        (rild_out, stage_dir / "vendor/bin/nestbox-rild", 0o755),
        *built_optional,
        (final_apk, stage_dir / "system/product/overlay/NestboxFrameworkOverlay.apk", 0o644),
        (CUSTOM_ROM_DIR / "overlay/vendor/etc/init/init.nestbox-hals.rc",
         stage_dir / "vendor/etc/init/init.nestbox-hals.rc", 0o644),
        (CUSTOM_ROM_DIR / "overlay/vendor/etc/vintf/manifest/nestbox-ril.xml",
         stage_dir / "vendor/etc/vintf/manifest/nestbox-ril.xml", 0o644),
        (CUSTOM_ROM_DIR / "overlay/vendor/etc/permissions/android.hardware.telephony.gsm.xml",
         stage_dir / "vendor/etc/permissions/android.hardware.telephony.gsm.xml", 0o644),
    ]
    optional_configs = [
        ("overlay/vendor/etc/init/android.hardware.sensors@1.0-service.waydroid.rc",
         "vendor/etc/init/android.hardware.sensors@1.0-service.waydroid.rc"),
        ("overlay/vendor/etc/vintf/manifest/nestbox-gnss.xml",
         "vendor/etc/vintf/manifest/nestbox-gnss.xml"),
        ("overlay/vendor/etc/vintf/manifest/nestbox-sensors.xml",
         "vendor/etc/vintf/manifest/nestbox-sensors.xml"),
        ("overlay/vendor/etc/vintf/manifest/nestbox-camera.xml",
         "vendor/etc/vintf/manifest/nestbox-camera.xml"),
        ("overlay/vendor/etc/vintf/manifest/nestbox-wifi.xml",
         "vendor/etc/vintf/manifest/nestbox-wifi.xml"),
    ]
    for src_rel, dst_rel in optional_configs:
        src_p = CUSTOM_ROM_DIR / src_rel
        if src_p.is_file():
            targets.append((src_p, stage_dir / dst_rel, 0o644))

    for src, dst, mode in targets:
        dst.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(src, dst)
        os.chmod(dst, mode)

    built_names = ["nestbox-hwd", "nestbox-rild"] + [p.name for p, _, _ in built_optional] + ["NestboxFrameworkOverlay.apk"]
    log(f"Built & staged {' + '.join(built_names)} into {stage_dir}")


def overlay_ready(overlay_dir: Path) -> bool:
    required = [
        overlay_dir / "vendor/bin/nestbox-hwd",
        overlay_dir / "vendor/bin/nestbox-rild",
        overlay_dir / "system/product/overlay/NestboxFrameworkOverlay.apk",
    ]
    if (CUSTOM_ROM_DIR / "hals/gnss/nestbox_gnss_ndk.cpp").is_file():
        required.append(overlay_dir / "vendor/bin/nestbox-gnss")
    if (CUSTOM_ROM_DIR / "hals/sensors/nestbox_sensors_ndk.cpp").is_file():
        required.append(overlay_dir / "vendor/bin/nestbox-sensors")
    if (CUSTOM_ROM_DIR / "hals/camera/nestbox_camera_ndk.cpp").is_file():
        required.append(overlay_dir / "vendor/bin/nestbox-camera")
    if (CUSTOM_ROM_DIR / "hals/wifi/nestbox_supplicant_ndk.cpp").is_file():
        required.append(overlay_dir / "vendor/bin/nestbox-supplicant")
    return all(p.is_file() for p in required)


def dir_size_mb(path: Path) -> int:
    if not path.is_dir():
        return 0
    total = sum(p.stat().st_size for p in path.rglob("*") if p.is_file())
    return (total + (1024 * 1024) - 1) // (1024 * 1024)


def expand_ext4(img: Path, extra_mb: int = 32) -> None:
    run(["e2fsck", "-fy", str(img)])
    size_mb = (img.stat().st_size // (1024 * 1024)) + extra_mb
    run(["resize2fs", str(img), f"{size_mb}M"])


def debugfs_path_exists(img: Path, guest_path: str) -> bool:
    res = subprocess.run(
        ["debugfs", "-R", f"stat {guest_path}", str(img)],
        text=True,
        capture_output=True,
    )
    return res.returncode == 0 and "Inode:" in res.stdout


def debugfs_list_dir(img: Path, guest_dir: str) -> list[str]:
    res = subprocess.run(
        ["debugfs", "-R", f"ls -p {guest_dir}", str(img)],
        text=True,
        capture_output=True,
    )
    if res.returncode != 0:
        return []
    entries: list[str] = []
    for line in res.stdout.splitlines():
        parts = line.strip().split("/")
        # debugfs `ls -p` outputs: /inode/mode/uid/gid/name/size/
        if len(parts) >= 6:
            name = parts[5]
            if name and name not in (".", ".."):
                entries.append(name)
    return entries


def debugfs_read_file(img: Path, guest_path: str, work: Path) -> str:
    tmp = work / ("dump_" + guest_path.replace("/", "_"))
    subprocess.run(["debugfs", "-R", f"dump {guest_path} {tmp}", str(img)], capture_output=True, check=False)
    if tmp.is_file():
        return tmp.read_text(encoding="utf-8", errors="ignore")
    return ""


def debugfs_write_tree(img: Path, src_dir: Path, guest_prefix: str = "") -> list[str]:
    if not src_dir.is_dir():
        return []
    cmds: list[str] = []
    written_paths: list[str] = []
    created_dirs: set[str] = set()

    def ensure_dir(rel_dir: str) -> None:
        if not rel_dir or rel_dir in created_dirs:
            return
        parent = rel_dir.rsplit("/", 1)[0] if "/" in rel_dir else ""
        if parent:
            ensure_dir(parent)
        if not debugfs_path_exists(img, rel_dir):
            cmds.append(f"mkdir {rel_dir}")
        created_dirs.add(rel_dir)

    for dirpath, _, filenames in os.walk(src_dir):
        rel = Path(dirpath).relative_to(src_dir)
        parts = [guest_prefix] if guest_prefix else []
        if str(rel) != ".":
            parts.extend(rel.parts)
        target_dir = "/".join(parts)
        ensure_dir(target_dir)
        for name in sorted(filenames):
            local_file = Path(dirpath) / name
            guest_file = f"{target_dir}/{name}" if target_dir else name
            mode = "0100755" if os.access(local_file, os.X_OK) else "0100644"
            if debugfs_path_exists(img, guest_file):
                cmds.append(f"rm {guest_file}")
            cmds.append(f"write {local_file} {guest_file}")
            cmds.append(f"sif {guest_file} mode {mode}")
            written_paths.append(guest_file)

    if cmds:
        proc = subprocess.run(["debugfs", "-w", str(img)], input="\n".join(cmds) + "\n",
                              text=True, capture_output=True)
        if proc.returncode != 0:
            raise SystemExit(f"debugfs failed on {img.name}:\n{proc.stderr}")
        missing = [p for p in written_paths if not debugfs_path_exists(img, p)]
        if missing:
            raise SystemExit(
                f"Failed to inject {len(missing)} file(s) into {img.name} (out of space?): {missing[:5]}"
            )
    return written_paths


def parse_build_prop(text: str) -> dict[str, str]:
    props: dict[str, str] = {}
    for line in text.splitlines():
        line = line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        k, v = line.split("=", 1)
        props[k.strip()] = v.strip()
    return props


def patch_build_prop(img: Path, guest_prop_path: str, updates: dict[str, str], work: Path) -> None:
    if not updates:
        return
    prop_local = work / ("prop_" + img.stem + "_" + guest_prop_path.replace("/", "_"))
    if debugfs_path_exists(img, guest_prop_path):
        subprocess.run(["debugfs", "-R", f"dump {guest_prop_path} {prop_local}", str(img)], check=True)
        text = prop_local.read_text(encoding="utf-8", errors="ignore")
    else:
        text = ""
    lines = [ln for ln in text.splitlines() if ln.split("=", 1)[0].strip() not in updates]
    for k, v in updates.items():
        lines.append(f"{k}={v}")
    prop_local.write_text("\n".join(lines) + "\n", encoding="utf-8")

    cmds: list[str] = []
    if "/" in guest_prop_path:
        parent = guest_prop_path.rsplit("/", 1)[0]
        if not debugfs_path_exists(img, parent):
            cmds.append(f"mkdir {parent}")
    if debugfs_path_exists(img, guest_prop_path):
        cmds.append(f"rm {guest_prop_path}")
    cmds.append(f"write {prop_local} {guest_prop_path}")
    cmds.append(f"sif {guest_prop_path} mode 0100644")
    run(["debugfs", "-w", str(img)], input_text="\n".join(cmds) + "\n")


def extract_img_from_zip(zip_path: Path, expected_name: str, dest_dir: Path) -> Path:
    with zipfile.ZipFile(zip_path) as zf:
        matches = [n for n in zf.namelist() if Path(n).name == expected_name and not n.endswith("/")]
        if not matches:
            raise SystemExit(f"{zip_path} does not contain {expected_name}")
        member = matches[0]
        log(f"Extracting {member} from {zip_path.name}")
        out = dest_dir / expected_name
        with zf.open(member) as src, out.open("wb") as dst:
            shutil.copyfileobj(src, dst, length=1 << 20)
        return out


def resolve_zip_source(spec: str, cache_dir: Path, expected_sha256: str | None = None) -> Path:
    if is_url(spec):
        fname = Path(spec.split("?")[0]).name or "download.zip"
        return download_file(spec, cache_dir / fname, expected_sha256=expected_sha256)
    p = Path(spec)
    if not p.is_file():
        raise SystemExit(f"Zip file not found: {p}")
    return p


def gather_input_images(args: argparse.Namespace, work: Path) -> tuple[Path, Path | None]:
    raw_dir = work / "images"
    raw_dir.mkdir(parents=True, exist_ok=True)
    cache_dir = Path(args.cache_dir)

    if args.waydroid_ota:
        sys_url, sys_id, sys_name = fetch_waydroid_ota_entry(
            WAYDROID_OTA_SYSTEM_URL.format(arch=args.arch, system_type=args.system_type),
            "system",
        )
        ven_url, ven_id, ven_name = fetch_waydroid_ota_entry(
            WAYDROID_OTA_VENDOR_URL.format(arch=args.arch, vendor_type=args.vendor_type),
            "vendor",
        )
        sys_zip = download_file(sys_url, cache_dir / sys_name, expected_sha256=sys_id)
        ven_zip = download_file(ven_url, cache_dir / ven_name, expected_sha256=ven_id)
        sys_img = extract_img_from_zip(sys_zip, "system.img", raw_dir)
        ven_img = extract_img_from_zip(ven_zip, "vendor.img", raw_dir)
        return ensure_raw_ext4(sys_img, work), ensure_raw_ext4(ven_img, work)

    if args.system_zip:
        sys_zip = resolve_zip_source(args.system_zip, cache_dir)
        sys_img = extract_img_from_zip(sys_zip, "system.img", raw_dir)
        ven_img: Path | None = None
        if args.vendor_zip:
            ven_zip = resolve_zip_source(args.vendor_zip, cache_dir)
            ven_img = extract_img_from_zip(ven_zip, "vendor.img", raw_dir)
        elif args.vendor_img:
            ven_img = raw_dir / "vendor.img"
            shutil.copy2(args.vendor_img, ven_img)
        return ensure_raw_ext4(sys_img, work), ensure_raw_ext4(ven_img, work) if ven_img else None

    if args.system_img:
        sys_img = raw_dir / "system.img"
        shutil.copy2(args.system_img, sys_img)
        ven_img = None
        if args.vendor_img:
            ven_img = raw_dir / "vendor.img"
            shutil.copy2(args.vendor_img, ven_img)
        return ensure_raw_ext4(sys_img, work), ensure_raw_ext4(ven_img, work) if ven_img else None

    if not args.input:
        raise SystemExit("Provide <input>, --system-zip/--vendor-zip, --system-img, or --waydroid-ota")

    inp = Path(args.input)
    if inp.is_dir():
        src_sys = inp / "system.img"
        if not src_sys.is_file():
            raise SystemExit(f"Directory {inp} has no system.img")
        sys_img = raw_dir / "system.img"
        shutil.copy2(src_sys, sys_img)
        src_ven = inp / "vendor.img"
        ven_img = None
        if src_ven.is_file():
            ven_img = raw_dir / "vendor.img"
            shutil.copy2(src_ven, ven_img)
        return ensure_raw_ext4(sys_img, work), ensure_raw_ext4(ven_img, work) if ven_img else None

    if not inp.is_file():
        raise SystemExit(f"Input not found: {inp}")

    with zipfile.ZipFile(inp) as zf:
        names = set(zf.namelist())
        for name in ("system.img", "vendor.img"):
            if name in names:
                log(f"Extracting {name} from {inp.name}")
                zf.extract(name, raw_dir)
    if args.delete_input:
        inp.unlink(missing_ok=True)

    sys_img = raw_dir / "system.img"
    if not sys_img.is_file():
        raise SystemExit(f"{inp} has no system.img")
    ven_img = raw_dir / "vendor.img"
    return ensure_raw_ext4(sys_img, work), ensure_raw_ext4(ven_img, work) if ven_img.is_file() else None


def detect_rom_metadata(sys_img: Path, ven_img: Path | None, work: Path) -> dict[str, object]:
    sys_prop_text = debugfs_read_file(sys_img, "system/build.prop", work)
    if not sys_prop_text:
        sys_prop_text = debugfs_read_file(sys_img, "system/system/build.prop", work)
    sys_props = parse_build_prop(sys_prop_text)
    ven_props = parse_build_prop(debugfs_read_file(ven_img, "build.prop", work)) if ven_img else {}

    version = sys_props.get("ro.build.version.release") or "13"
    sdk_str = sys_props.get("ro.build.version.sdk") or "33"
    try:
        api_level = int(sdk_str)
    except ValueError:
        api_level = 33

    abilist = (
        sys_props.get("ro.product.cpu.abilist")
        or sys_props.get("ro.system.product.cpu.abilist")
        or ven_props.get("ro.product.cpu.abilist")
        or "arm64-v8a"
    )
    abis = [a.strip() for a in abilist.split(",") if a.strip()] or ["arm64-v8a"]

    return {
        "android_version": version,
        "api_level": api_level,
        "abis": abis,
        "sys_props": sys_props,
        "ven_props": ven_props,
        "is_system_as_root": debugfs_path_exists(sys_img, "system/bin/init"),
    }


def inspect_rom(sys_img: Path, ven_img: Path | None, work: Path) -> None:
    meta = detect_rom_metadata(sys_img, ven_img, work)
    sys_props: dict[str, str] = meta["sys_props"]  # type: ignore[assignment]
    ven_props: dict[str, str] = meta["ven_props"]  # type: ignore[assignment]

    print("=== Waydroid / NestBox ROM Inspection ===")
    print(f"System-as-root (/system/bin/init): {meta['is_system_as_root']}")
    print(f"Android Version: {meta['android_version']} (API {meta['api_level']})")
    print(f"ABIs: {', '.join(meta['abis'])}")  # type: ignore[arg-type]
    print(f"System Fingerprint: {sys_props.get('ro.build.fingerprint', 'unknown')}")
    print(f"NestBox RRO Overlay Present: {debugfs_path_exists(sys_img, 'system/product/overlay/NestboxFrameworkOverlay.apk')}")

    if not ven_img:
        print("vendor.img: NOT PRESENT")
        return

    print("\n--- vendor.img ---")
    print(f"ro.radio.noril: {ven_props.get('ro.radio.noril', '<unset>')}")
    print(f"telephony.lteOnGsmDevice: {ven_props.get('telephony.lteOnGsmDevice', '<unset>')}")
    print(f"sys.use_memfd: {ven_props.get('sys.use_memfd', '<unset>')}")
    print(f"nestbox-hwd: {debugfs_path_exists(ven_img, 'bin/nestbox-hwd')}")
    print(f"nestbox-rild: {debugfs_path_exists(ven_img, 'bin/nestbox-rild')}")
    print(f"nestbox-gnss: {debugfs_path_exists(ven_img, 'bin/nestbox-gnss')}")
    print(f"nestbox-sensors: {debugfs_path_exists(ven_img, 'bin/nestbox-sensors')}")
    print(f"nestbox-camera: {debugfs_path_exists(ven_img, 'bin/nestbox-camera')}")
    print(f"nestbox-supplicant: {debugfs_path_exists(ven_img, 'bin/nestbox-supplicant')}")
    print(f"init.nestbox-hals.rc: {debugfs_path_exists(ven_img, 'etc/init/init.nestbox-hals.rc')}")
    print(f"init files (/vendor/etc/init): {', '.join(debugfs_list_dir(ven_img, 'etc/init')) or '<none>'}")
    print(f"HAL binaries (/vendor/bin/hw): {', '.join(debugfs_list_dir(ven_img, 'bin/hw')) or '<none>'}")
    print(f"VINTF fragments (/vendor/etc/vintf/manifest): {', '.join(debugfs_list_dir(ven_img, 'etc/vintf/manifest')) or '<none>'}")
    print(f"Permissions (/vendor/etc/permissions): {', '.join(debugfs_list_dir(ven_img, 'etc/permissions')) or '<none>'}")


def parse_prop_overrides(items: list[str]) -> dict[str, str]:
    out: dict[str, str] = {}
    for item in items:
        if "=" not in item:
            raise SystemExit(f"Invalid --prop '{item}'; expected KEY=VALUE")
        k, v = item.split("=", 1)
        out[k.strip()] = v.strip()
    return out


def parse_args() -> argparse.Namespace:
    p = argparse.ArgumentParser(
        description=__doc__,
        formatter_class=argparse.RawDescriptionHelpFormatter,
    )
    p.add_argument("input", nargs="?", help="Input .vrom file or directory holding system.img/vendor.img")
    p.add_argument("output", nargs="?", help="Output .vrom file")
    p.add_argument("-o", "--output-vrom", dest="output_flag", type=Path, help="Output .vrom file (alternative to positional output)")
    p.add_argument("--output-dir", type=Path, help="Also save patched system.img and vendor.img to this directory")

    src = p.add_argument_group("Input sources")
    src.add_argument("--system-zip", help="Waydroid system OTA zip (local path or URL)")
    src.add_argument("--vendor-zip", help="Waydroid vendor OTA zip (local path or URL)")
    src.add_argument("--system-img", type=Path, help="Raw or sparse system.img")
    src.add_argument("--vendor-img", type=Path, help="Raw or sparse vendor.img")
    src.add_argument("--waydroid-ota", action="store_true", help="Download latest official Waydroid OTA zips from ota.waydro.id")
    src.add_argument("--arch", default="arm64", choices=("arm64", "arm", "x86_64", "x86"), help="Waydroid OTA architecture")
    src.add_argument("--system-type", default="GAPPS", choices=("GAPPS", "VANILLA", "FOSS"), help="Waydroid OTA system channel")
    src.add_argument("--vendor-type", default="MAINLINE", choices=("MAINLINE", "HALIUM_11", "HALIUM_12"), help="Waydroid OTA vendor channel")
    src.add_argument("--cache-dir", type=Path, default=DEFAULT_CACHE, help="Cache directory for downloaded OTA zips")
    src.add_argument("--delete-input", action="store_true", help="Delete input .vrom after extracting images (saves disk in CI)")

    bld = p.add_argument_group("NDK HAL build & overlay")
    bld.add_argument("--build-hals", action="store_true", help="Compile nestbox-hwd, nestbox-rild, and NestboxFrameworkOverlay.apk via Android SDK/NDK before patching")
    bld.add_argument("--build-only", action="store_true", help="Only compile and stage the NDK HALs and RRO overlay, then exit")
    bld.add_argument("--sdk", type=Path, help="Path to Android SDK (defaults to ANDROID_HOME / local.properties / ~/Android/Sdk)")
    bld.add_argument("--overlay-dir", type=Path, default=DEFAULT_OVERLAY, help="Primary guest overlay directory")
    bld.add_argument("--extra-overlay", type=Path, action="append", default=[], help="Additional overlay directory (system/ and vendor/ subdirs) to inject")
    bld.add_argument("--vendor-prop", action="append", default=[], help="Extra vendor/build.prop override (KEY=VALUE)")
    bld.add_argument("--system-prop", action="append", default=[], help="Extra system/build.prop override (KEY=VALUE)")

    pkg = p.add_argument_group("Packaging & inspection")
    pkg.add_argument("--inspect", action="store_true", help="Inspect the ROM images without modifying or repacking")
    pkg.add_argument("--name", default=None, help="Display name inside manifest.json")
    pkg.add_argument("--description", default="Customized Waydroid ROM with NestBox RIL, RRO framework overlay, and hardware bridge")
    pkg.add_argument("--android-version", default=None, help="Override detected Android version (e.g. 13)")
    pkg.add_argument("--api-level", type=int, default=None, help="Override detected API level (e.g. 33)")
    pkg.add_argument("--abis", nargs="+", default=None, help="Override detected ABIs (e.g. arm64-v8a)")
    pkg.add_argument("--no-deflate", action="store_true", help="Store images uncompressed in .vrom (faster unpack, larger file)")
    return p.parse_args()


def main() -> None:
    args = parse_args()

    if args.build_only:
        build_hals_and_overlay(args.sdk, args.overlay_dir)
        return

    if args.build_hals:
        build_hals_and_overlay(args.sdk, args.overlay_dir)

    require_ext4_tools()

    out_vrom = args.output_flag or (Path(args.output) if args.output else None)
    if not args.inspect and not out_vrom and not args.output_dir:
        raise SystemExit("Specify an output .vrom (positional or -o/--output-vrom) or --output-dir")

    with tempfile.TemporaryDirectory(prefix="nb-repack-") as tmp:
        work = Path(tmp)
        sys_img, ven_img = gather_input_images(args, work)

        if args.inspect:
            inspect_rom(sys_img, ven_img, work)
            return

        if not overlay_ready(args.overlay_dir):
            log("Overlay binaries missing; attempting automatic NDK build...")
            build_hals_and_overlay(args.sdk, args.overlay_dir)

        meta = detect_rom_metadata(sys_img, ven_img, work)
        android_ver = args.android_version or str(meta["android_version"])
        api_level = args.api_level or int(meta["api_level"])  # type: ignore[arg-type]
        abis = args.abis or list(meta["abis"])  # type: ignore[arg-type]
        display_name = args.name or f"NestBox Custom ROM (Android {android_ver})"

        if not meta["is_system_as_root"]:
            log("Warning: /system/bin/init not found in system.img (expected system-as-root Waydroid image)")

        overlays = [args.overlay_dir, *args.extra_overlay]
        sys_pad = max(32, sum(dir_size_mb(ov / "system") for ov in overlays) * 2 + 32)
        log(f"Expanding and injecting overlay into system.img (+{sys_pad} MiB)")
        expand_ext4(sys_img, sys_pad)
        for ov in overlays:
            debugfs_write_tree(sys_img, ov / "system", guest_prefix="system")
        sys_props = parse_prop_overrides(args.system_prop)
        if sys_props:
            patch_build_prop(sys_img, "system/build.prop", sys_props, work)
        run(["e2fsck", "-fy", str(sys_img)])

        if ven_img and ven_img.is_file():
            ven_pad = max(32, sum(dir_size_mb(ov / "vendor") for ov in overlays) * 2 + 32)
            log(f"Expanding and injecting drivers/HALs into vendor.img (+{ven_pad} MiB)")
            expand_ext4(ven_img, ven_pad)
            for ov in overlays:
                debugfs_write_tree(ven_img, ov / "vendor", guest_prefix="")
            ven_props = dict(DEFAULT_VENDOR_PROPS)
            ven_props.update(parse_prop_overrides(args.vendor_prop))
            patch_build_prop(ven_img, "build.prop", ven_props, work)
            run(["e2fsck", "-fy", str(ven_img)])
        else:
            log("Warning: no vendor.img supplied; skipping vendor HAL injection")

        if args.output_dir:
            args.output_dir.mkdir(parents=True, exist_ok=True)
            shutil.copy2(sys_img, args.output_dir / "system.img")
            if ven_img and ven_img.is_file():
                shutil.copy2(ven_img, args.output_dir / "vendor.img")
            log(f"Saved raw patched images to {args.output_dir}")

        if out_vrom:
            out_vrom.parent.mkdir(parents=True, exist_ok=True)
            cmd = [
                sys.executable, str(PACKAGE_VROM),
                str(sys_img.parent), str(out_vrom),
                "--kind", "waydroid",
                "--name", display_name,
                "--android-version", android_ver,
                "--api-level", str(api_level),
                "--abis", *abis,
                "--description", args.description,
            ]
            if not args.no_deflate:
                cmd.append("--deflate")
            run(cmd)
            log(f"Successfully built {out_vrom} (Android {android_ver}, API {api_level}, ABIs: {', '.join(abis)})")


if __name__ == "__main__":
    main()
