# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

"""Deterministic synthetic library for the CloudBridge contributor environment (no Apple device, no real data).

Everything here is generated from a seed: photo metadata, albums, a few "hidden" items for the Hidden album
(Private gallery, docs/api-reference.md section 5a, scope `synthetic`), calendars/events, reminders and contacts. No real photo,
name, address, e-mail or phone number is used:

- images are gradients, shapes and the text "SYNTHETIC #n", encoded by the small baseline JPEG encoder below
  (standard library only: the hub image has no Pillow, and the dev environment adds no dependency);
- people come from a short built-in list of neutral first names and obviously fake family names;
- e-mails use example.com, phone numbers the fictional 555-01xx range, addresses "Example Street".

Videos are not generated: writing a playable MP4/QuickTime file needs an encoder this environment does not have
(see deploy/dev/README.md, "Limitations"). Every asset is an image.

Same seed and parameters -> byte-identical metadata and images (tests/test_devenv_mock_connector.py checks it).

    python3 tools/devenv/synthetic_dataset.py summary --photos 500
    python3 tools/devenv/synthetic_dataset.py sample --out /tmp/cb-sample --count 4
"""

from __future__ import annotations

import argparse
import base64
import hashlib
import json
import math
import random
import sys
from dataclasses import dataclass, field
from datetime import date, datetime, time, timedelta, timezone
from functools import lru_cache
from pathlib import Path

DATASET_VERSION = 1
DEFAULT_SEED = 1
DEFAULT_PHOTOS = 500
MAX_PHOTOS = 50_000
DEFAULT_HIDDEN = 6
# Photos are dated relative to a fixed day so the index (and therefore every asset id and date) never changes between
# runs. Module data (events, reminders) is dated around `modules_anchor`, which the mock connector sets to today.
DEFAULT_PHOTOS_END = date(2026, 11, 1)

# ======================================================================================================================
# Baseline JPEG encoder (ITU T.81, 4:4:4 YCbCr, the standard Annex K tables). Images are built from 8x8 blocks: a block
# of one colour costs only a DC coefficient, so large previews and originals of the mostly flat synthetic artwork
# encode quickly in pure Python. Blocks that contain edges (circle borders, small text) go through a real DCT.
# ======================================================================================================================
_ZIGZAG = (0, 1, 8, 16, 9, 2, 3, 10, 17, 24, 32, 25, 18, 11, 4, 5, 12, 19, 26, 33, 40, 48, 41, 34, 27, 20, 13, 6, 7, 14,
           21, 28, 35, 42, 49, 56, 57, 50, 43, 36, 29, 22, 15, 23, 30, 37, 44, 51, 58, 59, 52, 45, 38, 31, 39, 46, 53,
           60, 61, 54, 47, 55, 62, 63)
_Q_LUM = (16, 11, 10, 16, 24, 40, 51, 61, 12, 12, 14, 19, 26, 58, 60, 55, 14, 13, 16, 24, 40, 57, 69, 56, 14, 17, 22,
          29, 51, 87, 80, 62, 18, 22, 37, 56, 68, 109, 103, 77, 24, 35, 55, 64, 81, 104, 113, 92, 49, 64, 78, 87, 103,
          121, 120, 101, 72, 92, 95, 98, 112, 100, 103, 99)
_Q_CHR = (17, 18, 24, 47, 99, 99, 99, 99, 18, 21, 26, 66, 99, 99, 99, 99, 24, 26, 56, 99, 99, 99, 99, 99,
          47, 66, 99, 99, 99, 99, 99, 99) + (99,) * 32
_DC_LUM_BITS = (0, 1, 5, 1, 1, 1, 1, 1, 1, 0, 0, 0, 0, 0, 0, 0)
_DC_CHR_BITS = (0, 3, 1, 1, 1, 1, 1, 1, 1, 1, 1, 0, 0, 0, 0, 0)
_DC_VALS = tuple(range(12))
_AC_LUM_BITS = (0, 2, 1, 3, 3, 2, 4, 3, 5, 5, 4, 4, 0, 0, 1, 0x7D)
_AC_LUM_VALS = bytes.fromhex(
    "01 02 03 00 04 11 05 12 21 31 41 06 13 51 61 07 22 71 14 32 81 91 a1 08 23 42 b1 c1 15 52 d1 f0"
    " 24 33 62 72 82 09 0a 16 17 18 19 1a 25 26 27 28 29 2a 34 35 36 37 38 39 3a 43 44 45 46 47 48 49"
    " 4a 53 54 55 56 57 58 59 5a 63 64 65 66 67 68 69 6a 73 74 75 76 77 78 79 7a 83 84 85 86 87 88 89"
    " 8a 92 93 94 95 96 97 98 99 9a a2 a3 a4 a5 a6 a7 a8 a9 aa b2 b3 b4 b5 b6 b7 b8 b9 ba c2 c3 c4 c5"
    " c6 c7 c8 c9 ca d2 d3 d4 d5 d6 d7 d8 d9 da e1 e2 e3 e4 e5 e6 e7 e8 e9 ea f1 f2 f3 f4 f5 f6 f7 f8"
    " f9 fa")
_AC_CHR_BITS = (0, 2, 1, 2, 4, 4, 3, 4, 7, 5, 4, 4, 0, 1, 2, 0x77)
_AC_CHR_VALS = bytes.fromhex(
    "00 01 02 03 11 04 05 21 31 06 12 41 51 07 61 71 13 22 32 81 08 14 42 91 a1 b1 c1 09 23 33 52 f0"
    " 15 62 72 d1 0a 16 24 34 e1 25 f1 17 18 19 1a 26 27 28 29 2a 35 36 37 38 39 3a 43 44 45 46 47 48"
    " 49 4a 53 54 55 56 57 58 59 5a 63 64 65 66 67 68 69 6a 73 74 75 76 77 78 79 7a 82 83 84 85 86 87"
    " 88 89 8a 92 93 94 95 96 97 98 99 9a a2 a3 a4 a5 a6 a7 a8 a9 aa b2 b3 b4 b5 b6 b7 b8 b9 ba c2 c3"
    " c4 c5 c6 c7 c8 c9 ca d2 d3 d4 d5 d6 d7 d8 d9 da e2 e3 e4 e5 e6 e7 e8 e9 ea f2 f3 f4 f5 f6 f7 f8"
    " f9 fa")
assert len(_AC_LUM_VALS) == sum(_AC_LUM_BITS) == 162 and len(_AC_CHR_VALS) == sum(_AC_CHR_BITS) == 162

_DCT = [[(math.sqrt(0.5) if u == 0 else 1.0) / 2 * math.cos((2 * x + 1) * u * math.pi / 16) for x in range(8)]
        for u in range(8)]


def _huff_codes(bits, vals) -> dict[int, tuple[int, int]]:
    codes, code, k = {}, 0, 0
    for length in range(1, 17):
        for _ in range(bits[length - 1]):
            codes[vals[k]] = (code, length)
            code += 1
            k += 1
        code <<= 1
    return codes


_HUFF = {
    "dc_lum": _huff_codes(_DC_LUM_BITS, _DC_VALS), "dc_chr": _huff_codes(_DC_CHR_BITS, _DC_VALS),
    "ac_lum": _huff_codes(_AC_LUM_BITS, _AC_LUM_VALS), "ac_chr": _huff_codes(_AC_CHR_BITS, _AC_CHR_VALS),
}


def _scaled_q(base, quality: int) -> list[int]:
    quality = max(1, min(100, quality))
    scale = 5000 // quality if quality < 50 else 200 - 2 * quality
    return [max(1, min(255, (q * scale + 50) // 100)) for q in base]


class _BitWriter:
    __slots__ = ("out", "acc", "n")

    def __init__(self):
        self.out = bytearray()
        self.acc = 0
        self.n = 0

    def put(self, code: int, length: int) -> None:
        self.acc = (self.acc << length) | code
        self.n += length
        while self.n >= 8:
            self.n -= 8
            b = (self.acc >> self.n) & 0xFF
            self.out.append(b)
            if b == 0xFF:
                self.out.append(0)  # byte stuffing
        self.acc &= (1 << self.n) - 1

    def flush(self) -> bytes:
        if self.n:
            self.put((1 << (8 - self.n)) - 1, 8 - self.n)  # pad with 1 bits
        return bytes(self.out)


def _ycc(rgb) -> tuple[float, float, float]:
    r, g, b = rgb
    return (0.299 * r + 0.587 * g + 0.114 * b - 128,
            -0.168736 * r - 0.331264 * g + 0.5 * b,
            0.5 * r - 0.418688 * g - 0.081312 * b)


class Canvas:
    """An RGB image of 8x8 blocks. A block is either one colour (a tuple) or 64 pixels (a list of tuples)."""

    def __init__(self, width: int, height: int, color=(0, 0, 0)):
        if width % 8 or height % 8 or width <= 0 or height <= 0:
            raise ValueError("canvas dimensions must be positive multiples of 8")
        self.w, self.h = width, height
        self.bw, self.bh = width // 8, height // 8
        self.blocks: list = [tuple(color)] * (self.bw * self.bh)

    def gradient(self, c0, c1, angle_deg: float) -> None:
        dx, dy = math.cos(math.radians(angle_deg)), math.sin(math.radians(angle_deg))
        proj = [bx * dx + by * dy for by in range(self.bh) for bx in range(self.bw)]
        lo, hi = min(proj), max(proj)
        span = (hi - lo) or 1.0
        self.blocks = [tuple(int(a + (b - a) * (p - lo) / span) for a, b in zip(c0, c1)) for p in proj]

    def _pixels(self, i: int) -> list:
        blk = self.blocks[i]
        if isinstance(blk, tuple):
            blk = [blk] * 64
            self.blocks[i] = blk
        return blk

    def fill_rect(self, x0: int, y0: int, x1: int, y1: int, color) -> None:
        x0, y0, x1, y1 = max(0, x0), max(0, y0), min(self.w, x1), min(self.h, y1)
        if x0 >= x1 or y0 >= y1:
            return
        color = tuple(color)
        for by in range(y0 // 8, (y1 - 1) // 8 + 1):
            for bx in range(x0 // 8, (x1 - 1) // 8 + 1):
                i = by * self.bw + bx
                px, py = bx * 8, by * 8
                if x0 <= px and px + 8 <= x1 and y0 <= py and py + 8 <= y1:
                    self.blocks[i] = color
                    continue
                pix = self._pixels(i)
                for yy in range(max(y0, py), min(y1, py + 8)):
                    row = (yy - py) * 8
                    for xx in range(max(x0, px), min(x1, px + 8)):
                        pix[row + xx - px] = color

    def fill_circle(self, cx: float, cy: float, r: float, color) -> None:
        color = tuple(color)
        r2 = r * r
        for by in range(max(0, int((cy - r) // 8)), min(self.bh, int((cy + r) // 8) + 1)):
            for bx in range(max(0, int((cx - r) // 8)), min(self.bw, int((cx + r) // 8) + 1)):
                px, py = bx * 8, by * 8
                fx = max(abs(px + 0.5 - cx), abs(px + 7.5 - cx))
                fy = max(abs(py + 0.5 - cy), abs(py + 7.5 - cy))
                if fx * fx + fy * fy <= r2:
                    self.blocks[by * self.bw + bx] = color
                    continue
                nx = min(max(cx, px + 0.5), px + 7.5) - cx
                ny = min(max(cy, py + 0.5), py + 7.5) - cy
                if nx * nx + ny * ny > r2:
                    continue
                pix = self._pixels(by * self.bw + bx)
                for yy in range(8):
                    dy = py + yy + 0.5 - cy
                    for xx in range(8):
                        dx = px + xx + 0.5 - cx
                        if dx * dx + dy * dy <= r2:
                            pix[yy * 8 + xx] = color

    def text(self, x: int, y: int, s: str, scale: int, color) -> None:
        for k, ch in enumerate(s):
            glyph = _FONT.get(ch, _FONT[" "])
            gx = x + k * 6 * scale
            for row, line in enumerate(glyph):
                for col, bit in enumerate(line):
                    if bit == "#":
                        self.fill_rect(gx + col * scale, y + row * scale, gx + (col + 1) * scale,
                                       y + (row + 1) * scale, color)

    def to_jpeg(self, quality: int = 85, comment: str = "CloudBridge synthetic test image") -> bytes:
        ql, qc = _scaled_q(_Q_LUM, quality), _scaled_q(_Q_CHR, quality)
        qtabs = (ql, qc, qc)
        dc_tabs = (_HUFF["dc_lum"], _HUFF["dc_chr"], _HUFF["dc_chr"])
        ac_tabs = (_HUFF["ac_lum"], _HUFF["ac_chr"], _HUFF["ac_chr"])
        bw = _BitWriter()
        put = bw.put
        prev = [0, 0, 0]
        flat_cache: dict[tuple, tuple[int, int, int]] = {}

        def emit(comp: int, zz) -> None:
            dc_t, ac_t = dc_tabs[comp], ac_tabs[comp]
            diff = zz[0] - prev[comp]
            prev[comp] = zz[0]
            size = abs(diff).bit_length()
            put(*dc_t[size])
            if size:
                put(diff if diff > 0 else diff + (1 << size) - 1, size)
            run = 0
            for k in range(1, 64):
                v = zz[k]
                if v == 0:
                    run += 1
                    continue
                while run > 15:
                    put(*ac_t[0xF0])
                    run -= 16
                size = abs(v).bit_length()
                put(*ac_t[(run << 4) | size])
                put(v if v > 0 else v + (1 << size) - 1, size)
                run = 0
            if run:
                put(*ac_t[0x00])

        zeros = [0] * 63
        for blk in self.blocks:
            if isinstance(blk, tuple):
                dcs = flat_cache.get(blk)
                if dcs is None:
                    y, cb, cr = _ycc(blk)
                    dcs = tuple(int(round(8 * v / qtabs[c][0])) for c, v in enumerate((y, cb, cr)))
                    flat_cache[blk] = dcs
                for c in range(3):
                    emit(c, [dcs[c]] + zeros)
                continue
            planes = list(zip(*(_ycc(p) for p in blk)))
            for c in range(3):
                f = planes[c]
                tmp = [[sum(_DCT[v][y] * f[y * 8 + x] for y in range(8)) for x in range(8)] for v in range(8)]
                coef = [sum(tmp[v][x] * _DCT[u][x] for x in range(8)) for v in range(8) for u in range(8)]
                q = qtabs[c]
                emit(c, [int(round(coef[n] / q[n])) for n in _ZIGZAG])
        data = bw.flush()

        def seg(marker: int, payload: bytes) -> bytes:
            return bytes((0xFF, marker)) + (len(payload) + 2).to_bytes(2, "big") + payload

        dqt = bytes([0]) + bytes(ql[n] for n in _ZIGZAG) + bytes([1]) + bytes(qc[n] for n in _ZIGZAG)
        sof = bytes([8]) + self.h.to_bytes(2, "big") + self.w.to_bytes(2, "big") + bytes(
            [3, 1, 0x11, 0, 2, 0x11, 1, 3, 0x11, 1])
        dht = b"".join(bytes([cls_id]) + bytes(bits) + bytes(vals) for cls_id, bits, vals in (
            (0x00, _DC_LUM_BITS, _DC_VALS), (0x10, _AC_LUM_BITS, _AC_LUM_VALS),
            (0x01, _DC_CHR_BITS, _DC_VALS), (0x11, _AC_CHR_BITS, _AC_CHR_VALS)))
        sos = bytes([3, 1, 0x00, 2, 0x11, 3, 0x11, 0, 63, 0])
        return (b"\xff\xd8" + seg(0xE0, b"JFIF\x00\x01\x01\x00\x00\x01\x00\x01\x00\x00")
                + seg(0xFE, comment.encode("ascii")) + seg(0xDB, dqt) + seg(0xC0, sof) + seg(0xC4, dht)
                + seg(0xDA, sos) + data + b"\xff\xd9")


_FONT_ROWS = {
    "A": ".###.|#...#|#...#|#####|#...#|#...#|#...#", "B": "####.|#...#|#...#|####.|#...#|#...#|####.",
    "C": ".###.|#...#|#....|#....|#....|#...#|.###.", "D": "####.|#...#|#...#|#...#|#...#|#...#|####.",
    "E": "#####|#....|#....|####.|#....|#....|#####", "F": "#####|#....|#....|####.|#....|#....|#....",
    "G": ".###.|#...#|#....|#.###|#...#|#...#|.####", "H": "#...#|#...#|#...#|#####|#...#|#...#|#...#",
    "I": ".###.|..#..|..#..|..#..|..#..|..#..|.###.", "J": "..###|...#.|...#.|...#.|...#.|#..#.|.##..",
    "K": "#...#|#..#.|#.#..|##...|#.#..|#..#.|#...#", "L": "#....|#....|#....|#....|#....|#....|#####",
    "M": "#...#|##.##|#.#.#|#.#.#|#...#|#...#|#...#", "N": "#...#|#...#|##..#|#.#.#|#..##|#...#|#...#",
    "O": ".###.|#...#|#...#|#...#|#...#|#...#|.###.", "P": "####.|#...#|#...#|####.|#....|#....|#....",
    "Q": ".###.|#...#|#...#|#...#|#.#.#|#..#.|.##.#", "R": "####.|#...#|#...#|####.|#.#..|#..#.|#...#",
    "S": ".####|#....|#....|.###.|....#|....#|####.", "T": "#####|..#..|..#..|..#..|..#..|..#..|..#..",
    "U": "#...#|#...#|#...#|#...#|#...#|#...#|.###.", "V": "#...#|#...#|#...#|#...#|#...#|.#.#.|..#..",
    "W": "#...#|#...#|#...#|#.#.#|#.#.#|#.#.#|.#.#.", "X": "#...#|#...#|.#.#.|..#..|.#.#.|#...#|#...#",
    "Y": "#...#|#...#|.#.#.|..#..|..#..|..#..|..#..", "Z": "#####|....#|...#.|..#..|.#...|#....|#####",
    "0": ".###.|#...#|#..##|#.#.#|##..#|#...#|.###.", "1": "..#..|.##..|..#..|..#..|..#..|..#..|.###.",
    "2": ".###.|#...#|....#|...#.|..#..|.#...|#####", "3": "#####|...#.|..#..|...#.|....#|#...#|.###.",
    "4": "...#.|..##.|.#.#.|#..#.|#####|...#.|...#.", "5": "#####|#....|####.|....#|....#|#...#|.###.",
    "6": "..##.|.#...|#....|####.|#...#|#...#|.###.", "7": "#####|....#|...#.|..#..|.#...|.#...|.#...",
    "8": ".###.|#...#|#...#|.###.|#...#|#...#|.###.", "9": ".###.|#...#|#...#|.####|....#|...#.|.##..",
    "#": ".#.#.|.#.#.|#####|.#.#.|#####|.#.#.|.#.#.", "-": ".....|.....|.....|#####|.....|.....|.....",
    ":": ".....|..#..|.....|.....|.....|..#..|.....", "/": "....#|....#|...#.|..#..|.#...|#....|#....",
    ".": ".....|.....|.....|.....|.....|.....|..#..", " ": ".....|.....|.....|.....|.....|.....|.....",
}
_FONT = {k: v.split("|") for k, v in _FONT_ROWS.items()}


# ======================================================================================================================
# Ids (the real connector's shapes, docs/api-reference.md sections 3 and 5a)
# ======================================================================================================================
def _b32_26(text: str) -> str:
    return base64.b32encode(hashlib.sha256(text.encode()).digest()).decode().lower()[:26]


def ordinary_id(local_identifier: str) -> str:
    """Ordinary asset id: lowercase base32 of SHA-256(localIdentifier), first 26 chars."""
    return _b32_26(local_identifier)


def private_id(local_identifier: str) -> str:
    """Private-gallery id: lowercase base32 of SHA-256("private:" + localIdentifier), first 26 chars."""
    return _b32_26("private:" + local_identifier)


def _hex32(*parts) -> str:
    return hashlib.sha256(":".join(map(str, parts)).encode()).hexdigest()[:32]


def _rfc(dt: datetime) -> str:
    return dt.astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


# ======================================================================================================================
# Photos
# ======================================================================================================================
# kind -> (original size, subtypes it implies)
_SHAPES = {
    "landscape": ((2048, 1536), []), "portrait": ((1536, 2048), []), "square": ((1536, 1536), []),
    "panorama": ((4096, 1024), ["panorama"]), "screenshot": ((1184, 2560), ["screenshot"]),
}
_KIND_WEIGHTS = (("landscape", 50), ("portrait", 28), ("square", 10), ("panorama", 4), ("screenshot", 8))


def _fit(size: tuple[int, int], long_edge: int) -> tuple[int, int]:
    w, h = size
    k = long_edge / max(w, h)
    return max(8, int(round(w * k / 8)) * 8), max(8, int(round(h * k / 8)) * 8)


@dataclass(frozen=True, eq=False)  # hashed by identity: the media cache below keys on the Photo object
class Photo:
    n: int
    local_identifier: str
    id: str
    private_id: str
    created_at: str
    kind: str
    width: int
    height: int
    favorite: bool
    subtypes: tuple[str, ...]
    hidden: bool
    exif: dict
    location: dict | None
    filename: str
    seed: int
    synthetic: bool = True

    def index_record(self) -> dict:
        """The asset as the connector sends it to POST /api/v1/connector/index (bulk index: no file_size)."""
        return {"id": self.id, "created_at": self.created_at, "media_type": "image", "subtypes": list(self.subtypes),
                "width": self.width, "height": self.height, "duration_s": None, "favorite": self.favorite,
                "filename": self.filename, "uti": "public.jpeg", "file_size": None, "exif": dict(self.exif),
                "location": dict(self.location) if self.location else None, "modified_at": None,
                "has_adjustments": False, "playback_style": "image", "source_type": "user_library",
                "has_live_video": False}

    def private_item(self) -> dict:
        """The item as the connector lists it for private.list (docs/api-reference.md section 5a): always flagged synthetic."""
        return {"id": self.private_id, "created_at": self.created_at, "media_type": "image", "width": self.width,
                "height": self.height, "duration_s": None, "synthetic": True}


def _make_photo(seed: int, n: int, end: date, years: int, hidden: bool) -> Photo:
    rnd = random.Random(f"cb-synth:{seed}:{'hidden' if hidden else 'photo'}:{n}")
    local = f"SYNTH-{seed:04d}-{'H' if hidden else 'P'}{n:06d}/L0/001"
    kind = rnd.choices([k for k, _ in _KIND_WEIGHTS], [w for _, w in _KIND_WEIGHTS])[0]
    (w, h), subs = _SHAPES[kind]
    subs = list(subs)
    if kind == "portrait" and rnd.random() < 0.25:
        subs.append("selfie")
    if kind in ("portrait", "square") and rnd.random() < 0.15:
        subs.append("portrait")
    if kind != "screenshot" and rnd.random() < 0.2:
        subs.append("hdr")
    end_dt = datetime.combine(end, time(18, 0), tzinfo=timezone.utc)
    span_s = years * 365 * 86400
    created = end_dt - timedelta(seconds=int((rnd.random() ** 1.6) * span_s))
    created = created.replace(hour=rnd.choice((8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21)),
                              minute=rnd.randrange(60), second=rnd.randrange(60))
    if kind == "screenshot":
        exif = {"make": None, "model": None, "lens": None, "iso": None, "exposure": None, "aperture": None,
                "focal_length": None}
    else:
        exif = {"make": "CloudBridge", "model": "Synthetic Camera " + rnd.choice("ABC"),
                "lens": "Synthetic 26mm f/1.8", "iso": rnd.choice((50, 100, 200, 400, 800, 1600)),
                "exposure": rnd.choice((1 / 1000, 1 / 250, 1 / 120, 1 / 60, 1 / 30)),
                "aperture": rnd.choice((1.8, 2.2, 2.8, 4.0)), "focal_length": rnd.choice((4.2, 6.9, 13.0)),
                "focal_length_35mm": rnd.choice((13, 26, 52, 77)), "exposure_bias": 0.0, "flash": False}
    location = None
    if kind != "screenshot" and rnd.random() < 0.3:
        location = {"lat": round(45.0 + rnd.random(), 5), "lon": round(9.0 + rnd.random(), 5)}
    return Photo(n=n, local_identifier=local, id=ordinary_id(local), private_id=private_id(local),
                 created_at=_rfc(created), kind=kind, width=w, height=h, favorite=(not hidden) and rnd.random() < 0.08,
                 subtypes=tuple(subs), hidden=hidden, exif=exif, location=location,
                 filename=f"SYN_{'H' if hidden else ''}{n:06d}.JPG", seed=seed)


def _hsv(h: float, s: float, v: float) -> tuple[int, int, int]:
    i = int(h * 6) % 6
    f = h * 6 - int(h * 6)
    p, q, t = v * (1 - s), v * (1 - f * s), v * (1 - (1 - f) * s)
    r, g, b = [(v, t, p), (q, v, p), (p, v, t), (p, q, v), (t, p, v), (v, p, q)][i]
    return int(r * 255), int(g * 255), int(b * 255)


def render(photo: Photo, width: int, height: int, label: str | None = None) -> Canvas:
    """Draws the photo's artwork at any size (relative geometry, so thumb/preview/original look alike)."""
    rnd = random.Random(f"cb-synth-art:{photo.seed}:{photo.local_identifier}")
    hue = rnd.random()
    c = Canvas(width, height)
    c.gradient(_hsv(hue, 0.55, 0.95), _hsv((hue + 0.3) % 1, 0.75, 0.45), rnd.uniform(0, 360))
    m = min(width, height)
    for _ in range(rnd.randint(1, 3)):
        col = _hsv((hue + rnd.uniform(0.4, 0.6)) % 1, rnd.uniform(0.4, 0.9), rnd.uniform(0.6, 1.0))
        if rnd.random() < 0.6:
            c.fill_circle(rnd.uniform(0.15, 0.85) * width, rnd.uniform(0.15, 0.85) * height,
                          rnd.uniform(0.08, 0.28) * m, col)
        else:
            x0, y0 = rnd.uniform(0.05, 0.6) * width, rnd.uniform(0.05, 0.6) * height
            c.fill_rect(int(x0), int(y0), int(x0 + rnd.uniform(0.15, 0.35) * width),
                        int(y0 + rnd.uniform(0.15, 0.35) * height), col)
    if photo.hidden:  # a red diagonal band of blocks marks Hidden-album test assets
        for k in range(max(width, height) // 8):
            c.fill_rect(k * 8, (k * 8 * height) // max(width, 1), k * 8 + 16,
                        (k * 8 * height) // max(width, 1) + 16, (200, 30, 40))
    lines = ["SYNTHETIC", f"#{photo.n}"] + ([label] if label else ["HIDDEN"] if photo.hidden else [])
    cols = max(len(s) for s in lines) * 6 - 1
    scale = max(1, min(int(0.8 * width / cols), int(0.6 * height / (len(lines) * 9))))
    if scale >= 8:
        scale -= scale % 8  # block-aligned glyphs: every text block is a flat block
    tw, th = cols * scale, (len(lines) * 9 - 2) * scale
    x0, y0 = (width - tw) // 2, (height - th) // 2
    pad = 2 * scale
    if scale % 8 == 0:
        x0, y0, pad = x0 // 8 * 8, y0 // 8 * 8, 16
    c.fill_rect(x0 - pad, y0 - pad, x0 + tw + pad, y0 + th + pad, (20, 20, 28))
    for i, s in enumerate(lines):
        lx = x0 + (cols - (len(s) * 6 - 1)) * scale // 2
        if scale % 8 == 0:
            lx = lx // 8 * 8
        c.text(lx, y0 + i * 9 * scale, s, scale, (250, 250, 250))
    return c


# ======================================================================================================================
# The library
# ======================================================================================================================
_FIRST = ("Alex", "Sam", "Jordan", "Taylor", "Morgan", "Casey", "Riley", "Jamie", "Avery", "Quinn", "Robin",
          "Charlie", "Drew", "Emerson", "Finley", "Harper", "Kai", "Logan", "Parker", "Reese")
_FAMILY = ("Example", "Sample", "Placeholder", "Testcase", "Demo", "Mockley", "Fixture", "Stubbs", "Synthwood",
           "Dummyford", "Lorem", "Ipsum")
_ALBUMS = (("holidays", "Holidays (synthetic)"), ("pets", "Pets (synthetic)"), ("gradients", "Gradients"),
           ("paging", "Paging test"))
_FOLDER = ("projects", "Projects (synthetic)", (("circles", "Circles"), ("squares", "Squares")))
_SMART = (("favorites", "Favorites"), ("recently_added", "Recently Added"), ("screenshots", "Screenshots"),
          ("selfies", "Selfies"), ("panoramas", "Panoramas"), ("portrait", "Portrait"))


@dataclass
class SyntheticLibrary:
    seed: int = DEFAULT_SEED
    photos: int = DEFAULT_PHOTOS
    hidden: int = DEFAULT_HIDDEN
    photos_end: date = DEFAULT_PHOTOS_END
    years: int = 6
    modules_anchor: date = DEFAULT_PHOTOS_END
    visible: list[Photo] = field(init=False)
    hidden_items: list[Photo] = field(init=False)

    def __post_init__(self):
        if not 0 <= self.photos <= MAX_PHOTOS:
            raise ValueError(f"photos must be between 0 and {MAX_PHOTOS}")
        if not 0 <= self.hidden <= 500:
            raise ValueError("hidden must be between 0 and 500")
        self.visible = [_make_photo(self.seed, n, self.photos_end, self.years, False) for n in range(1, self.photos + 1)]
        self.hidden_items = [_make_photo(self.seed, n, self.photos_end, self.years, True)
                             for n in range(1, self.hidden + 1)]
        self._by_id = {p.id: p for p in self.visible}
        self._by_private = {p.private_id: p for p in self.hidden_items}

    # ---- lookups ----------------------------------------------------------------------------------------------------
    def by_id(self, asset_id: str) -> Photo | None:
        return self._by_id.get(asset_id)

    def by_private_id(self, pid: str) -> Photo | None:
        return self._by_private.get(pid)

    def hidden_ordinary_ids(self) -> list[str]:
        """Ordinary-namespace ids of the hidden items: what the connector's visibility sweep reports (section 5b)."""
        return sorted(p.id for p in self.hidden_items)

    def token(self) -> str:
        """Cursor token the mock connector stores on the hub: changes whenever the dataset would."""
        h = hashlib.sha256()
        for p in self.visible:
            h.update(f"{p.id}{p.created_at}".encode())
        return f"synthetic-v{DATASET_VERSION}:{self.seed}:{self.photos}:{self.hidden}:{h.hexdigest()[:16]}"

    # ---- index ------------------------------------------------------------------------------------------------------
    def index_batches(self, size: int = 1000) -> list[list[dict]]:
        recs = [p.index_record() for p in self.visible]
        return [recs[i:i + size] for i in range(0, len(recs), size)]

    def albums(self) -> tuple[list[dict], dict[str, list[str]]]:
        aid = lambda key: "alb" + _hex32(self.seed, "album", key)[:20]  # noqa: E731
        albums: list[dict] = []
        members: dict[str, list[str]] = {}
        newest = sorted(self.visible, key=lambda p: (p.created_at, p.id), reverse=True)
        for key, title in _ALBUMS:
            rnd = random.Random(f"cb-synth-album:{self.seed}:{key}")
            ids = [p.id for p in newest if rnd.random() < (0.5 if key == "paging" else 0.12)]
            albums.append({"id": aid(key), "title": title, "kind": "album", "parent_id": None,
                           "cover_id": ids[0] if ids else None})
            members[aid(key)] = ids
        fkey, ftitle, children = _FOLDER
        albums.append({"id": aid(fkey), "title": ftitle, "kind": "folder", "parent_id": None, "cover_id": None})
        for key, title in children:
            rnd = random.Random(f"cb-synth-album:{self.seed}:{key}")
            ids = [p.id for p in newest if rnd.random() < 0.1]
            albums.append({"id": aid(key), "title": title, "kind": "album", "parent_id": aid(fkey),
                           "cover_id": ids[0] if ids else None})
            members[aid(key)] = ids
        recent_cut = _rfc(datetime.combine(self.photos_end - timedelta(days=30), time(), tzinfo=timezone.utc))
        pick = {"favorites": lambda p: p.favorite, "recently_added": lambda p: p.created_at >= recent_cut,
                "screenshots": lambda p: "screenshot" in p.subtypes, "selfies": lambda p: "selfie" in p.subtypes,
                "panoramas": lambda p: "panorama" in p.subtypes, "portrait": lambda p: "portrait" in p.subtypes}
        for key, title in _SMART:
            ids = [p.id for p in newest if pick[key](p)]
            albums.append({"id": aid("smart-" + key), "title": title, "kind": "smart", "parent_id": None,
                           "cover_id": ids[0] if ids else None, "smart_type": key})
            members[aid("smart-" + key)] = ids
        return albums, members

    # ---- media ------------------------------------------------------------------------------------------------------
    def thumb(self, photo: Photo, long_edge: int = 256) -> bytes:
        return _jpeg(photo, long_edge, 80)

    def preview(self, photo: Photo) -> bytes:
        return _jpeg(photo, 1600, 85)

    def original(self, photo: Photo) -> bytes:
        return _jpeg(photo, max(photo.width, photo.height), 90)

    def private_list(self, offset: int, limit: int) -> dict:
        items = sorted(self.hidden_items, key=lambda p: (p.created_at, p.private_id), reverse=True)
        return {"items": [p.private_item() for p in items[offset:offset + limit]], "total": len(items),
                "scope": "synthetic"}

    # ---- Apple modules (docs/modules/APPLE_MODULES.md section 5) ---------------------------------------------------
    def calendar(self) -> dict:
        rnd = random.Random(f"cb-synth-cal:{self.seed}:{self.modules_anchor.isoformat()}")
        cals = [{"id": _hex32(self.seed, "cal", k), "title": t, "color": col, "source": src, "type": typ,
                 "writable": typ != "subscription"}
                for k, t, col, src, typ in (("work", "Work (synthetic)", "#1E88E5", "Example", "caldav"),
                                            ("home", "Home (synthetic)", "#43A047", "On My Mac", "local"),
                                            ("holidays", "Holidays (synthetic)", "#E53935", "Example",
                                             "subscription"))]
        work, home, hol = (c["id"] for c in cals)
        a = datetime.combine(self.modules_anchor, time(), tzinfo=timezone.utc)
        w0, w1 = a - timedelta(days=90), a + timedelta(days=365)
        events = []

        def ev(key, cal, title, start, end, **kw):
            events.append({"id": _hex32(self.seed, "ev", key), "calendar_id": cal, "title": title,
                           "location": kw.get("location"), "notes": None, "url": None, "start_at": _rfc(start),
                           "end_at": _rfc(end), "all_day": kw.get("all_day", False), "timezone": "UTC",
                           "recurring": kw.get("recurring", False), "status": kw.get("status", "confirmed"),
                           "availability": kw.get("availability", "busy"), "organizer": kw.get("organizer"),
                           "attendee_count": kw.get("attendees", 0)})

        d = w0 + timedelta(days=(7 - w0.weekday()) % 7)  # first Monday in the window
        while d < w1:
            ev(f"sync:{d.date()}", work, "Team sync (synthetic)", d + timedelta(hours=9), d + timedelta(hours=9, minutes=30),
               recurring=True, location="Room 1", organizer=f"{_FIRST[0]} {_FAMILY[0]}", attendees=5)
            d += timedelta(days=7)
        titles = ("Design review", "Dentist (synthetic)", "Lunch with a friend", "Gym", "Planning session",
                  "Call with supplier", "Book club", "Car service", "Workshop", "Coffee chat")
        for k in range(60):
            day = w0 + timedelta(days=rnd.randrange((w1 - w0).days))
            start = day + timedelta(hours=rnd.randrange(8, 19), minutes=rnd.choice((0, 15, 30, 45)))
            cal = rnd.choice((work, home))
            ev(f"one:{k}", cal, rnd.choice(titles), start, start + timedelta(minutes=rnd.choice((30, 45, 60, 90))),
               location=rnd.choice((None, "Room 2", "Example Street 1")),
               status=rnd.choice(("confirmed", "confirmed", "tentative")),
               availability=rnd.choice(("busy", "busy", "free")),
               organizer=f"{rnd.choice(_FIRST)} {rnd.choice(_FAMILY)}" if cal == work else None,
               attendees=rnd.randrange(0, 8) if cal == work else 0)
        for k in range(10):
            day = (w0 + timedelta(days=rnd.randrange((w1 - w0).days))).replace(hour=0, minute=0, second=0)
            ev(f"hol:{k}", hol, f"Synthetic holiday {k + 1}", day, day + timedelta(days=1), all_day=True,
               availability="free")
        events.sort(key=lambda e: (e["start_at"], e["id"]))
        return {"window_start": _rfc(w0), "window_end": _rfc(w1), "calendars": cals, "events": events}

    def reminders(self) -> dict:
        rnd = random.Random(f"cb-synth-rem:{self.seed}:{self.modules_anchor.isoformat()}")
        lists = [{"id": _hex32(self.seed, "list", k), "title": t, "color": col, "source": "Example"}
                 for k, t, col in (("groceries", "Groceries (synthetic)", "#FB8C00"),
                                   ("errands", "Errands (synthetic)", "#8E24AA"),
                                   ("work", "Work (synthetic)", "#1E88E5"))]
        things = ("Buy milk", "Buy bread", "Return parcel", "Renew library card", "Water the plants",
                  "Send weekly report", "Book meeting room", "Pay example bill", "Call the plumber", "Pick up keys",
                  "Order printer paper", "Update slides", "Clean the desk", "Check tyre pressure", "Buy apples")
        a = datetime.combine(self.modules_anchor, time(9), tzinfo=timezone.utc)
        items = []
        for k in range(45):
            done = rnd.random() < 0.3
            due = None if rnd.random() < 0.3 else a + timedelta(days=rnd.randrange(-10, 30))
            created = a - timedelta(days=rnd.randrange(1, 60))
            items.append({"id": _hex32(self.seed, "rem", k), "list_id": rnd.choice(lists)["id"],
                          "title": f"{rnd.choice(things)} ({k + 1})", "notes": None, "url": None,
                          "due_at": _rfc(due) if due else None, "due_all_day": False, "start_at": None,
                          "priority": rnd.choice((0, 0, 1, 5, 9)), "completed": done,
                          "completed_at": _rfc(a - timedelta(days=rnd.randrange(0, 30))) if done else None,
                          "created_at": _rfc(created), "modified_at": _rfc(created), "recurring": False})
        return {"lists": lists, "reminders": items}

    def contacts(self) -> dict:
        rnd = random.Random(f"cb-synth-con:{self.seed}")
        groups = [{"id": _hex32(self.seed, "grp", k), "name": n}
                  for k, n in (("friends", "Friends (synthetic)"), ("work", "Work (synthetic)"))]
        contacts = []
        k = 0
        for fam in _FAMILY:
            for first in _FIRST[: 5]:
                k += 1
                given = _FIRST[(k * 7) % len(_FIRST)] if k > 5 else first
                email = f"{given}.{fam}{k}@example.com".lower()
                contacts.append({
                    "id": _hex32(self.seed, "con", k), "kind": "person", "given_name": given, "middle_name": None,
                    "family_name": fam, "nickname": None,
                    "organization": "Example Corp" if k % 3 == 0 else None, "department": None,
                    "job_title": "Tester" if k % 3 == 0 else None,
                    "phones": [{"label": "mobile", "value": f"+1 555-01{k % 100:02d}"}],
                    "emails": [{"label": "home", "value": email}],
                    "addresses": ([{"label": "home", "street": f"{k} Example Street", "city": "Exampleton",
                                    "region": "EX", "postal_code": "00000", "country": "Exampleland"}]
                                  if k % 4 == 0 else []),
                    "urls": [{"label": "homepage", "value": "https://example.com/"}] if k % 9 == 0 else [],
                    "birthday": f"19{rnd.randrange(60, 99)}-{rnd.randrange(1, 13):02d}-{rnd.randrange(1, 29):02d}"
                    if k % 5 == 0 else None,
                    "group_ids": [g["id"] for g in groups if rnd.random() < 0.35]})
        contacts.append({"id": _hex32(self.seed, "con", "org"), "kind": "organization", "given_name": None,
                         "middle_name": None, "family_name": None, "nickname": None,
                         "organization": "Example Synthetic Ltd", "department": "Support", "job_title": None,
                         "phones": [{"label": "work", "value": "+1 555-0199"}],
                         "emails": [{"label": "work", "value": "support@example.com"}], "addresses": [], "urls": [],
                         "birthday": None, "group_ids": [groups[1]["id"]]})
        return {"groups": groups, "contacts": contacts}

    def module_chunks(self, module: str, max_bytes: int = 56 * 1024, max_items: int = 500) -> list[dict]:
        """Sync chunks without sync_id/seq/final (the connector adds them), packed by encoded size."""
        data = {"calendar": self.calendar, "reminders": self.reminders, "contacts": self.contacts}[module]()
        head = {k: v for k, v in data.items() if not isinstance(v, list)}
        chunks: list[dict] = []
        cur: dict = {**head}
        for key, items in ((k, v) for k, v in data.items() if isinstance(v, list)):
            for it in items:
                lst = cur.setdefault(key, [])
                if len(lst) >= max_items or len(json.dumps(cur)) + len(json.dumps(it)) + 200 > max_bytes:
                    chunks.append(cur)
                    cur = {**head, key: []}
                    lst = cur[key]
                lst.append(it)
        chunks.append(cur)
        return chunks

    def summary(self) -> dict:
        albums, members = self.albums()
        cal, rem, con = self.calendar(), self.reminders(), self.contacts()
        return {"version": DATASET_VERSION, "seed": self.seed, "photos": len(self.visible),
                "hidden": len(self.hidden_items), "favorites": sum(p.favorite for p in self.visible),
                "albums": len(albums), "album_memberships": sum(map(len, members.values())),
                "years": sorted({p.created_at[:4] for p in self.visible}),
                "calendars": len(cal["calendars"]), "events": len(cal["events"]), "reminder_lists": len(rem["lists"]),
                "reminders": len(rem["reminders"]), "contacts": len(con["contacts"]), "groups": len(con["groups"]),
                "token": self.token()}


@lru_cache(maxsize=64)
def _jpeg(photo: Photo, long_edge: int, quality: int) -> bytes:
    w, h = _fit((photo.width, photo.height), long_edge)
    return render(photo, w, h).to_jpeg(quality)


def jpeg_size(data: bytes) -> tuple[int, int]:
    """(width, height) from a baseline JPEG's SOF0 marker (used by the tests)."""
    i = 2
    while i < len(data):
        if data[i] != 0xFF:
            raise ValueError("bad marker")
        marker, length = data[i + 1], int.from_bytes(data[i + 2:i + 4], "big")
        if marker == 0xC0:
            return int.from_bytes(data[i + 7:i + 9], "big"), int.from_bytes(data[i + 5:i + 7], "big")
        i += 2 + length
    raise ValueError("no SOF0")


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    ap.add_argument("--seed", type=int, default=DEFAULT_SEED)
    ap.add_argument("--photos", type=int, default=DEFAULT_PHOTOS)
    ap.add_argument("--hidden", type=int, default=DEFAULT_HIDDEN)
    sub = ap.add_subparsers(dest="cmd", required=True)
    sub.add_parser("summary", help="print counts and the dataset token as JSON")
    s = sub.add_parser("sample", help="write a few thumbnails/previews as JPEG files for a visual check")
    s.add_argument("--out", required=True)
    s.add_argument("--count", type=int, default=4)
    args = ap.parse_args(argv)
    lib = SyntheticLibrary(seed=args.seed, photos=args.photos, hidden=args.hidden)
    if args.cmd == "summary":
        print(json.dumps(lib.summary(), indent=2))
        return 0
    out = Path(args.out)
    out.mkdir(parents=True, exist_ok=True)
    for p in lib.visible[: args.count] + lib.hidden_items[:1]:
        (out / f"{p.filename[:-4]}_thumb.jpg").write_bytes(lib.thumb(p))
        (out / f"{p.filename[:-4]}_preview.jpg").write_bytes(lib.preview(p))
    print(f"wrote samples to {out}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
