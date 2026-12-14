$(call inherit-product, $(SRC_TARGET_DIR)/product/full_base.mk)
$(call inherit-product, vendor/lineage/config/common_full_phone.mk)
$(call inherit-product, device/nestbox/emulator/device.mk)

PRODUCT_NAME := lineage_nestbox_arm64
PRODUCT_DEVICE := emulator
