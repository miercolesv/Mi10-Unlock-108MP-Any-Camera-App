#!/usr/bin/env python3
"""Cut a camera BLOB dump down to the JPEG inside it (everything up to the last FFD9 marker).
Usage: jpeg_trim.py in.jpg [out.jpg]   (default: in-place copy named *_trim.jpg)"""
import sys
src = sys.argv[1]
dst = sys.argv[2] if len(sys.argv) > 2 else src[:-4] + "_trim.jpg"
d = open(src, "rb").read()
end = d.rfind(b"\xff\xd9")
if end < 0:
    sys.exit("no JPEG end marker found")
open(dst, "wb").write(d[:end + 2])
print(f"{src}: {len(d)/1e6:.1f} MB -> {dst}: {(end+2)/1e6:.1f} MB")
