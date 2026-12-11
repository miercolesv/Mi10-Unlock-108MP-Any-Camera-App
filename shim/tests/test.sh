#!/usr/bin/env bash
# Host tests for the shim (x86_64 Linux, gcc): builds AOSP libcamera_metadata, a fake vendor HAL
# module and a host copy of the shim, then checks metadata patching, ChiEntry forwarding,
# operating-mode switching and the JPEG blob header fix.
set -euo pipefail
cd "$(dirname "$0")"
W=build; mkdir -p "$W"
if [ ! -d "$W/system_media" ]; then
  git clone -q --depth 1 --filter=blob:none --sparse -b lineage-21.0 \
    https://github.com/LineageOS/android_system_media "$W/system_media"
  git -C "$W/system_media" sparse-checkout set camera private/camera
fi
SM="$W/system_media"
gcc -std=gnu11 -O1 -fPIC -shared -Iinc -I"$SM/camera/include" -I"$SM/private/camera/include" \
  -include sys/cdefs.h -include stdalign.h -include stddef.h \
  -o "$W/libcamera_metadata.so" "$SM/camera/src/camera_metadata.c"
gcc -fPIC -shared -I"$SM/camera/include" -Iinc -include sys/cdefs.h -o "$W/camera.test.real.so" fake_real.c \
  -L"$W" -lcamera_metadata -Wl,-rpath,'$ORIGIN' -Wl,-Bsymbolic -Wl,-soname,"$PWD/$W/camera.test.real.so"
gcc -D_GNU_SOURCE -fPIC -shared -Iinc -o "$W/camera.test.so" ../qcfa_shim.c -Wl,--no-as-needed "$PWD/$W/camera.test.real.so" -ldl -lpthread
gcc -I"$SM/camera/include" -Iinc -include sys/cdefs.h -o "$W/run" run.c -L"$W" -lcamera_metadata -ldl -Wl,-rpath,'$ORIGIN'
gcc -o "$W/chi" chi.c -ldl
gcc -o "$W/devtest" devtest.c -ldl
gcc -o "$W/blobtest" blobtest.c -ldl
cd "$W"
for t in run chi devtest blobtest; do echo "== $t"; LD_LIBRARY_PATH=. ./$t; done
