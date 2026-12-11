#!/usr/bin/env bash
# Packs this folder as a Magisk module zip: out/Pixel8_50MP_probe.zip
set -euo pipefail
cd "$(dirname "$0")"; mkdir -p ../../out
rm -f ../../out/Pixel8_50MP_probe.zip; zip -qr ../../out/Pixel8_50MP_probe.zip . -x build.sh
echo "built out/Pixel8_50MP_probe.zip"
