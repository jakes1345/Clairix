"""pmtiles_info.py: a map is published only when it is the archive the app accepts."""
import gzip
import json
import struct
import sys
from pathlib import Path

import pytest

sys.path.insert(0, str(Path(__file__).resolve().parent))
import pmtiles_info  # noqa: E402

LAYERS = sorted(pmtiles_info.REQUIRED_LAYERS | {"mountain_peak"})


def archive(*, tile_type=1, min_zoom=0, max_zoom=14, layers=LAYERS, bounds=(-71.9, 41.1, -71.1, 42.1),
            data=b"\x1f\x8b tiles", magic=b"PMTiles", version=3) -> bytes:
    """A PMTiles v3 archive laid out as Planetiler lays one out: header, root directory, tile
    data, then the gzipped metadata."""
    root = b"\x01\x00\x01\x00\x10"
    meta = gzip.compress(json.dumps({
        "vector_layers": [{"id": name} for name in layers], "version": "3.16.0", "planetiler:version": "0.10.2",
        "planetiler:osm:osmosisreplicationtime": "2026-11-28T00:00:00Z",
    }).encode())
    root_off = 127
    data_off = root_off + len(root)
    meta_off = data_off + len(data)
    leaf_off = meta_off + len(meta)
    e7 = [round(v * 1e7) for v in bounds]
    header = magic + bytes([version]) + struct.pack(
        "<11Q", root_off, len(root), meta_off, len(meta), leaf_off, 0, data_off, len(data), 1, 1, 1,
    ) + bytes([1, 2, 2, tile_type, min_zoom, max_zoom]) + struct.pack("<4i", *e7) + bytes([10]) + struct.pack(
        "<2i", (e7[0] + e7[2]) // 2, (e7[1] + e7[3]) // 2)
    assert len(header) == 127
    return header + root + data + meta


def write(tmp_path, raw: bytes) -> str:
    p = tmp_path / "map.pmtiles"
    p.write_bytes(raw)
    return str(p)


def test_a_planetiler_archive_is_accepted_and_recorded(tmp_path):
    raw = archive()
    info = pmtiles_info.check(write(tmp_path, raw), "north-america-us-rhode-island")
    assert info["file"] == "map-north-america-us-rhode-island.pmtiles"
    assert info["bytes"] == len(raw)
    assert (info["min_zoom"], info["max_zoom"]) == (0, 14)
    assert info["bounds"] == [-71.9, 41.1, -71.1, 42.1]
    assert info["planetiler"] == "0.10.2" and info["schema"] == "3.16.0"
    assert info["osm_timestamp"] == "2026-11-28T00:00:00Z"
    assert set(pmtiles_info.REQUIRED_LAYERS) <= set(info["layers"])


@pytest.mark.parametrize("kwargs, why", [
    ({"tile_type": 2}, "not vector tiles"),
    ({"max_zoom": 15}, "zoom 0-15"),
    ({"min_zoom": 4}, "zoom 4-14"),
    ({"bounds": (10, 10, 10, 20)}, "area is empty"),
    ({"layers": ["water"]}, "missing"),
])
def test_what_the_app_would_refuse_is_refused(tmp_path, kwargs, why):
    with pytest.raises(ValueError, match=why):
        pmtiles_info.check(write(tmp_path, archive(**kwargs)), "x")


@pytest.mark.parametrize("kwargs, why", [({"magic": b"MBTiles"}, "not a PMTiles"), ({"version": 2}, "version 2")])
def test_anything_but_pmtiles_v3_is_refused(tmp_path, kwargs, why):
    with pytest.raises(ValueError, match=why):
        pmtiles_info.check(write(tmp_path, archive(**kwargs)), "x")


def test_a_cut_short_archive_is_refused(tmp_path):
    raw = archive()
    with pytest.raises(ValueError, match="outside the file"):
        pmtiles_info.check(write(tmp_path, raw[:-10]), "x")


def test_the_command_line_writes_the_record_or_fails(tmp_path):
    out = tmp_path / "info.json"
    assert pmtiles_info.main(["check", write(tmp_path, archive()), "--slug", "s", "--out", str(out)]) == 0
    assert json.loads(out.read_text())["slug"] == "s"
    assert pmtiles_info.main(["check", write(tmp_path, archive(tile_type=2)), "--slug", "s", "--out", str(out)]) == 1


def test_the_required_layers_are_the_ones_the_apps_style_draws():
    # The app's style is the other end of this list: every source-layer it names must be required here.
    style = Path(__file__).resolve().parents[2] / "android/app/src/main/assets/map/style.json"
    doc = json.loads(style.read_text())
    named = {layer["source-layer"] for layer in doc["layers"] if "source-layer" in layer}
    assert named == set(pmtiles_info.REQUIRED_LAYERS)
