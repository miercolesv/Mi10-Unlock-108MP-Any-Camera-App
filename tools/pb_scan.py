#!/usr/bin/env python3
"""Schema-less protobuf scanner for Pixel camera HAL .binarypb configs.

  pb_scan.py find <value> [<value>...] -- <files...>   # where do these ints appear (path of field numbers)
  pb_scan.py shape <file>                              # field-path signature (counts), for diffing two devices

A length-delimited field is treated as a sub-message only if it parses cleanly and uses
plausible field numbers; otherwise it is raw bytes (float arrays, strings).
"""
import sys
from collections import Counter

MAX_FIELD = 5000


def varint(b, i):
    r = s = 0
    while True:
        if i >= len(b):
            raise ValueError
        c = b[i]; i += 1
        r |= (c & 0x7F) << s; s += 7
        if not c & 0x80:
            return r, i
        if s > 63:
            raise ValueError


def parse(b):
    out, i = [], 0
    while i < len(b):
        key, i = varint(b, i)
        fn, wt = key >> 3, key & 7
        if fn == 0 or fn > MAX_FIELD:
            raise ValueError
        if wt == 0:
            v, i = varint(b, i); out.append((fn, "v", v))
        elif wt == 1:
            if i + 8 > len(b): raise ValueError
            out.append((fn, "f64", b[i:i + 8])); i += 8
        elif wt == 5:
            if i + 4 > len(b): raise ValueError
            out.append((fn, "f32", b[i:i + 4])); i += 4
        elif wt == 2:
            n, i = varint(b, i)
            if i + n > len(b): raise ValueError
            out.append((fn, "len", b[i:i + n])); i += n
        else:
            raise ValueError
    return out


def walk(b, path=()):
    try:
        fields = parse(b)
    except ValueError:
        return
    for fn, kind, v in fields:
        p = path + (fn,)
        if kind == "len" and v:
            try:
                parse(v)
                yield p, "msg", None
                yield from walk(v, p)
                continue
            except ValueError:
                pass
            # packed varints?
            try:
                j, vals = 0, []
                while j < len(v):
                    x, j = varint(v, j); vals.append(x)
                for x in vals:
                    yield p, "pv", x
            except ValueError:
                pass
            yield p, "bytes", len(v)
        else:
            yield p, kind, v


def main():
    a = sys.argv[1:]
    if a and a[0] == "find":
        sep = a.index("--")
        targets = {int(x) for x in a[1:sep]}
        for f in a[sep + 1:]:
            data = open(f, "rb").read()
            hits = Counter((".".join(map(str, p)), v) for p, k, v in walk(data) if k in ("v", "pv") and v in targets)
            for (p, v), c in sorted(hits.items()):
                print(f"{f}\t{p}\t{v}\tx{c}")
    elif a and a[0] == "shape":
        data = open(a[1], "rb").read()
        c = Counter((".".join(map(str, p)), k) for p, k, _ in walk(data))
        for (p, k), n in sorted(c.items()):
            print(f"{p}\t{k}\t{n}")
    else:
        sys.exit(__doc__)


if __name__ == "__main__":
    main()
