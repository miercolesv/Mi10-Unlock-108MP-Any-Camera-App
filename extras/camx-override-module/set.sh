#!/system/bin/sh
# Change which CamX overrides this module adds, then reboot.
#   su -c sh /data/adb/modules/mi10_108mp_qcfa/set.sh                       # show current settings
#   su -c sh /data/adb/modules/mi10_108mp_qcfa/set.sh exposeFullSizeForQCFA=TRUE
#   su -c sh /data/adb/modules/mi10_108mp_qcfa/set.sh exposeFullSizeForQCFA=TRUE maxRAWSizes=19
#   su -c sh /data/adb/modules/mi10_108mp_qcfa/set.sh none                  # add nothing (stock file)
MODDIR=${0%/*}
. "$MODDIR/gen.sh"

if [ $# -eq 0 ]; then
  echo "Current settings ($MODDIR/settings.conf):"; cat "$MODDIR/settings.conf" 2>/dev/null || echo "(none)"
  exit 0
fi
[ "$(id -u)" = "0" ] || { echo "Run as root: su -c sh $0 $*"; exit 1; }

: > "$MODDIR/settings.conf"
if [ "$1" != "none" ]; then
  for kv in "$@"; do
    case "$kv" in
      *=*) echo "$kv" >> "$MODDIR/settings.conf" ;;
      *) echo "Skipping '$kv' (expected KEY=VALUE)" ;;
    esac
  done
fi

gen_override "$MODDIR"
DST="$MODDIR/system/vendor/etc/camera/camxoverridesettings.txt"
chmod 0644 "$DST"; chown 0:0 "$DST"
[ -s "$MODDIR/context" ] && chcon "$(cat "$MODDIR/context")" "$DST" 2>/dev/null

echo "Saved. Lines this module now adds:"; cat "$MODDIR/settings.conf"
echo "Reboot for the camera HAL to read them."
