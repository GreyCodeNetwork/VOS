# NestBox Custom ROM BoardConfig (LineageOS 20 / Android 13, 64-bit only)
# Inherits Waydroid's container setup, forcing arm64-only so 32-bit mediaserver/HALs
# are never built (modern host SoCs like Snapdragon 7s Gen 3 have no AArch32).

include device/waydroid/waydroid/BoardConfig.mk

TARGET_ARCH := arm64
TARGET_ARCH_VARIANT := armv8-a
TARGET_CPU_ABI := arm64-v8a
TARGET_CPU_VARIANT := generic

# Strictly 64-bit only (no 32-bit secondary zygote)
TARGET_2ND_ARCH :=
TARGET_2ND_ARCH_VARIANT :=
TARGET_2ND_CPU_ABI :=
TARGET_2ND_CPU_VARIANT :=
TARGET_SUPPORTS_32_BIT_APPS := false
TARGET_SUPPORTS_64_BIT_APPS := true

# Flattened APEXes required by tawcroot rootless runtime (no loop/dm-verity)
OVERRIDE_TARGET_FLATTEN_APEX := true

# Custom VINTF device manifest including NestBox HALs (GNSS, Camera, Radio/SIM, Wi-Fi, Sensors)
DEVICE_MANIFEST_FILE += device/nestbox/emulator/manifest_nestbox.xml
