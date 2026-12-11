#!/usr/bin/env python3
"""Map obfuscated la.<Holder>.<field> key fields in the decompiled MIUI camera to vendor tag names.

Usage: miuicam_keymap.py <jadx sources dir> <out.tsv>
Output columns: holder.field  type  tag(xiaomi variant)  tag(com.xiaomi variant)
"""
import os
import re
import sys

src = sys.argv[1]
la = os.path.join(src, "la")
supp = {}  # (cls, idx) -> (old, new)
case_re = re.compile(r"case (\d+):|default:")
for fn in os.listdir(la):
    text = open(os.path.join(la, fn), encoding="utf-8", errors="ignore").read()
    if "implements java.util.function.Supplier" not in text:
        continue
    cls = fn[:-5]
    blocks = re.split(r"\n\s*(case \d+:|default:)", text)
    # blocks: [pre, label, body, label, body...]
    maxidx = -1
    for i in range(1, len(blocks) - 1, 2):
        label, body = blocks[i], blocks[i + 1]
        m = re.search(r'return (?:Te\.c\.\w+ \? "([^"]+)" : "([^"]+)"|"([^"]+)")', body)
        if not m:
            continue
        if m.group(3):
            old = new = m.group(3)
        else:
            new, old = m.group(1), m.group(2)
        if label.startswith("case"):
            idx = int(label.split()[1].rstrip(":"))
            maxidx = max(maxidx, idx)
        else:
            idx = "default"
        supp[(cls, idx)] = (old, new)
    if (cls, "default") in supp:
        supp[(cls, maxidx + 1)] = supp[(cls, "default")]

rows = []
field_re = re.compile(r"(\w+) = a\(new la\.(\w+)\((\d+)\), ([\w.\[\]]+)\.class\)")
for fn in os.listdir(la):
    text = open(os.path.join(la, fn), encoding="utf-8", errors="ignore").read()
    for f, cls, idx, typ in field_re.findall(text):
        old, new = supp.get((cls, int(idx)), ("?", "?"))
        rows.append((f"{fn[:-5]}.{f}", typ.replace("java.lang.", ""), old, new))
rows.sort()
with open(sys.argv[2], "w") as o:
    for r in rows:
        o.write("\t".join(r) + "\n")
print(len(rows), "keys mapped;", sum(r[2] == "?" for r in rows), "unresolved")
