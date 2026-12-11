#!/usr/bin/env bash
# Packs this folder as a Magisk module zip: out/Mi10_108MP_CamX_override.zip
set -euo pipefail
cd "$(dirname "$0")"; mkdir -p ../../out
rm -f ../../out/Mi10_108MP_CamX_override.zip; zip -qr ../../out/Mi10_108MP_CamX_override.zip . -x build.sh
echo "built out/Mi10_108MP_CamX_override.zip"
