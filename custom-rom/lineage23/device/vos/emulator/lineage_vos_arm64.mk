$(call inherit-product, $(SRC_TARGET_DIR)/product/full_base.mk)
$(call inherit-product, vendor/lineage/config/common_full_phone.mk)
$(call inherit-product, device/vos/emulator/device.mk)

PRODUCT_NAME := lineage_vos_arm64
PRODUCT_DEVICE := emulator
