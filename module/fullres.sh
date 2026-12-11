#!/system/bin/sh
# Full-resolution readout switch for 108MP shots.
#   auto   = Xiaomi's thresholds: full resolution in good light, binning (correct colours) in the dark (default)
#   always = full resolution in any light (dark photos get a purple tint)
# Usage: su -c sh /data/adb/modules/mi10_qcfa_shim/fullres.sh [auto|always]   (no argument = show)
# Takes effect after the camera is reopened; kept across reboots.
DIR=$(cd "$(dirname "$0")" && pwd)
CONF="$DIR/fullres.conf"
P=persist.vendor.camera.quadCFA
apply() {
  if [ "$(cat "$CONF" 2>/dev/null)" = always ]; then
    resetprop $P.userDefined 1
    for k in aecGain luxIndex adrcGain shortGain; do resetprop $P.$k 10000; done
  else
    resetprop $P.userDefined 0
  fi
}
case "$1" in
  auto|always) echo "$1" > "$CONF"; apply
               killall android.hardware.camera.provider@2.4-service_64 2>/dev/null
               echo "full resolution: $1 (camera service restarted)" ;;
  boot) apply ;;
  "") echo "full resolution: $(cat "$CONF" 2>/dev/null || echo auto)" ;;
  *) echo "usage: fullres.sh [auto|always]"; exit 1 ;;
esac
