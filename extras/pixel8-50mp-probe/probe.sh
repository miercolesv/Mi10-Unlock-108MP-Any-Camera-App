#!/system/bin/sh
# Pixel 8 (shiba) 50MP probe: tries the camera HAL's own debug switches and checks
# whether the main camera starts advertising full-resolution (8160x6144) output.
#
#   su -c sh /data/adb/modules/pixel8_50mp_probe/probe.sh test     # try every set, log results
#   su -c sh /data/adb/modules/pixel8_50mp_probe/probe.sh keep N   # apply set N now and at every boot
#   su -c sh /data/adb/modules/pixel8_50mp_probe/probe.sh reset    # remove everything, back to stock
#   su -c sh /data/adb/modules/pixel8_50mp_probe/probe.sh status   # show current values
#
# Properties are runtime only (resetprop); nothing on the system or vendor partition is changed.

MODDIR=${0%/*}
OUT=/sdcard/Download/pixel8_50mp_probe
LOG=$OUT/probe.log
P=vendor.camera.debug
ALL_KEYS="$P.enable_sensor_qbc_remosaic $P.enable_wide_remosaic $P.50mp_force_zsl $P.50mp_force_psl"
NSETS=7

# Each set is a space-separated list of key=value pairs.
# 50mp_force_zsl and 50mp_force_psl are never combined: the HAL rejects that.
set_def() {
  case "$1" in
    1) echo "$P.enable_sensor_qbc_remosaic=1" ;;
    2) echo "$P.enable_wide_remosaic=1" ;;
    3) echo "$P.enable_sensor_qbc_remosaic=1 $P.enable_wide_remosaic=1" ;;
    4) echo "$P.50mp_force_zsl=1" ;;
    5) echo "$P.50mp_force_psl=1" ;;
    6) echo "$P.enable_sensor_qbc_remosaic=1 $P.50mp_force_zsl=1" ;;
    7) echo "$P.enable_sensor_qbc_remosaic=1 $P.enable_wide_remosaic=1 $P.50mp_force_zsl=1" ;;
    *) return 1 ;;
  esac
}

say() { echo "$*"; echo "$*" >> "$LOG"; }

need_root() {
  [ "$(id -u)" = "0" ] || { echo "Run as root: su -c sh $0 $*"; exit 1; }
  command -v resetprop >/dev/null 2>&1 || { echo "resetprop not found (is Magisk installed?)"; exit 1; }
}

clear_props() {
  for k in $ALL_KEYS; do resetprop -d "$k" >/dev/null 2>&1; done
}

apply_set() {
  for kv in $(set_def "$1"); do
    resetprop -n "${kv%%=*}" "${kv#*=}"
  done
}

restart_camera() {
  # Kill the camera HAL provider(s) and cameraserver; init restarts both.
  for pid in $(ps -A -o PID,NAME 2>/dev/null | grep -iE 'camera[._-]?provider' | awk '{print $1}'); do
    kill -9 "$pid" 2>/dev/null
  done
  for pid in $(pidof cameraserver); do kill -9 "$pid" 2>/dev/null; done
  # Wait for the service to come back with cameras listed
  _w=0
  while [ $_w -lt 30 ]; do
    sleep 1; _w=$((_w + 1))
    _nc=$(dumpsys media.camera 2>/dev/null | grep -m1 -oE 'Number of camera devices: [0-9]+' | grep -oE '[0-9]+$')
    [ -n "$_nc" ] && [ "$_nc" -gt 0 ] && { sleep 2; return 0; }
  done
  return 1
}

check() {   # $1 = label, writes dump and prints a one-line verdict
  f="$OUT/dump_$1.txt"
  dumpsys media.camera > "$f" 2>&1
  ncam=$(grep -m1 -oE 'Number of camera devices: [0-9]+' "$f" | grep -oE '[0-9]+$')
  big=$(grep -cE '8160|6144' "$f")
  maxres=$(grep -c 'MaximumResolution' "$f")
  uhr=$(grep -c 'ULTRA_HIGH_RESOLUTION_SENSOR' "$f")
  verdict="no change"
  [ "$big" -gt 0 ] || [ "$maxres" -gt 0 ] || [ "$uhr" -gt 0 ] && verdict="*** FULL-RES EXPOSED ***"
  [ -z "$ncam" ] || [ "$ncam" = "0" ] && verdict="camera service broken"
  say "[$1] cameras=${ncam:-?} 8160/6144_hits=$big MaximumResolution_keys=$maxres ULTRA_HIGH_RES=$uhr -> $verdict"
}

case "$1" in
  test)
    need_root "$@"
    mkdir -p "$OUT"; : > "$LOG"
    say "Pixel 8 50MP probe - $(getprop ro.product.device) $(getprop ro.build.id) $(date)"
    clear_props; restart_camera || say "warning: camera service slow to restart"
    check baseline
    _set=1
    while [ $_set -le $NSETS ]; do
      clear_props; apply_set $_set
      say "--- set $_set: $(set_def $_set)"
      if restart_camera; then check "set$_set"; else say "[set$_set] camera service did not come back -> broken"; fi
      _set=$((_set + 1))
    done
    clear_props; restart_camera
    say "Done. Props cleared, camera back to stock. Dumps and log: $OUT"
    say "If a set says FULL-RES EXPOSED, keep it with: probe.sh keep N"
    ;;
  keep)
    need_root "$@"
    set_def "$2" >/dev/null || { echo "Usage: probe.sh keep 1..$NSETS"; exit 1; }
    set_def "$2" | tr ' ' '\n' > "$MODDIR/keep.conf"
    clear_props; apply_set "$2"; restart_camera
    echo "Set $2 applied now and saved for every boot:"; cat "$MODDIR/keep.conf"
    ;;
  reset)
    need_root "$@"
    rm -f "$MODDIR/keep.conf"; clear_props; restart_camera
    echo "All probe properties removed, camera restarted. Stock behaviour restored."
    ;;
  status)
    for k in $ALL_KEYS; do echo "$k=$(getprop "$k")"; done
    [ -s "$MODDIR/keep.conf" ] && { echo "Saved for boot:"; cat "$MODDIR/keep.conf"; } || echo "Nothing saved for boot."
    ;;
  *)
    sed -n '2,10p' "$0"
    ;;
esac
