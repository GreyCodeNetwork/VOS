#!/usr/bin/env python3
"""Customizes and repacks a Waydroid .vrom image offline (no 300 GB AOSP tree needed).

Injects NestBox's guest HAL daemons (nestbox-hwd, nestbox-rild), static RRO
framework overlay (NestboxFrameworkOverlay.apk), VINTF fragments, permissions,
and telephony/container properties directly into system.img and vendor.img, then
repackages them as a signed-checksum .vrom via package_vrom.py.

Usage:
    python3 custom-rom/repack_vrom.py <input.vrom> <output.vrom> [--overlay-dir app/src/main/assets/guest/common]
"""

import argparse
import os
import shutil
import subprocess
import tempfile
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
DEFAULT_OVERLAY = ROOT / "app/src/main/assets/guest/common"
PACKAGE_VROM = ROOT / "third_party/wayondroid/rom/package_vrom.py"


def run(cmd: list[str], input_text: str | None = None) -> None:
    subprocess.run(cmd, input=input_text, text=input_text is not None, check=True)


def expand_ext4(img: Path, extra_mb: int = 32) -> None:
    run(["e2fsck", "-fy", str(img)])
    size_mb = (img.stat().st_size // (1024 * 1024)) + extra_mb
    run(["resize2fs", str(img), f"{size_mb}M"])


def debugfs_write_tree(img: Path, src_dir: Path, guest_prefix: str = "") -> None:
    if not src_dir.is_dir():
        return
    cmds: list[str] = []
    created_dirs: set[str] = set()

    def ensure_dir(rel_dir: str) -> None:
        if not rel_dir or rel_dir in created_dirs:
            return
        parent = rel_dir.rsplit("/", 1)[0] if "/" in rel_dir else ""
        if parent:
            ensure_dir(parent)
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
            cmds.append(f"rm {guest_file}")
            cmds.append(f"write {local_file} {guest_file}")
            cmds.append(f"sif {guest_file} mode {mode}")

    if cmds:
        run(["debugfs", "-w", str(img)], input_text="\n".join(cmds) + "\n")


def patch_vendor_prop(vendor_img: Path, work: Path) -> None:
    prop_local = work / "vendor_build.prop"
    subprocess.run(["debugfs", "-R", f"dump build.prop {prop_local}", str(vendor_img)], check=False)
    text = prop_local.read_text(encoding="utf-8") if prop_local.is_file() else ""
    updates = {
        "ro.radio.noril": "no",
        "telephony.lteOnGsmDevice": "1",
        "sys.use_memfd": "true",
    }
    lines = [ln for ln in text.splitlines() if ln.split("=", 1)[0] not in updates]
    for k, v in updates.items():
        lines.append(f"{k}={v}")
    prop_local.write_text("\n".join(lines) + "\n", encoding="utf-8")
    run(
        ["debugfs", "-w", str(vendor_img)],
        input_text=f"rm build.prop\nwrite {prop_local} build.prop\nsif build.prop mode 0100644\n",
    )


def main() -> None:
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("input_vrom", type=Path, help="Input Waydroid .vrom file")
    p.add_argument("output_vrom", type=Path, help="Output customized .vrom file")
    p.add_argument("--overlay-dir", type=Path, default=DEFAULT_OVERLAY)
    p.add_argument("--name", default="NestBox Custom ROM (Android 13)")
    p.add_argument("--delete-input", action="store_true", help="Delete input_vrom after extracting images (saves disk in CI)")
    args = p.parse_args()

    for tool in ("e2fsck", "resize2fs", "debugfs"):
        if not shutil.which(tool):
            raise SystemExit(f"Missing required ext4 tool: {tool}")

    with tempfile.TemporaryDirectory(prefix="nb-repack-") as tmp:
        work = Path(tmp)
        imgs = work / "images"
        imgs.mkdir()
        with zipfile.ZipFile(args.input_vrom) as zf:
            for name in ("system.img", "vendor.img"):
                if name in zf.namelist():
                    zf.extract(name, imgs)
        if args.delete_input:
            args.input_vrom.unlink(missing_ok=True)

        sys_img = imgs / "system.img"
        ven_img = imgs / "vendor.img"
        if not sys_img.is_file():
            raise SystemExit("Input .vrom has no system.img")

        expand_ext4(sys_img, 32)
        # system.img is system-as-root, so files under overlay/system/ land in /system/
        debugfs_write_tree(sys_img, args.overlay_dir / "system", guest_prefix="system")
        run(["e2fsck", "-fy", str(sys_img)])

        if ven_img.is_file():
            expand_ext4(ven_img, 32)
            # vendor.img root maps to /vendor/
            debugfs_write_tree(ven_img, args.overlay_dir / "vendor", guest_prefix="")
            patch_vendor_prop(ven_img, work)
            run(["e2fsck", "-fy", str(ven_img)])

        run([
            "python3", str(PACKAGE_VROM), str(imgs), str(args.output_vrom),
            "--kind", "waydroid",
            "--name", args.name,
            "--android-version", "13",
            "--api-level", "33",
            "--abis", "arm64-v8a",
            "--description", "Customized Waydroid LineageOS 20 ROM with NestBox RIL, RRO framework overlay, and hardware bridge",
            "--deflate",
        ])


if __name__ == "__main__":
    main()
