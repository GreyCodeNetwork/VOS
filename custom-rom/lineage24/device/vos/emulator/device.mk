# VOS Custom ROM Device Configuration (LineageOS 24.0 / Android 17, API 37, arm64-only)

$(call inherit-product, device/waydroid/waydroid/device.mk)
$(call inherit-product, $(SRC_TARGET_DIR)/product/core_64_bit_only.mk)

PRODUCT_NAME := lineage_vos_arm64
PRODUCT_DEVICE := emulator
PRODUCT_BRAND := VOS
PRODUCT_MODEL := VOS Virtual Device
PRODUCT_MANUFACTURER := VOS

# Static RRO overlays (Telephony/SIM, voice/SMS, show SIMs in Settings) + VOS HALs & bridge
PRODUCT_COPY_FILES += \
    device/vos/emulator/prebuilt/VosFrameworkOverlay.apk:$(TARGET_COPY_OUT_SYSTEM)/product/overlay/VosFrameworkOverlay.apk \
    device/vos/emulator/prebuilt/VosSettingsOverlay.apk:$(TARGET_COPY_OUT_SYSTEM)/product/overlay/VosSettingsOverlay.apk \
    device/vos/emulator/prebuilt/VosBridge.apk:$(TARGET_COPY_OUT_SYSTEM)/app/VosBridge/VosBridge.apk \
    device/vos/emulator/prebuilt/vos-clip.jar:$(TARGET_COPY_OUT_SYSTEM)/framework/vos-clip.jar \
    device/vos/emulator/prebuilt/vos-camera:$(TARGET_COPY_OUT_SYSTEM)/bin/vos-camera \
    device/vos/emulator/prebuilt/vos-camera.rc:$(TARGET_COPY_OUT_SYSTEM)/etc/init/vos-camera.rc \
    device/vos/emulator/prebuilt/apns-conf.xml:$(TARGET_COPY_OUT_SYSTEM)/etc/apns-conf.xml \
    device/vos/emulator/prebuilt/media_profiles.xml:$(TARGET_COPY_OUT_SYSTEM)/etc/media_profiles.xml \
    device/vos/emulator/prebuilt/vos-hwd:$(TARGET_COPY_OUT_VENDOR)/bin/vos-hwd \
    device/vos/emulator/prebuilt/vos-rild-aidl:$(TARGET_COPY_OUT_VENDOR)/bin/vos-rild-aidl \
    device/vos/emulator/prebuilt/vos-gnss:$(TARGET_COPY_OUT_VENDOR)/bin/vos-gnss \
    device/vos/emulator/prebuilt/vos-sensors:$(TARGET_COPY_OUT_VENDOR)/bin/vos-sensors \
    device/vos/emulator/prebuilt/vos-supplicant:$(TARGET_COPY_OUT_VENDOR)/bin/vos-supplicant \
    device/vos/emulator/prebuilt/init.vos-hals.rc:$(TARGET_COPY_OUT_VENDOR)/etc/init/init.vos-hals.rc

# Hardware feature permissions exposed to PackageManager
PRODUCT_COPY_FILES += \
    frameworks/native/data/etc/android.hardware.location.gps.xml:$(TARGET_COPY_OUT_VENDOR)/etc/permissions/android.hardware.location.gps.xml \
    frameworks/native/data/etc/android.hardware.camera.xml:$(TARGET_COPY_OUT_VENDOR)/etc/permissions/android.hardware.camera.xml \
    frameworks/native/data/etc/android.hardware.camera.front.xml:$(TARGET_COPY_OUT_VENDOR)/etc/permissions/android.hardware.camera.front.xml \
    frameworks/native/data/etc/android.hardware.camera.autofocus.xml:$(TARGET_COPY_OUT_VENDOR)/etc/permissions/android.hardware.camera.autofocus.xml \
    frameworks/native/data/etc/android.hardware.wifi.xml:$(TARGET_COPY_OUT_VENDOR)/etc/permissions/android.hardware.wifi.xml \
    frameworks/native/data/etc/android.hardware.telephony.gsm.xml:$(TARGET_COPY_OUT_VENDOR)/etc/permissions/android.hardware.telephony.gsm.xml \
    frameworks/native/data/etc/android.hardware.sensor.accelerometer.xml:$(TARGET_COPY_OUT_VENDOR)/etc/permissions/android.hardware.sensor.accelerometer.xml \
    frameworks/native/data/etc/android.hardware.sensor.gyroscope.xml:$(TARGET_COPY_OUT_VENDOR)/etc/permissions/android.hardware.sensor.gyroscope.xml \
    frameworks/native/data/etc/android.hardware.sensor.compass.xml:$(TARGET_COPY_OUT_VENDOR)/etc/permissions/android.hardware.sensor.compass.xml \
    frameworks/native/data/etc/android.hardware.bluetooth.xml:$(TARGET_COPY_OUT_VENDOR)/etc/permissions/android.hardware.bluetooth.xml \
    frameworks/native/data/etc/android.hardware.bluetooth_le.xml:$(TARGET_COPY_OUT_VENDOR)/etc/permissions/android.hardware.bluetooth_le.xml

# Omit bloat and setup wizards (mirrors A16_SLIM in Catalog.kt)
PRODUCT_PACKAGES_REMOVE += \
    Seedvault DeviceDiagnostics EmergencyInfo ApertureLensLauncher Gallery2 Twelve \
    Etar Recorder Backgrounds DeviceAsWebcam QuickAccessWallet PhotoTable EasterEgg \
    LiveWallpapersPicker DynamicSystemInstallationService WaydroidUpdater LineageSetupWizard

# Container properties tuned for VOS rootless engine (memfd + 64-bit zygote + hardware flags)
PRODUCT_PROPERTY_OVERRIDES += \
    ro.zygote=zygote64 \
    sys.use_memfd=true \
    ro.radio.noril=no \
    telephony.lteOnGsmDevice=1 \
    persist.sys.fflag.override.settings_fuse=false
