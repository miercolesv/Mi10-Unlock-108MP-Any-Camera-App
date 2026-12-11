#!/system/bin/sh
# Builds the override at install time from THIS phone's own camxoverridesettings.txt.

SRC=/vendor/etc/camera/camxoverridesettings.txt
OLD=/data/adb/modules/$MODID
DEVICE="$(getprop ro.product.device)"
[ -n "$DEVICE" ] || DEVICE="$(getprop ro.product.vendor.device)"

case "$DEVICE" in
  umi|cmi) ui_print "- Detected $DEVICE (Mi 10 / Mi 10 Pro, 108MP HMX)" ;;
  *) abort "! This module is for the Mi 10 (umi) / Mi 10 Pro (cmi). This device: $DEVICE" ;;
esac

# Refuse to stack on top of another module that already overrides this file
for other in /data/adb/modules/*/system/vendor/etc/camera/camxoverridesettings.txt; do
  [ -f "$other" ] || continue
  case "$other" in "$OLD/"*) continue ;; esac
  abort "! Another module already overrides this file: $other  (disable it first)"
done

# Pristine original: reuse the saved one when updating (the live file is our overlay then)
if [ -s "$OLD/original.txt" ]; then
  cp "$OLD/original.txt" "$MODPATH/original.txt"
  ui_print "- Reusing saved original from previous install"
elif [ -f "$OLD/system/vendor/etc/camera/camxoverridesettings.txt" ]; then
  # v0.1 installed (no saved original): strip what v0.1 added from the live file
  grep -v -E '^[[:space:]]*(exposeFullSizeForQCFA|maxRAWSizes)[[:space:]]*=|^# added by mi10_108mp_qcfa' "$SRC" > "$MODPATH/original.txt"
  ui_print "- Rebuilt original from v0.1 install"
else
  [ -f "$SRC" ] || abort "! $SRC not found on this ROM"
  cp "$SRC" "$MODPATH/original.txt"
fi

# Keep the user's settings across updates; default = full size only, no maxRAWSizes
if [ -s "$OLD/settings.conf" ] && grep -q 'v0.2' "$OLD/module.prop" 2>/dev/null; then
  cp "$OLD/settings.conf" "$MODPATH/settings.conf"
else
  echo "exposeFullSizeForQCFA=TRUE" > "$MODPATH/settings.conf"
fi

. "$MODPATH/gen.sh"
gen_override "$MODPATH"
DST="$MODPATH/system/vendor/etc/camera/camxoverridesettings.txt"

CTX="$(ls -Z "$SRC" 2>/dev/null | awk '{print $1}')"
case "$CTX" in u:object_r:*) ;; *) CTX=u:object_r:vendor_configs_file:s0 ;; esac
echo "$CTX" > "$MODPATH/context"

set_perm_recursive "$MODPATH" 0 0 0755 0644
set_perm "$DST" 0 0 0644 "$CTX"
set_perm "$MODPATH/set.sh" 0 0 0755

ui_print "- Active settings:"
while read -r l; do ui_print "    $l"; done < "$MODPATH/settings.conf"
ui_print "- Change later with: su -c sh $OLD/set.sh KEY=VALUE ... (then reboot)"
