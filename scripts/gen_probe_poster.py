#!/usr/bin/env python3
"""Generates the diagnostic-probe poster (fx_poster_video_maxbright_test.png).

A white-hot burst on a dark field: reads instantly as "max brightness", is unique artwork
(EffectPostersTest pins one-to-one uniqueness), and the live shader swatch animates over it.
"""
import math
import struct
import zlib

W = H = 160
rows = []
for y in range(H):
    row = bytearray()
    row.append(0)  # filter type 0
    for x in range(W):
        nx = (x - W / 2) / (W / 2)
        ny = (y - H / 2) / (H / 2)
        d = math.sqrt(nx * nx + ny * ny)
        # white-hot core with a soft falloff, subtle warm rim
        core = max(0.0, 1.0 - d * 1.15)
        core = core ** 1.6
        halo = max(0.0, 1.0 - d) ** 3.2 * 0.55
        v = min(1.0, core + halo)
        r = int(255 * min(1.0, v * 1.05))
        g = int(255 * min(1.0, v * 0.98))
        b = int(255 * min(1.0, v * 0.92))
        # dark teal field so the burst reads against the panel background
        bg = 14
        row += bytes((
            max(bg, r),
            max(bg + 6, g),
            max(bg + 14, b),
            255,
        ))
    rows.append(bytes(row))

raw = b"".join(rows)


def chunk(tag, data):
    c = struct.pack(">I", len(data)) + tag + data
    return c + struct.pack(">I", zlib.crc32(tag + data) & 0xFFFFFFFF)


png = b"\x89PNG\r\n\x1a\n"
png += chunk(b"IHDR", struct.pack(">IIBBBBB", W, H, 8, 6, 0, 0, 0))
png += chunk(b"IDAT", zlib.compress(raw, 9))
png += chunk(b"IEND", b"")

out = "/home/z/my-project/ah-studio/app/src/main/res/drawable-nodpi/fx_poster_video_maxbright_test.png"
with open(out, "wb") as f:
    f.write(png)
print("wrote", out, len(png), "bytes")
