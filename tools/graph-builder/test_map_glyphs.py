"""map_glyphs.py: every block of every font is written, the kept ones as they came and the rest as
valid empty glyph files, so the offline map never asks for a file the app does not have."""
import json
import sys
from pathlib import Path

import pytest

sys.path.insert(0, str(Path(__file__).resolve().parent))
import map_glyphs  # noqa: E402

ASSETS = Path(__file__).resolve().parents[2] / "android/app/src/main/assets/map"


def read_varint(b: bytes, i: int) -> tuple[int, int]:
    n = shift = 0
    while True:
        byte = b[i]
        i += 1
        n |= (byte & 0x7F) << shift
        shift += 7
        if not byte & 0x80:
            return n, i


def fields(b: bytes) -> list[tuple[int, bytes]]:
    """The length-delimited fields of a protobuf message, in order."""
    out, i = [], 0
    while i < len(b):
        key, i = read_varint(b, i)
        assert key & 7 == 2, "only length-delimited fields are expected"
        n, i = read_varint(b, i)
        out.append((key >> 3, b[i:i + n]))
        i += n
    return out


def test_an_empty_block_is_a_fontstack_with_a_name_a_range_and_no_glyphs():
    raw = map_glyphs.empty_block("Noto Sans Regular", 19968)
    [(number, stack)] = fields(raw)
    assert number == 1
    assert fields(stack) == [(1, b"Noto Sans Regular"), (2, b"19968-20223")]


def test_every_block_is_written_and_only_the_kept_ones_carry_glyphs(tmp_path):
    src = tmp_path / "src" / "Font"
    src.mkdir(parents=True)
    for i in range(256):
        (src / map_glyphs.block_name(i * 256)).write_bytes(b"glyphs %d" % i)
    kept, size = map_glyphs.write_font(tmp_path / "src", tmp_path / "out", "Font")
    written = sorted((tmp_path / "out" / "Font").iterdir())
    assert len(written) == 256
    assert kept == len(map_glyphs.KEEP)
    assert (tmp_path / "out" / "Font" / "0-255.pbf").read_bytes() == b"glyphs 0"
    assert (tmp_path / "out" / "Font" / "19968-20223.pbf").read_bytes() == map_glyphs.empty_block("Font", 19968)
    assert size == sum(len(b"glyphs %d" % (s // 256)) for s in map_glyphs.KEEP)


def test_a_missing_kept_block_fails(tmp_path):
    (tmp_path / "src" / "Font").mkdir(parents=True)
    with pytest.raises(FileNotFoundError):
        map_glyphs.write_font(tmp_path / "src", tmp_path / "out", "Font")


def test_the_apps_glyphs_cover_every_font_the_style_names():
    style = json.loads((ASSETS / "style.json").read_text())
    fonts = {f for layer in style["layers"] for f in layer.get("layout", {}).get("text-font", [])}
    assert fonts == {"Noto Sans Regular", "Noto Sans Medium"}
    for font in fonts:
        files = {p.name for p in (ASSETS / "glyphs" / font).iterdir()}
        assert files == {map_glyphs.block_name(i * 256) for i in range(256)}
        # Latin and punctuation in every font; some kept blocks are empty in the source too
        # (Noto Sans Medium has no Canadian syllabics).
        for start in (0, 256, 8192):
            assert (ASSETS / "glyphs" / font / map_glyphs.block_name(start)).stat().st_size > 1000
    assert "SIL OPEN FONT LICENSE" in (ASSETS / "glyphs" / "OFL.txt").read_text()
