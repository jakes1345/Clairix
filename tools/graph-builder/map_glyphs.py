#!/usr/bin/env python3
"""Writes the glyphs the offline map's labels are drawn with into the app's assets.

usage:
  map_glyphs.py SRC OUT --font "Noto Sans Regular" --font "Noto Sans Medium"

SRC is a directory of signed-distance-field glyph files, one directory per font and one file per
block of 256 code points ("0-255.pbf" to "65280-65535.pbf"), as maplibre/font-maker writes them.
The app's copy came from github.com/protomaps/basemaps-assets at commit
028c18f713baecad011301ff7a69acc39bcc2ae7 (fonts/, built by font-maker from Google's Noto Sans
fonts; SIL Open Font License 1.1, whose text is fonts/OFL.txt there and licenses/OFL-1.1-Noto-Sans.txt
here).

The map's style asks for every block a label needs, from the app's assets
(asset://map/glyphs/{fontstack}/{range}.pbf), and nothing is ever fetched. All 256 blocks of each
font are written so that no request fails, but only the blocks in KEEP carry glyphs: the scripts
that place names in the United States are written in (Latin with its extensions and diacritics,
Greek, Cyrillic, Hebrew, Arabic, Cherokee, Canadian syllabics, punctuation, currency and arrows).
Every other block is written empty, about thirty bytes, so a name in another script draws without
those characters instead of costing the app several megabytes. Chinese, Japanese and Korean names
are drawn from the phone's own fonts by MapLibre (its local ideograph font), not from these files.

Standard library only.
"""
from __future__ import annotations

import argparse
import shutil
import sys
from pathlib import Path

BLOCK = 256
BLOCKS = 256
# The first code point of each block that keeps its glyphs.
KEEP = frozenset({
    0, 256, 512, 768,          # Latin, Latin-1, Latin Extended-A and -B, IPA, spacing modifiers, combining marks, Greek
    1024, 1280,                # Cyrillic, Cyrillic Supplement, Armenian, Hebrew
    1536,                      # Arabic
    4864, 5120, 5376, 5632,    # Ethiopic, Cherokee, Unified Canadian Aboriginal Syllabics
    7680, 7936,                # Latin Extended Additional (Vietnamese), Greek Extended
    8192, 8448, 8704,          # punctuation, super- and subscripts, currency, letterlike symbols, number forms, arrows, maths
    9472,                      # box drawing, geometric shapes
    11264, 42752, 43776,       # Latin Extended-C, -D and -E, Cherokee Supplement
    64256, 65024, 65280,       # ligatures, presentation forms, half- and full-width forms
})


def block_name(start: int) -> str:
    return f"{start}-{start + BLOCK - 1}.pbf"


def _varint(n: int) -> bytes:
    out = bytearray()
    while True:
        b = n & 0x7F
        n >>= 7
        if n:
            out.append(b | 0x80)
        else:
            out.append(b)
            return bytes(out)


def _field(number: int, payload: bytes) -> bytes:
    """A length-delimited protobuf field."""
    return _varint(number << 3 | 2) + _varint(len(payload)) + payload


def empty_block(font: str, start: int) -> bytes:
    """A glyph file with the font's name and the block's range and no glyphs: glyphs { stacks {
    name, range } } in MapLibre's glyphs.proto."""
    stack = _field(1, font.encode("utf-8")) + _field(2, f"{start}-{start + BLOCK - 1}".encode("ascii"))
    return _field(1, stack)


def write_font(src: Path, out: Path, font: str) -> tuple[int, int]:
    """Writes [font]'s 256 blocks from [src] to [out]; returns how many carry glyphs and their bytes."""
    source = src / font
    if not source.is_dir():
        raise FileNotFoundError(f"{source} is not a directory of glyph files")
    target = out / font
    target.mkdir(parents=True, exist_ok=True)
    kept = size = 0
    for i in range(BLOCKS):
        start = i * BLOCK
        name = block_name(start)
        if start in KEEP:
            data = (source / name).read_bytes()
            if not data:
                raise ValueError(f"{source / name} is empty")
            kept += 1
            size += len(data)
        else:
            data = empty_block(font, start)
        (target / name).write_bytes(data)
    return kept, size


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="Write the offline map's glyphs into the app's assets.")
    ap.add_argument("src")
    ap.add_argument("out")
    ap.add_argument("--font", action="append", required=True)
    ap.add_argument("--licence", help="the fonts' licence text, copied beside them as OFL.txt")
    args = ap.parse_args(argv)
    out = Path(args.out)
    for font in args.font:
        kept, size = write_font(Path(args.src), out, font)
        print(f"{font}: {kept} blocks with glyphs, {size} bytes; {BLOCKS - kept} empty")
    if args.licence:
        shutil.copyfile(args.licence, out / "OFL.txt")
    return 0


if __name__ == "__main__":
    sys.exit(main())
