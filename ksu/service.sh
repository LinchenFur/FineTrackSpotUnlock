#!/system/bin/sh
MODDIR=${0%/*}
APK="$MODDIR/FineTrackSpotUnlock.apk"
TARGET_VCODE=8

(
    until [ "$(getprop sys.boot_completed)" = "1" ]; do
        sleep 2
    done
    sleep 2

    # Install or update the bundled LSPosed module APK when needed.
    CUR_VCODE=$(dumpsys package dev.local.spotunlock 2>/dev/null | sed -n 's/.*versionCode=\([0-9]*\).*/\1/p' | head -n 1)
    if [ -z "$CUR_VCODE" ] || [ "$CUR_VCODE" -lt "$TARGET_VCODE" ] 2>/dev/null; then
        pm install -r "$APK" >/dev/null 2>&1 || :
    fi

    # Self-heal UWB regions.conf SELinux context if overlay stripped vendor_configs_file.
    SRC="/data/adb/modules/BypassRegionalPixel/vendor/etc/uwb/regions.conf"
    DST="/vendor/etc/uwb/regions.conf"
    if [ -f "$SRC" ] && ! ls -Z "$DST" 2>/dev/null | grep -q "vendor_configs_file"; then
        chcon u:object_r:vendor_configs_file:s0 "$SRC" 2>/dev/null || :
        HAL_PID=$(pidof android.hardware.qorvo.uwb-service 2>/dev/null)
        if [ -n "$HAL_PID" ]; then
            nsenter -t "$HAL_PID" -m -- mount -o bind "$SRC" "$DST" 2>/dev/null || :
        fi
    fi

    if dumpsys uwb 2>/dev/null | grep -q "settings_toggle=true" && cmd uwb status 2>/dev/null | grep -q "disabled"; then
        cmd uwb enable-uwb >/dev/null 2>&1 || :
    fi
) &
