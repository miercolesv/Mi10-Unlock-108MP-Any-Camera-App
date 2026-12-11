#!/system/bin/sh
# Shared by customize.sh (install) and set.sh (runtime).
# gen_override <moddir>: overlay = original.txt minus the keys in settings.conf, plus settings.conf
gen_override() {
  _m="$1"
  _orig="$_m/original.txt"
  _set="$_m/settings.conf"
  _dst="$_m/system/vendor/etc/camera/camxoverridesettings.txt"
  mkdir -p "${_dst%/*}"
  # keys we manage: every key in settings.conf, plus the two this module has ever used
  _keys="exposeFullSizeForQCFA|maxRAWSizes"
  if [ -s "$_set" ]; then
    for k in $(grep -E '^[A-Za-z0-9_]+=' "$_set" | cut -d= -f1); do _keys="$_keys|$k"; done
  fi
  grep -v -E "^[[:space:]]*($_keys)[[:space:]]*=" "$_orig" > "$_dst"
  [ -n "$(tail -c1 "$_dst")" ] && echo >> "$_dst"
  if [ -s "$_set" ]; then
    echo "# added by mi10_108mp_qcfa module" >> "$_dst"
    grep -E '^[A-Za-z0-9_]+=' "$_set" >> "$_dst"
  fi
}
