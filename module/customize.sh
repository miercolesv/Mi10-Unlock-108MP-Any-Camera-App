#!/system/bin/sh
SKIPUNZIP=0
DEVICE=$(getprop ro.product.device)
case "$DEVICE" in
  umi|cmi) ui_print "- Detected $DEVICE (Mi 10 / Mi 10 Pro)" ;;
  *) abort "! This module is for the Mi 10 (umi) / Mi 10 Pro (cmi). This device: $DEVICE" ;;
esac

# Same search order as hw_get_module(): variant keys, then /odm, /vendor
NAME=""; DIR=""
for v in "$(getprop ro.hardware.camera)" "$(getprop ro.hardware)" "$(getprop ro.product.board)" "$(getprop ro.board.platform)"; do
  [ -n "$v" ] || continue
  for d in /odm/lib64/hw /vendor/lib64/hw; do
    if [ -f "$d/camera.$v.so" ]; then NAME="camera.$v.so"; DIR="$d"; break 2; fi
  done
done
[ -n "$NAME" ] || abort "! No camera HAL module found in /odm/lib64/hw or /vendor/lib64/hw"
[ "$DIR" = "/vendor/lib64/hw" ] || abort "! Camera module is in $DIR; this module only handles /vendor"
[ "$NAME" = "camera.qcom.so" ] || abort "! This build expects camera.qcom.so (found $NAME)"
SRC="$DIR/$NAME"
ui_print "- Camera HAL module: $SRC"

if grep -q "qcfa_shim" "$SRC" 2>/dev/null; then
  PREV="/data/adb/modules/$MODID/system/vendor/lib64/hw/${NAME%.so}.real.so"
  if [ -f "$PREV" ] && ! grep -q "qcfa_shim" "$PREV"; then
    ui_print "- Updating: reusing the original saved by the installed version"
    SRC="$PREV"
  else
    abort "! $SRC is already a shim from another module. Disable it first."
  fi
fi
for m in /data/adb/modules/*; do
  [ "$m" = "/data/adb/modules/$MODID" ] && continue
  [ -f "$m/disable" ] && continue
  if [ -e "$m/system/vendor/lib64/hw/$NAME" ]; then abort "! Module $(basename $m) also replaces $NAME"; fi
done

OUT="$MODPATH/system/vendor/lib64/hw"
mkdir -p "$OUT"
cp -p "$SRC" "$OUT/${NAME%.so}.real.so" || abort "! Could not copy the original module"
cp "$MODPATH/bin/qcfa_shim.so" "$OUT/$NAME"
rm -rf "$MODPATH/bin"
CTX=$(ls -Z "$SRC" | awk '{print $1}')
[ -n "$CTX" ] || CTX=u:object_r:vendor_file:s0
set_perm_recursive "$MODPATH" 0 0 0755 0644
set_perm "$OUT/$NAME" 0 0 0644 "$CTX"
set_perm "$OUT/${NAME%.so}.real.so" 0 0 0644 "$CTX"
ui_print "- Installed: $NAME (shim) + ${NAME%.so}.real.so (original, $CTX)"
PREVCONF="/data/adb/modules/$MODID/fullres.conf"
[ -f "$PREVCONF" ] && cp "$PREVCONF" "$MODPATH/fullres.conf"
set_perm "$MODPATH/fullres.sh" 0 0 0755
ui_print "- Full resolution: $(cat "$MODPATH/fullres.conf" 2>/dev/null || echo auto)  (change: su -c sh /data/adb/modules/$MODID/fullres.sh auto|always)"
ui_print "- Reboot. Check: adb logcat -d | grep qcfa_shim"
ui_print "- If the camera stops working: disable this module in Magisk and reboot."
