#!/usr/bin/env bash
# Compare the camera stack of two Pixel OTAs (e.g. shiba = Pixel 8, husky = Pixel 8 Pro).
# Usage: compare_camera_vendor.sh <shiba OTA url|zip> <husky OTA url|zip> [workdir]
# Use full OTAs from the same monthly build so the only differences are device-specific.
set -euo pipefail

A_SRC="$1"; B_SRC="$2"; WORK="${3:-./camera-diff-work}"
TOOLS="$(cd "$(dirname "$0")" && pwd)"
DUMPER="${DUMPER:-$TOOLS/venv/bin/payload_dumper}"
PARTS="${PARTS:-vendor,vendor_dlkm}"
mkdir -p "$WORK"

fetch_and_extract() {   # $1 = label, $2 = url or local zip
  local label="$1" src="$2" d="$WORK/$1"
  mkdir -p "$d"
  if [[ "$src" == http* ]]; then
    [[ -s "$d/ota.zip" ]] || curl -fL --retry 3 -C - -o "$d/ota.zip" "$src"
  else
    [[ -s "$d/ota.zip" ]] || cp "$src" "$d/ota.zip"
  fi
  [[ -s "$d/payload.bin" ]] || unzip -o -j "$d/ota.zip" payload.bin -d "$d"
  [[ -s "$d/img/vendor.img" ]] || "$DUMPER" --partitions "$PARTS" --out "$d/img" "$d/payload.bin"
  for img in "$d"/img/*.img; do
    local name; name="$(basename "$img" .img)"
    rm -rf "$d/fs/$name"; mkdir -p "$d/fs/$name"
    if file -b "$img" | grep -q 'ext[234]'; then
      # Pixel 8 vendor partitions are ext4: copy out with debugfs (no mount, no root)
      debugfs -R "rdump / $d/fs/$name" "$img" >/dev/null 2>&1
    else
      fsck.erofs --extract="$d/fs/$name" --no-preserve "$img" >/dev/null
    fi
  done
}

hash_camera_files() {   # $1 = label -> writes sorted "sha  relpath"
  local d="$WORK/$1/fs"
  (cd "$d" && find . -type f \
     \( -ipath '*camera*' -o -ipath '*lyric*' -o -ipath '*sensor*' -o -ipath '*gcam*' \
        -o -ipath '*isocell*' -o -ipath '*gnk*' -o -ipath '*tuning*' -o -ipath '*hdrplus*' \) \
     -print0 | xargs -0 -r sha256sum | sed 's#  \./#  #' | sort -k2) > "$WORK/$1.camera.sha256"
}

fetch_and_extract shiba "$A_SRC"
fetch_and_extract husky "$B_SRC"
hash_camera_files shiba
hash_camera_files husky

R="$WORK/report.txt"
{
  echo "== Camera-related files: only in shiba (Pixel 8) =="
  join -1 2 -2 2 -v1 <(sort -k2 "$WORK/shiba.camera.sha256") <(sort -k2 "$WORK/husky.camera.sha256") | awk '{print $1}'
  echo; echo "== Camera-related files: only in husky (Pixel 8 Pro) =="
  join -1 2 -2 2 -v2 <(sort -k2 "$WORK/shiba.camera.sha256") <(sort -k2 "$WORK/husky.camera.sha256") | awk '{print $1}'
  echo; echo "== Same path, different content =="
  join -1 2 -2 2 <(sort -k2 "$WORK/shiba.camera.sha256") <(sort -k2 "$WORK/husky.camera.sha256") | awk '$2!=$3{print $1}'
  echo; echo "== Same path, identical =="
  join -1 2 -2 2 <(sort -k2 "$WORK/shiba.camera.sha256") <(sort -k2 "$WORK/husky.camera.sha256") | awk '$2==$3{c++} END{print c+0 " files"}'

  # Strings that usually mark full-resolution / remosaic support or device gating
  PAT='8160|6144|8192|MaximumResolution|MAXIMUM_RESOLUTION|ULTRA_HIGH|ultra_high|remosaic|Remosaic|unbinned|full_res|fullres|high_res|HighRes|50mp|50MP|pixel_mode|PixelMode|husky|shiba|zuma'
  for dev in shiba husky; do
    echo; echo "== $dev: files containing full-res / gating strings =="
    while read -r _ rel; do
      f="$WORK/$dev/fs/$rel"
      hits="$(strings -n 5 "$f" 2>/dev/null | grep -oE "$PAT" | sort | uniq -c | sort -rn | head -12 | awk '{printf "%s(%s) ", $2, $1}' || true)"
      [[ -n "$hits" ]] && echo "$rel :: $hits"
    done < "$WORK/$dev.camera.sha256"
  done
} > "$R"

echo "Report: $R"
