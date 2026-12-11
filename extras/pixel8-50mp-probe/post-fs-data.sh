#!/system/bin/sh
# Runs early at boot, before the camera HAL starts.
# Applies only the property set you saved with "probe.sh keep N" (empty by default).
MODDIR=${0%/*}
CONF="$MODDIR/keep.conf"
[ -s "$CONF" ] || exit 0
while IFS='=' read -r key val; do
  case "$key" in
    vendor.camera.debug.*) resetprop -n "$key" "$val" ;;
  esac
done < "$CONF"
