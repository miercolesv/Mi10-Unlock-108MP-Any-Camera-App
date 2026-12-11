#!/system/bin/sh
# Runs during install. Refuse anything that isn't a Pixel 8 (shiba).
DEVICE="$(getprop ro.product.device)"
if [ "$DEVICE" != "shiba" ]; then
  ui_print "! This module is for the Pixel 8 (shiba). This device is: $DEVICE"
  abort "! Aborting install."
fi
ui_print "- Pixel 8 (shiba) detected"
ui_print "- Nothing is applied at boot yet."
ui_print "- After reboot, run as root:"
ui_print "    sh /data/adb/modules/pixel8_50mp_probe/probe.sh test"
set_perm_recursive "$MODPATH" 0 0 0755 0644
set_perm "$MODPATH/probe.sh" 0 0 0755
set_perm "$MODPATH/post-fs-data.sh" 0 0 0755
