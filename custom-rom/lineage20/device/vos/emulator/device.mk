# VOS Custom ROM Device Configuration (LineageOS 20 / Android 13)

$(call inherit-product, device/waydroid/waydroid/device.mk)
$(call inherit-product, $(SRC_TARGET_DIR)/product/core_64_bit_only.mk)

PRODUCT_NAME := lineage_vos_arm64
PRODUCT_DEVICE := emulator
PRODUCT_BRAND := VOS
PRODUCT_MODEL := VOS Virtual Device
PRODUCT_MANUFACTURER := VOS

# Framework resource overlays enabling Telephony/SIM, Wi-Fi, GNSS, Camera & Sensors
DEVICE_PACKAGE_OVERLAYS += device/vos/emulator/overlay

# VOS Hardware Bridge HAL services & daemon
PRODUCT_PACKAGES += \
    android.hardware.gnss-service.vos \
    android.hardware.camera.provider-service.vos \
    android.hardware.radio-service.vos \
    android.hardware.wifi-service.vos \
    android.hardware.sensors-service.vos \
    android.hardware.bluetooth-service.vos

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

# Container properties tuned for VOS rootless engine (memfd + 64-bit zygote + hardware flags)
PRODUCT_PROPERTY_OVERRIDES += \
    ro.zygote=zygote64 \
    sys.use_memfd=true \
    ro.radio.noril=no \
    telephony.lteOnGsmDevice=1 \
    persist.sys.fflag.override.settings_fuse=false
