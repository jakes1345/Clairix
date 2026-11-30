#!/usr/bin/env python3
"""Checks a region's offline vector map before it is signed, and records what it is.

usage:
  pmtiles_info.py check FILE --slug SLUG --out JSON
      Reads the PMTiles (version 3) archive's header and metadata and fails unless it is what the
      app accepts: vector tiles (MVT) from zoom 0 to 14 in the OpenMapTiles schema, with every
      layer the app's style draws (REQUIRED_LAYERS, the same list as the app's OfflineStyle), a
      non-empty area, and directories and tile data inside the file. Writes, as JSON, the file's
      size, SHA-256, zoom levels, area and layers, and the Planetiler version and OpenStreetMap
      date the metadata names, for the release notes (extract_info.py notes --map).

The app runs the same header checks before it installs a download (nav/Pmtiles.kt). Standard
library only.
"""
from __future__ import annotations

import argparse
import gzip
import hashlib
import json
import struct
import sys
from dataclasses import dataclass

MAGIC = b"PMTiles"
HEADER_BYTES = 127
VERSION = 3
TILE_TYPE_MVT = 1
COMPRESSION = {0: "unknown", 1: "none", 2: "gzip", 3: "brotli", 4: "zstd"}
MIN_ZOOM = 0
MAX_ZOOM = 14
# The OpenMapTiles layers the app's style draws (android/app/src/main/assets/map/style.json).
REQUIRED_LAYERS = frozenset({
    "water", "waterway", "landcover", "landuse", "park", "boundary", "building",
    "transportation", "transportation_name", "place", "water_name", "aeroway", "poi", "housenumber",
})
# A metadata block larger than this is not one Planetiler wrote.
MAX_METADATA_BYTES = 4 * 1024 * 1024


@dataclass(frozen=True)
class Header:
    root_offset: int
    root_length: int
    metadata_offset: int
    metadata_length: int
    leaf_offset: int
    leaf_length: int
    data_offset: int
    data_length: int
    addressed_tiles: int
    tile_entries: int
    tile_contents: int
    clustered: bool
    internal_compression: int
    tile_compression: int
    tile_type: int
    min_zoom: int
    max_zoom: int
    min_lon: float
    min_lat: float
    max_lon: float
    max_lat: float
    center_zoom: int
    center_lon: float
    center_lat: float


def parse_header(raw: bytes) -> Header:
    """The header of a PMTiles v3 archive, or a ValueError."""
    if len(raw) < HEADER_BYTES:
        raise ValueError("too short to be a PMTiles archive")
    if raw[:7] != MAGIC:
        raise ValueError("not a PMTiles archive")
    if raw[7] != VERSION:
        raise ValueError(f"PMTiles version {raw[7]}, not {VERSION}")
    q = struct.unpack_from("<11Q", raw, 8)
    clustered, internal, tile_comp, tile_type, min_z, max_z = raw[96:102]
    min_lon, min_lat, max_lon, max_lat = struct.unpack_from("<4i", raw, 102)
    center_z = raw[118]
    c_lon, c_lat = struct.unpack_from("<2i", raw, 119)
    e7 = 1e-7
    return Header(*q, bool(clustered), internal, tile_comp, tile_type, min_z, max_z,
                  min_lon * e7, min_lat * e7, max_lon * e7, max_lat * e7, center_z, c_lon * e7, c_lat * e7)


def problems(h: Header, size: int) -> list[str]:
    """Why the app would refuse an archive of [size] bytes with header [h]; empty when it would not."""
    out = []
    if h.tile_type != TILE_TYPE_MVT:
        out.append(f"tile type {h.tile_type}, not vector tiles (MVT)")
    if h.min_zoom != MIN_ZOOM or h.max_zoom != MAX_ZOOM:
        out.append(f"zoom {h.min_zoom}-{h.max_zoom}, not {MIN_ZOOM}-{MAX_ZOOM}")
    if h.internal_compression not in (1, 2) or h.tile_compression not in (1, 2):
        out.append("compressed with something other than gzip, which the app cannot read")
    if not (-180 <= h.min_lon < h.max_lon <= 180 and -90 <= h.min_lat < h.max_lat <= 90):
        out.append("its area is empty or out of range")
    for what, offset, length in (
        ("root directory", h.root_offset, h.root_length),
        ("metadata", h.metadata_offset, h.metadata_length),
        ("leaf directories", h.leaf_offset, h.leaf_length),
        ("tile data", h.data_offset, h.data_length),
    ):
        if offset < HEADER_BYTES and length > 0 or offset + length > size:
            out.append(f"its {what} lies outside the file")
    if h.root_length == 0 or h.data_length == 0 or h.addressed_tiles == 0:
        out.append("it holds no tiles")
    return out


def metadata(block: bytes, h: Header) -> dict:
    """The archive's JSON metadata, from its [block] of bytes, unpacked."""
    if len(block) > MAX_METADATA_BYTES:
        raise ValueError("the metadata is larger than any Planetiler writes")
    if h.internal_compression == 2:
        block = gzip.decompress(block)
    doc = json.loads(block.decode("utf-8"))
    if not isinstance(doc, dict):
        raise ValueError("the metadata is not a JSON object")
    return doc


def layers(meta: dict) -> list[str]:
    return sorted(str(layer.get("id")) for layer in meta.get("vector_layers", []) if isinstance(layer, dict))


def check(path: str, slug: str) -> dict:
    """The record of a map the app accepts, or a ValueError naming everything wrong with it."""
    sha = hashlib.sha256()
    size = 0
    with open(path, "rb") as f:
        head = f.read(HEADER_BYTES)
        sha.update(head)
        size += len(head)
        while block := f.read(1024 * 1024):
            sha.update(block)
            size += len(block)
    h = parse_header(head)
    found = problems(h, size)
    if found:
        raise ValueError(f"{path}: " + "; ".join(found))
    if h.metadata_length > MAX_METADATA_BYTES:
        raise ValueError(f"{path}: the metadata is larger than any Planetiler writes")
    with open(path, "rb") as f:
        f.seek(h.metadata_offset)
        meta = metadata(f.read(h.metadata_length), h)
    have = layers(meta)
    missing = sorted(REQUIRED_LAYERS - set(have))
    if missing:
        raise ValueError(f"{path}: the layers {missing} the app's style draws are missing")
    return {
        "slug": slug,
        "file": f"map-{slug}.pmtiles",
        "bytes": size,
        "sha256": sha.hexdigest(),
        "min_zoom": h.min_zoom,
        "max_zoom": h.max_zoom,
        "bounds": [round(h.min_lon, 5), round(h.min_lat, 5), round(h.max_lon, 5), round(h.max_lat, 5)],
        "tiles": h.addressed_tiles,
        "layers": have,
        "planetiler": str(meta.get("planetiler:version", "")),
        "schema": str(meta.get("version", "")),
        "osm_timestamp": str(meta.get("planetiler:osm:osmosisreplicationtime", "")),
    }


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="Check an offline vector map and record what it is.")
    sub = ap.add_subparsers(dest="command", required=True)
    ch = sub.add_parser("check")
    ch.add_argument("file")
    ch.add_argument("--slug", required=True)
    ch.add_argument("--out", required=True)
    args = ap.parse_args(argv)
    try:
        info = check(args.file, args.slug)
    except ValueError as e:
        print(f"::error::{e}", file=sys.stderr)
        return 1
    with open(args.out, "w", encoding="utf-8") as f:
        json.dump(info, f, indent=1, sort_keys=True)
        f.write("\n")
    print(json.dumps({k: v for k, v in info.items() if k != "layers"}, sort_keys=True))
    return 0


if __name__ == "__main__":
    sys.exit(main())
