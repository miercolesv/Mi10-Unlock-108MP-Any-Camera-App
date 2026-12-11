#!/usr/bin/env bash
# Builds the camera HAL shim (arm64) with the Android NDK.
#   ANDROID_NDK_HOME=/path/to/android-ndk-r27c ./shim/build.sh
# Output: out/qcfa_shim.so
set -euo pipefail
cd "$(dirname "$0")"
NDK="${ANDROID_NDK_HOME:-${ANDROID_NDK:-}}"
[ -n "$NDK" ] || { echo "Set ANDROID_NDK_HOME to an NDK (r27c tested)"; exit 1; }
CC="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android29-clang"
OUT=../out; mkdir -p "$OUT"
# Stub whose SONAME is the original HAL's new path: makes the original a DT_NEEDED dependency,
# so dlsym() on the shim (e.g. ChiEntry from com.qti.chi.override.so) resolves into it.
"$CC" -shared -fPIC -o "$OUT/libreal_stub.so" stub.c -Wl,-soname,/vendor/lib64/hw/camera.qcom.real.so
"$CC" -O2 -Wall -Wextra -fPIC -shared -o "$OUT/qcfa_shim.so" qcfa_shim.c \
  -L"$OUT" -lreal_stub -llog -ldl -Wl,-soname,qcfa_shim.so -Wl,--no-as-needed
rm -f "$OUT/libreal_stub.so"
echo "built $OUT/qcfa_shim.so"
