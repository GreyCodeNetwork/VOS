# VOS Custom ROM BoardConfig (LineageOS 24.0 / Android 17, 64-bit only)
# Inherits Waydroid's container setup, forcing arm64_only so 32-bit mediaserver/HALs
# are never built (modern host SoCs have no AArch32).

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

# 16 KB page-size ELF alignment for modern Android 16/17+ host kernels
TARGET_MAX_PAGE_SIZE_SUPPORTED := 16384

# Per-HAL VINTF device manifests (AIDL v4 Radio, GNSS, Camera, Wi-Fi, Sensors)
DEVICE_MANIFEST_FILE += \
    device/vos/emulator/vintf/vos-ril-aidl.xml \
    device/vos/emulator/vintf/vos-gnss.xml \
    device/vos/emulator/vintf/vos-camera.xml \
    device/vos/emulator/vintf/vos-wifi.xml \
    device/vos/emulator/vintf/vos-sensors.xml
