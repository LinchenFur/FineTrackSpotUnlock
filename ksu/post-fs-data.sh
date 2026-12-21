#!/system/bin/sh
# Fix SELinux context on BypassRegionalPixel UWB config before hybrid_mount creates the overlay.
UWB_DIR="/data/adb/modules/BypassRegionalPixel/vendor/etc/uwb"
if [ -d "$UWB_DIR" ]; then
    chcon -R u:object_r:vendor_configs_file:s0 "$UWB_DIR" 2>/dev/null || :
fi
