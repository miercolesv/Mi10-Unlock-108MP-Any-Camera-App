#!/usr/bin/env bash
# Builds the Magisk module zip (and optionally RAW Probe).
#   ANDROID_NDK_HOME=/path/to/ndk ./build.sh            -> out/Mi10_QCFA_shim_<version>.zip
#   ANDROID_NDK_HOME=/path/to/ndk ./build.sh rawprobe   -> also out/RawProbe.apk
set -euo pipefail
cd "$(dirname "$0")"
./shim/build.sh
VER=$(sed -n 's/^version=//p' module/module.prop)
STAGE=out/module; rm -rf "$STAGE"; mkdir -p "$STAGE/bin"
cp -r module/. "$STAGE/"; cp out/qcfa_shim.so "$STAGE/bin/"
ZIP="$PWD/out/Mi10_QCFA_shim_${VER}.zip"; rm -f "$ZIP"
(cd "$STAGE" && zip -qr "$ZIP" .)
echo "built $ZIP"
if [ "${1:-}" = rawprobe ]; then
  ./rawprobe/fetch_deps.sh
  ./rawprobe/build.sh
  cp rawprobe/out/RawProbe.apk out/
  echo "built out/RawProbe.apk"
fi
