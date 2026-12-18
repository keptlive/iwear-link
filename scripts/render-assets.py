#!/usr/bin/env python3
"""Generates Play Store hi-res 512x512 icon (store/icon-512.png) using pure Python stdlib (no Pillow needed)."""
import math
import os
import struct
import zlib


def write_png(path: str, w: int, h: int, rgba: bytearray):
    def chunk(tag: bytes, data: bytes) -> bytes:
        return struct.pack(">I", len(data)) + tag + data + struct.pack(">I", zlib.crc32(tag + data) & 0xFFFFFFFF)

    raw = bytearray()
    stride = w * 4
    for y in range(h):
        raw.append(0)
        raw.extend(rgba[y * stride:(y + 1) * stride])
    ihdr = struct.pack(">IIBBBBB", w, h, 8, 6, 0, 0, 0)
    png = b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", ihdr) + chunk(b"IDAT", zlib.compress(bytes(raw), 9)) + chunk(b"IEND", b"")
    with open(path, "wb") as f:
        f.write(png)


def dist_seg(px, py, x1, y1, x2, y2):
    dx, dy = x2 - x1, y2 - y1
    l2 = dx * dx + dy * dy
    if l2 == 0:
        return math.hypot(px - x1, py - y1)
    t = max(0.0, min(1.0, ((px - x1) * dx + (py - y1) * dy) / l2))
    return math.hypot(px - (x1 + t * dx), py - (y1 + t * dy))


def blend(buf, idx, r, g, b, a):
    if a <= 0.0:
        return
    a = min(1.0, a)
    inv = 1.0 - a
    buf[idx] = int(round(buf[idx] * inv + r * a))
    buf[idx + 1] = int(round(buf[idx + 1] * inv + g * a))
    buf[idx + 2] = int(round(buf[idx + 2] * inv + b * a))
    buf[idx + 3] = 255


def render_icon(out_path: str, size: int = 512):
    buf = bytearray(size * size * 4)
    # Deep midnight background (#0B131D)
    for i in range(0, len(buf), 4):
        buf[i], buf[i + 1], buf[i + 2], buf[i + 3] = 11, 19, 29, 255

    s = size / 108.0
    cx = cy = 54.0 * s
    for y in range(size):
        py = y + 0.5
        for x in range(size):
            px = x + 0.5
            idx = (y * size + x) * 4

            # Subtle outer ring (#1D354A)
            dr = abs(math.hypot(px - cx, py - cy) - 45.0 * s)
            if dr < 2.2 * s:
                aa = max(0.0, min(1.0, (1.4 * s - dr) / (0.8 * s) + 0.5))
                blend(buf, idx, 29, 53, 74, aa)

            # Left cyan C-link (center 37,54 radius 14, plus horizontal legs to x=48)
            dl_arc = abs(math.hypot(px - 37.0 * s, py - 54.0 * s) - 14.0 * s) if px <= 37.0 * s else 1e9
            dl_top = dist_seg(px, py, 37.0 * s, 40.0 * s, 48.0 * s, 40.0 * s)
            dl_bot = dist_seg(px, py, 37.0 * s, 68.0 * s, 48.0 * s, 68.0 * s)
            dl = min(dl_arc, dl_top, dl_bot)
            hw = 3.25 * s
            if dl < hw + 1.2:
                aa = max(0.0, min(1.0, (hw + 0.5 - dl)))
                blend(buf, idx, 56, 189, 248, aa)

            # Right emerald C-link (center 71,54 radius 14, plus horizontal legs to x=60)
            dr_arc = abs(math.hypot(px - 71.0 * s, py - 54.0 * s) - 14.0 * s) if px >= 71.0 * s else 1e9
            dr_top = dist_seg(px, py, 60.0 * s, 40.0 * s, 71.0 * s, 40.0 * s)
            dr_bot = dist_seg(px, py, 60.0 * s, 68.0 * s, 71.0 * s, 68.0 * s)
            dright = min(dr_arc, dr_top, dr_bot)
            if dright < hw + 1.2:
                aa = max(0.0, min(1.0, (hw + 0.5 - dright)))
                blend(buf, idx, 52, 211, 153, aa)

            # Center crisp white bridge bar (41,54 -> 67,54)
            db = dist_seg(px, py, 41.0 * s, 54.0 * s, 67.0 * s, 54.0 * s)
            bw = 2.75 * s
            if db < bw + 1.2:
                aa = max(0.0, min(1.0, (bw + 0.5 - db)))
                blend(buf, idx, 242, 246, 250, aa)

    write_png(out_path, size, size, buf)
    print(f"RENDERED_ICON: {out_path} ({os.path.getsize(out_path)} bytes)")


if __name__ == "__main__":
    base = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    render_icon(os.path.join(base, "store", "icon-512.png"), 512)
