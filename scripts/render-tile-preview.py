#!/usr/bin/env python3
"""Generates Wear OS 384x384 AMOLED Tile preview (res/drawable-nodpi/tile_preview.png) using pure Python stdlib."""
import math
import os
import struct
import zlib

# Crisp 5x7 pixel font for pure-stdlib rendering (uppercase, lowercase, digits, punctuation)
FONT_5X7 = {
    " ": [".....", ".....", ".....", ".....", ".....", ".....", "....."],
    "A": ["..#..", ".#.#.", "#...#", "#####", "#...#", "#...#", "#...#"],
    "B": ["####.", "#...#", "#...#", "####.", "#...#", "#...#", "####."],
    "C": [".###.", "#...#", "#....", "#....", "#....", "#...#", ".###."],
    "D": ["####.", "#...#", "#...#", "#...#", "#...#", "#...#", "####."],
    "E": ["#####", "#....", "#....", "####.", "#....", "#....", "#####"],
    "F": ["#####", "#....", "#....", "####.", "#....", "#....", "#...."],
    "G": [".###.", "#...#", "#....", "#..##", "#...#", "#...#", ".###."],
    "H": ["#...#", "#...#", "#...#", "#####", "#...#", "#...#", "#...#"],
    "I": [".###.", "..#..", "..#..", "..#..", "..#..", "..#..", ".###."],
    "K": ["#...#", "#..#.", "#.#..", "##...", "#.#..", "#..#.", "#...#"],
    "L": ["#....", "#....", "#....", "#....", "#....", "#....", "#####"],
    "M": ["#...#", "##.##", "#.#.#", "#...#", "#...#", "#...#", "#...#"],
    "N": ["#...#", "##..#", "#.#.#", "#..##", "#...#", "#...#", "#...#"],
    "O": [".###.", "#...#", "#...#", "#...#", "#...#", "#...#", ".###."],
    "P": ["####.", "#...#", "#...#", "####.", "#....", "#....", "#...."],
    "R": ["####.", "#...#", "#...#", "####.", "#.#..", "#..#.", "#...#"],
    "S": [".####", "#....", "#....", ".###.", "....#", "....#", "####."],
    "T": ["#####", "..#..", "..#..", "..#..", "..#..", "..#..", "..#.."],
    "U": ["#...#", "#...#", "#...#", "#...#", "#...#", "#...#", ".###."],
    "W": ["#...#", "#...#", "#...#", "#.#.#", "#.#.#", "##.##", "#...#"],
    "a": [".....", ".....", ".###.", "....#", ".####", "#...#", ".####"],
    "b": ["#....", "#....", "####.", "#...#", "#...#", "#...#", "####."],
    "c": [".....", ".....", ".###.", "#....", "#....", "#...#", ".###."],
    "d": ["....#", "....#", ".####", "#...#", "#...#", "#...#", ".####"],
    "e": [".....", ".....", ".###.", "#...#", "#####", "#....", ".###."],
    "f": ["..##.", ".#...", "####.", ".#...", ".#...", ".#...", ".#..."],
    "g": [".....", ".....", ".####", "#...#", ".####", "....#", ".###."],
    "h": ["#....", "#....", "####.", "#...#", "#...#", "#...#", "#...#"],
    "i": ["..#..", ".....", ".##..", "..#..", "..#..", "..#..", ".###."],
    "k": ["#....", "#....", "#..#.", "#.#..", "##...", "#.#..", "#..#."],
    "l": [".##..", "..#..", "..#..", "..#..", "..#..", "..#..", ".###."],
    "m": [".....", ".....", "##.#.", "#.#.#", "#.#.#", "#.#.#", "#...#"],
    "n": [".....", ".....", "####.", "#...#", "#...#", "#...#", "#...#"],
    "o": [".....", ".....", ".###.", "#...#", "#...#", "#...#", ".###."],
    "p": [".....", ".....", "####.", "#...#", "####.", "#....", "#...."],
    "r": [".....", ".....", "#.##.", "##..#", "#....", "#....", "#...."],
    "s": [".....", ".....", ".####", "#....", ".###.", "....#", "####."],
    "t": [".#...", ".#...", "####.", ".#...", ".#...", ".#..#", "..##."],
    "u": [".....", ".....", "#...#", "#...#", "#...#", "#...#", ".####"],
    "v": [".....", ".....", "#...#", "#...#", "#...#", ".#.#.", "..#.."],
    "w": [".....", ".....", "#...#", "#...#", "#.#.#", "#.#.#", ".#.#."],
    "0": [".###.", "#..##", "#.#.#", "#.#.#", "##..#", "#...#", ".###."],
    "1": ["..#..", ".##..", "..#..", "..#..", "..#..", "..#..", ".###."],
    "2": [".###.", "#...#", "....#", "..##.", ".#...", "#....", "#####"],
    "3": [".###.", "#...#", "....#", "..##.", "....#", "#...#", ".###."],
    "4": ["...#.", "..##.", ".#.#.", "#..#.", "#####", "...#.", "...#."],
    "5": ["#####", "#....", "####.", "....#", "....#", "#...#", ".###."],
    "6": [".###.", "#....", "####.", "#...#", "#...#", "#...#", ".###."],
    "7": ["#####", "....#", "...#.", "..#..", ".#...", ".#...", ".#..."],
    "8": [".###.", "#...#", "#...#", ".###.", "#...#", "#...#", ".###."],
    "9": [".###.", "#...#", "#...#", ".####", "....#", "#...#", ".###."],
    "%": ["##..#", "##.#.", "..#..", "..#..", ".#.##", "#..##", "....."],
    "·": [".....", ".....", ".....", "..#..", ".....", ".....", "....."],
    ".": [".....", ".....", ".....", ".....", ".....", "..#..", "..#.."],
}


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
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "wb") as f:
        f.write(png)


def blend_px(buf: bytearray, w: int, h: int, x: int, y: int, rgb, a: float):
    if a <= 0.0 or x < 0 or y < 0 or x >= w or y >= h:
        return
    a = min(1.0, a)
    inv = 1.0 - a
    idx = (y * w + x) * 4
    buf[idx] = int(round(buf[idx] * inv + rgb[0] * a))
    buf[idx + 1] = int(round(buf[idx + 1] * inv + rgb[1] * a))
    buf[idx + 2] = int(round(buf[idx + 2] * inv + rgb[2] * a))
    buf[idx + 3] = 255


def sdf_round_rect(px: float, py: float, cx: float, cy: float, hw: float, hh: float, r: float) -> float:
    qx = abs(px - cx) - (hw - r)
    qy = abs(py - cy) - (hh - r)
    return math.hypot(max(qx, 0.0), max(qy, 0.0)) + min(max(qx, qy), 0.0) - r


def draw_pill(buf: bytearray, w: int, h: int, cx: float, cy: float, pw: float, ph: float,
              r: float, fill_rgb, border_rgb=None, border_w: float = 1.8):
    hw = pw * 0.5
    hh = ph * 0.5
    x0 = max(0, int(cx - hw - 3))
    x1 = min(w - 1, int(cx + hw + 3))
    y0 = max(0, int(cy - hh - 3))
    y1 = min(h - 1, int(cy + hh + 3))
    for y in range(y0, y1 + 1):
        py = y + 0.5
        for x in range(x0, x1 + 1):
            px = x + 0.5
            d = sdf_round_rect(px, py, cx, cy, hw, hh, r)
            if d < 1.2:
                aa = max(0.0, min(1.0, 0.6 - d))
                blend_px(buf, w, h, x, y, fill_rgb, aa)
                if border_rgb is not None and d > -border_w - 1.0:
                    bd = abs(d + border_w * 0.5) - border_w * 0.5
                    ba = max(0.0, min(1.0, 0.6 - bd)) * aa
                    blend_px(buf, w, h, x, y, border_rgb, ba)


def draw_circle(buf: bytearray, w: int, h: int, cx: float, cy: float, radius: float, rgb):
    x0 = max(0, int(cx - radius - 2))
    x1 = min(w - 1, int(cx + radius + 2))
    y0 = max(0, int(cy - radius - 2))
    y1 = min(h - 1, int(cy + radius + 2))
    for y in range(y0, y1 + 1):
        py = y + 0.5
        for x in range(x0, x1 + 1):
            px = x + 0.5
            d = math.hypot(px - cx, py - cy) - radius
            if d < 1.0:
                aa = max(0.0, min(1.0, 0.55 - d))
                blend_px(buf, w, h, x, y, rgb, aa)


def measure_text(text: str, scale: float, letter_gap: float = 1.35) -> float:
    total = 0.0
    for i, ch in enumerate(text):
        if ch == "●":
            total += 5.0 * scale
        elif ch == " ":
            total += 2.8 * scale
        else:
            total += 5.0 * scale
        if i + 1 < len(text):
            total += letter_gap * scale
    return total


def draw_text_centered(buf: bytearray, w: int, h: int, text: str, cx: float, cy: float,
                       scale: float, rgb, bold: bool = False):
    letter_gap = 1.35
    total_w = measure_text(text, scale, letter_gap)
    x_cursor = cx - total_w * 0.5
    top_y = cy - 3.5 * scale
    dot_r = scale * (0.64 if bold else 0.55)

    for ch in text:
        if ch == " ":
            x_cursor += (2.8 + letter_gap) * scale
            continue
        if ch == "●":
            draw_circle(buf, w, h, x_cursor + 2.2 * scale, cy + 0.1 * scale, 1.9 * scale, rgb)
            x_cursor += (5.0 + letter_gap) * scale
            continue
        glyph = FONT_5X7.get(ch)
        if glyph is None:
            x_cursor += (4.0 + letter_gap) * scale
            continue
        for row_idx, row in enumerate(glyph):
            for col_idx, cell in enumerate(row):
                if cell == "#":
                    gx = x_cursor + (col_idx + 0.5) * scale
                    gy = top_y + (row_idx + 0.5) * scale
                    draw_circle(buf, w, h, gx, gy, dot_r, rgb)
        x_cursor += (5.0 + letter_gap) * scale


def render_tile_preview(out_path: str, size: int = 384):
    buf = bytearray(size * size * 4)

    # Pure black (#000000) AMOLED canvas
    for i in range(0, len(buf), 4):
        buf[i], buf[i + 1], buf[i + 2], buf[i + 3] = 0, 0, 0, 255

    # Palette matching IWearTileService
    c_card    = (18, 24, 33)      # #121821
    c_card_hi = (28, 39, 54)      # #1C2736
    c_line    = (38, 53, 71)      # #263547
    c_cyan    = (56, 189, 248)    # #38BDF8
    c_emerald = (52, 211, 153)    # #34D399
    c_white   = (242, 246, 250)   # #F2F6FA
    c_muted   = (142, 161, 181)   # #8EA1B5
    c_ink     = (6, 16, 24)       # #061018
    c_ring    = (24, 38, 54)      # subtle round bezel edge

    cx = cy = size * 0.5

    # Subtle radial top glow + hairline circular AMOLED bezel indicator
    for y in range(size):
        py = y + 0.5
        for x in range(size):
            px = x + 0.5
            r = math.hypot(px - cx, py - cy)
            # Subtle ambient cyan glow behind header inside watch face
            if r < 186.0:
                d_glow = math.hypot(px - cx, py - 92.0)
                if d_glow < 150.0:
                    glow_a = ((1.0 - d_glow / 150.0) ** 2) * 0.10
                    blend_px(buf, size, size, x, y, c_cyan, glow_a)
            # Hairline round display rim
            dr = abs(r - 187.5)
            if dr < 2.0:
                aa = max(0.0, min(1.0, 1.1 - dr))
                blend_px(buf, size, size, x, y, c_ring, aa)

    # Header: "iWear Link Pro"
    draw_text_centered(buf, size, size, "iWear Link Pro", cx, 84.0, scale=2.75, rgb=c_white, bold=True)

    # Live status subtitle: "● iPhone · 84%"
    draw_text_centered(buf, size, size, "● iPhone · 84%", cx, 118.0, scale=2.15, rgb=c_emerald, bold=False)

    # Row 1: Alerts (primary cyan pill) + Shutter (elevated dark card pill)
    # Mirrors IWearTileService: 78dp + 6dp + 76dp at ~1.9x scale (384px / 200dp)
    r1_y = 172.0
    draw_pill(buf, size, size, cx - 78.0, r1_y, 146.0, 66.0, 33.0, c_cyan, border_rgb=None)
    draw_text_centered(buf, size, size, "Alerts", cx - 78.0, r1_y, scale=2.35, rgb=c_ink, bold=True)

    draw_pill(buf, size, size, cx + 78.0, r1_y, 146.0, 66.0, 33.0, c_card_hi, border_rgb=c_line, border_w=2.0)
    draw_text_centered(buf, size, size, "Shutter", cx + 78.0, r1_y, scale=2.35, rgb=c_white, bold=True)

    # Row 2: Media + Fit + Memo
    r2_y = 246.0
    draw_pill(buf, size, size, cx - 102.0, r2_y, 98.0, 60.0, 30.0, c_card, border_rgb=c_line, border_w=1.8)
    draw_text_centered(buf, size, size, "Media", cx - 102.0, r2_y, scale=2.05, rgb=c_white, bold=True)

    draw_pill(buf, size, size, cx, r2_y, 86.0, 60.0, 30.0, c_card, border_rgb=c_line, border_w=1.8)
    draw_text_centered(buf, size, size, "Fit", cx, r2_y, scale=2.05, rgb=c_emerald, bold=True)

    draw_pill(buf, size, size, cx + 102.0, r2_y, 98.0, 60.0, 30.0, c_card, border_rgb=c_line, border_w=1.8)
    draw_text_centered(buf, size, size, "Memo", cx + 102.0, r2_y, scale=2.05, rgb=c_white, bold=True)

    # Bottom subtle pill: Setup
    r3_y = 310.0
    draw_pill(buf, size, size, cx, r3_y, 134.0, 42.0, 21.0, c_card, border_rgb=c_line, border_w=1.6)
    draw_text_centered(buf, size, size, "Setup", cx, r3_y, scale=1.9, rgb=c_muted, bold=False)

    write_png(out_path, size, size, buf)
    print(f"RENDERED_TILE_PREVIEW: {out_path} ({size}x{size}, {os.path.getsize(out_path)} bytes)")


if __name__ == "__main__":
    base = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    out = os.path.join(base, "res", "drawable-nodpi", "tile_preview.png")
    render_tile_preview(out, 384)
