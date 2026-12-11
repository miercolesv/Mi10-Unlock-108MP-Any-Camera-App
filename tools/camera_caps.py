#!/usr/bin/env python3
"""Pull the full-resolution related keys out of `adb shell dumpsys media.camera` output.

Usage:
  adb shell dumpsys media.camera > shiba.txt     # no root needed
  python3 camera_caps.py shiba.txt [husky.txt]

With two files it also prints the keys that differ per camera id.
"""
import re
import sys

KEYS = (
    "android.request.availableCapabilities",
    "android.scaler.availableStreamConfigurationsMaximumResolution",
    "android.scaler.availableStreamConfigurations",
    "android.sensor.info.pixelArraySize",
    "android.sensor.info.pixelArraySizeMaximumResolution",
    "android.sensor.info.activeArraySizeMaximumResolution",
    "android.sensor.info.binningFactor",
    "android.sensor.availablePixelModes",
    "android.sensor.info.physicalSize",
)
VENDOR = re.compile(r"((?:com\.google|org\.codeaurora|com\.qti|com\.xiaomi|xiaomi|com\.mediatek|samsung)\.[\w.]+)", re.I)
INTERESTING_VENDOR = re.compile(r"res|remosaic|binn|pixel.?mode|mp\b|sensor.?mode|highres|full|qcfa|quadra|stream.?config|dimension|size", re.I)


def parse(path):
    cams, cur, key = {}, None, None
    with open(path, errors="replace") as fh:
        for line in fh:
            m = re.search(
                r"Camera ID:\s*([\w.-]+)"
                r"|device@[\d.]+/[\w-]+/([\w.-]+)"          # == Camera HAL device device@1.1/internal/0 (v3.7) ...
                r"|== Camera device ([\w.-]+)"
                r"|Device ([\w.-]+) static information"
                r"|[Pp]hysical camera ([\w.-]+)",
                line)
            if m and ("static" in line.lower() or "camera id" in line.lower() or "physical" in line.lower() or "==" in line):
                cur = next(g for g in m.groups() if g)
                cams.setdefault(cur, {})
                key = None
                continue
            if cur is None:
                continue
            k = re.search(r"(android\.[\w.]+|(?:com\.google|org\.codeaurora|com\.qti|com\.xiaomi|xiaomi|com\.mediatek|samsung)\.[\w.]+)\s*\(", line)
            if k:
                key = k.group(1)
                cams[cur].setdefault(key, "")
                continue
            if key and line.strip().startswith("["):
                cams[cur][key] += line.strip() + " "
    return cams


def big_configs(v, min_w=4100):
    """Return stream-config entries wider than the 12.5MP binned size (e.g. 8160x6144)."""
    out = []
    for entry in re.findall(r"\[([^\]]*)\]", v):
        nums = re.findall(r"\d+", entry)
        if len(nums) >= 3 and int(nums[1]) >= min_w:
            out.append("[" + entry.strip() + "]")
    return out


def largest(v):
    """Largest WxH (by pixel count) in a stream-config style list."""
    best = None
    for entry in re.findall(r"\[([^\]]*)\]", v):
        nums = [int(x) for x in re.findall(r"\d+", entry)]
        for i in range(len(nums) - 1):
            w, h = nums[i], nums[i + 1]
            if 640 <= w <= 20000 and 480 <= h <= 20000 and (best is None or w * h > best[0] * best[1]):
                best = (w, h)
    return f"{best[0]}x{best[1]} ({best[0] * best[1] / 1e6:.1f} MP)" if best else "n/a"


def summarize(cams, label):
    print(f"#### {label}")
    for cid, kv in cams.items():
        print(f"-- camera {cid}")
        for k in KEYS:
            if k in kv:
                v = kv[k]
                print(f"   {k}: {v[:300]}{'...' if len(v) > 300 else ''}")
        for k, v in kv.items():
            if "StreamConfigurations" in k:
                big = big_configs(v)
                print(f"   >4K-wide entries in {k}: {' '.join(sorted(set(big))) if big else 'none'}")
                print(f"   largest in {k}: {largest(v)}")
        caps = kv.get("android.request.availableCapabilities", "")
        uhr = "YES" if re.search(r"\b16\b|ULTRA_HIGH", caps) else "no"
        print(f"   ULTRA_HIGH_RESOLUTION_SENSOR (cap 16): {uhr}")
        vend = [k for k in kv if VENDOR.match(k) and INTERESTING_VENDOR.search(k)]
        for k in sorted(vend):
            print(f"   {k}: {kv[k][:200]}")


def main():
    files = sys.argv[1:]
    if not files:
        sys.exit(__doc__)
    parsed = [parse(f) for f in files]
    for f, c in zip(files, parsed):
        summarize(c, f)
    if len(parsed) == 2:
        a, b = parsed
        print("#### Differences (key present or valued differently), by camera id")
        for cid in sorted(set(a) & set(b)):
            for k in sorted(set(a[cid]) | set(b[cid])):
                if a[cid].get(k) != b[cid].get(k):
                    print(f"-- cam {cid} {k}\n   A: {a[cid].get(k, '<absent>')[:200]}\n   B: {b[cid].get(k, '<absent>')[:200]}")


if __name__ == "__main__":
    main()
