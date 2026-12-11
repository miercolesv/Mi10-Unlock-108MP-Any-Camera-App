#!/usr/bin/env python3
"""Turn a RAW Probe .raw16 + .txt pair into a DNG (for Lightroom/RawTherapee/darktable) and a quick JPEG preview.

Usage: raw16_convert.py <file.raw16> <file.txt> <out_prefix>
"""
import re
import sys
from fractions import Fraction

import cv2
import numpy as np
import tifffile


def parse_meta(path):
    m = {}
    for line in open(path, encoding="utf-8"):
        if "=" in line:
            k, v = line.split("=", 1)
            m[k.strip()] = v.strip()
    return m


def fracs(s):
    """'[97/128, -17/128, ...]' or 'ColorSpaceTransform([..],[..],[..])' -> list of Fractions."""
    return [Fraction(x) for x in re.findall(r"-?\d+/\d+|-?\d+(?:\.\d+)?", s)]


def srational(vals):
    out = []
    for f in vals:
        f = Fraction(f).limit_denominator(10000)
        out += [f.numerator, f.denominator]
    return out


def main(raw_path, meta_path, prefix):
    meta = parse_meta(meta_path)
    w, h = int(meta["width"]), int(meta["height"])
    cfa = int(meta["cfa"].split()[0])                      # 0=RGGB 1=GRBG 2=GBRG 3=BGGR
    white = int(meta["whiteLevel"])
    black = int(re.findall(r"\d+", meta["blackLevelPattern"])[0])
    neutral = fracs(meta["neutralColorPoint"])[:3]
    cm1 = fracs(meta["colorTransform1"])[:9]
    fm1 = fracs(meta["forwardMatrix1"])[:9]

    raw = np.fromfile(raw_path, dtype="<u2", count=w * h).reshape(h, w)

    # ---- DNG (CFA, uncompressed). CFAPattern uses 0=R 1=G 2=B.
    pattern = {0: [0, 1, 1, 2], 1: [1, 0, 2, 1], 2: [1, 2, 0, 1], 3: [2, 1, 1, 0]}[cfa]
    extratags = [
        (33421, "H", 2, (2, 2), True),                      # CFARepeatPatternDim
        (33422, "B", 4, pattern, True),                     # CFAPattern
        (50706, "B", 4, (1, 4, 0, 0), True),                # DNGVersion
        (50707, "B", 4, (1, 1, 0, 0), True),                # DNGBackwardVersion
        (50708, "s", 0, "Xiaomi Mi 10 (RAW Probe)", True),  # UniqueCameraModel
        (50714, "H", 1, black, True),                       # BlackLevel
        (50717, "H", 1, white, True),                       # WhiteLevel
        (50721, "2i", 9, srational(cm1), True),             # ColorMatrix1 (XYZ -> camera)
        (50728, "2I", 3, srational(neutral), True),         # AsShotNeutral
        (50778, "H", 1, 21, True),                          # CalibrationIlluminant1 = D65 (assumed)
        (50964, "2i", 9, srational(fm1), True),             # ForwardMatrix1
    ]
    tifffile.imwrite(prefix + ".dng", raw, photometric=32803, compression=None,
                     metadata=None, extratags=extratags, subfiletype=0)

    # ---- quick JPEG preview: black/white level, white balance, demosaic, gamma
    norm = np.clip((raw.astype(np.float32) - black) / (white - black), 0, 1)
    gains = [1 / float(neutral[0]), 1.0, 1 / float(neutral[2])]     # R, G, B
    mask_r = np.zeros_like(norm, bool); mask_b = np.zeros_like(norm, bool)
    rpos = {0: (0, 0), 1: (0, 1), 2: (1, 0), 3: (1, 1)}[cfa]
    bpos = {0: (1, 1), 1: (1, 0), 2: (0, 1), 3: (0, 0)}[cfa]
    mask_r[rpos[0]::2, rpos[1]::2] = True
    mask_b[bpos[0]::2, bpos[1]::2] = True
    norm[mask_r] *= gains[0]
    norm[mask_b] *= gains[2]
    mosaic = (np.clip(norm, 0, 1) * 65535).astype(np.uint16)
    # OpenCV names Bayer patterns by the 2x2 block starting at row 1, col 1
    code = {0: cv2.COLOR_BayerBG2RGB, 1: cv2.COLOR_BayerGB2RGB, 2: cv2.COLOR_BayerGR2RGB, 3: cv2.COLOR_BayerRG2RGB}[cfa]
    rgb = cv2.cvtColor(mosaic, code).astype(np.float32) / 65535
    rgb = np.clip(rgb * (0.5 / max(np.percentile(rgb, 50), 1e-3)) * 0.35, 0, 1) ** (1 / 2.2)   # rough exposure
    out = (rgb * 255).astype(np.uint8)
    cv2.imwrite(prefix + "_preview.jpg", cv2.cvtColor(out, cv2.COLOR_RGB2BGR), [cv2.IMWRITE_JPEG_QUALITY, 92])
    small = cv2.resize(out, (w // 6, h // 6), interpolation=cv2.INTER_AREA)
    cv2.imwrite(prefix + "_small.jpg", cv2.cvtColor(small, cv2.COLOR_RGB2BGR), [cv2.IMWRITE_JPEG_QUALITY, 88])
    print(f"{w}x{h} cfa={cfa} black={black} white={white} gains R{gains[0]:.3f} B{gains[2]:.3f} -> {prefix}.dng, {prefix}_preview.jpg")


if __name__ == "__main__":
    main(*sys.argv[1:4])
