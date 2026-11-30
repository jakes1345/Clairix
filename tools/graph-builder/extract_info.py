#!/usr/bin/env python3
"""What a road graph was built from, for its release notes.

usage:
  extract_info.py record --pbf FILE --md5 FILE --headers FILE --url URL --region PATH --out JSON
      Writes, as JSON, the Geofabrik extract's URL, the MD5 Geofabrik publishes beside it (the
      Maps workflow has already checked the download against it), the download's Last-Modified
      time and the OpenStreetMap replication timestamp from the extract's own header.
  extract_info.py notes JSON --slug SLUG --run-id ID --sha SHA [--map JSON --sources JSON]
      Prints the maps-<slug> release notes with that record in them, so a published graph can be
      matched to the extract and the commit it was built from. With --map (pmtiles_info.py check's
      record of the region's offline vector map) and --sources (map_sources.py fetch's record),
      the notes also say what the vector map was built with.

`notes` uses the standard library alone (the publishing job installs nothing); `record` needs
osmium, from tools/graph-builder/requirements.txt.
"""
from __future__ import annotations

import argparse
import json
import re
import sys


def read_md5(path: str) -> str:
    """The checksum from a Geofabrik .md5 file ("<md5>  <name>")."""
    with open(path, encoding="ascii") as f:
        fields = f.read().split()
    if not fields or not re.fullmatch(r"[0-9a-f]{32}", fields[0]):
        raise ValueError(f"{path} does not start with an MD5")
    return fields[0]


def last_modified(headers_path: str) -> str:
    """The Last-Modified header of the final response, or "". curl -D writes the headers of every
    response it followed, redirects included, each block starting with its status line."""
    value = ""
    with open(headers_path, encoding="latin-1") as f:
        for line in f:
            if line.startswith("HTTP/"):
                value = ""
                continue
            name, sep, rest = line.partition(":")
            if sep and name.strip().lower() == "last-modified":
                value = rest.strip()
    return value


def replication_timestamp(pbf_path: str) -> str:
    """The extract's osmosis_replication_timestamp: when its OpenStreetMap data was cut. "" if the
    file does not say."""
    import osmium

    reader = osmium.io.Reader(pbf_path, osmium.osm.osm_entity_bits.NOTHING)
    try:
        return reader.header().get("osmosis_replication_timestamp")
    finally:
        reader.close()


def record(pbf: str, md5: str, headers: str, url: str, region: str) -> dict:
    return {
        "region": region,
        "url": url,
        "md5": read_md5(md5),
        "last_modified": last_modified(headers),
        "osm_timestamp": replication_timestamp(pbf),
    }


def map_notes(map_info: dict, sources: dict, slug: str) -> list[str]:
    """The release notes' lines about the region's offline vector map, map-<slug>.pmtiles."""
    lines = [
        "",
        f"map-{slug}.pmtiles is the offline vector map of the same extract (OpenMapTiles schema "
        f"{map_info.get('schema') or '?'}, zoom {map_info['min_zoom']} to {map_info['max_zoom']}, "
        f"{map_info['bytes']} bytes), built with Planetiler {map_info.get('planetiler') or '?'} from these and the extract:",
        "",
    ]
    for s in sources.get("sources", []):
        if s.get("name") == "planetiler":
            continue
        how = "matched its pinned SHA-256" if s.get("pinned") else (
            "rebuilt from OpenStreetMap daily, so not pinnable; as downloaded"
            + (f", published {s['last_modified']}" if s.get("last_modified") else ""))
        lines.append(f"- {s['url']}: SHA-256 {s['sha256']}, {how}")
    lines += [
        "",
        f"map-{slug}.pmtiles.sha256.sig is the asset key's signature of its checksum; the app checks both before it uses the map.",
        "Vector tiles (c) OpenMapTiles (CC-BY 4.0), map data (c) OpenStreetMap contributors (ODbL).",
    ]
    return lines


def notes(info: dict, slug: str, run_id: str, sha: str, map_info: dict | None = None, sources: dict | None = None) -> str:
    extra = map_notes(map_info, sources or {}, slug) if map_info is not None else []
    return "\n".join([
        f"Road graph (format v2) for `{info['region']}`, built from the Geofabrik extract",
        f"by run {run_id} of {sha}, with the plate readers (ALPR) mapped in the same",
        f"extract as cameras-{slug}.json.gz. Rebuilt daily. Map data (c) OpenStreetMap contributors, ODbL.",
        "",
        "The extract it was built from:",
        "",
        f"- {info['url']}",
        f"- OpenStreetMap data as of {info['osm_timestamp'] or '(not stated in the extract)'}",
        f"- published by Geofabrik {info['last_modified'] or '(no date given by the server)'}",
        f"- MD5 {info['md5']}, as Geofabrik publishes it beside the file; the download matched it",
        "",
        f"graph-{slug}.agr.gz.sha256.sig and cameras-{slug}.json.gz.sig are Ed25519 signatures by the asset key",
        "(android/asset-signing.pub). They show that this repository's Maps workflow published these files;",
        "they do not show that the extract is OpenStreetMap's, since its MD5 comes from the same server as the file.",
    ] + extra) + "\n"


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="Record what a road graph was built from, and write its release notes.")
    sub = ap.add_subparsers(dest="command", required=True)
    rec = sub.add_parser("record")
    rec.add_argument("--pbf", required=True)
    rec.add_argument("--md5", required=True)
    rec.add_argument("--headers", required=True)
    rec.add_argument("--url", required=True)
    rec.add_argument("--region", required=True)
    rec.add_argument("--out", required=True)
    nt = sub.add_parser("notes")
    nt.add_argument("info")
    nt.add_argument("--slug", required=True)
    nt.add_argument("--run-id", required=True)
    nt.add_argument("--sha", required=True)
    nt.add_argument("--map", help="pmtiles_info.py check's record of the region's vector map")
    nt.add_argument("--sources", help="map_sources.py fetch's record of what the vector map was built with")
    args = ap.parse_args(argv)
    if args.command == "record":
        info = record(args.pbf, args.md5, args.headers, args.url, args.region)
        with open(args.out, "w", encoding="utf-8") as f:
            json.dump(info, f, indent=1, sort_keys=True)
            f.write("\n")
        print(json.dumps(info, sort_keys=True))
        return 0
    with open(args.info, encoding="utf-8") as f:
        info = json.load(f)
    map_info = sources = None
    if args.map:
        with open(args.map, encoding="utf-8") as f:
            map_info = json.load(f)
        if args.sources:
            with open(args.sources, encoding="utf-8") as f:
                sources = json.load(f)
    sys.stdout.write(notes(info, args.slug, args.run_id, args.sha, map_info, sources))
    return 0


if __name__ == "__main__":
    sys.exit(main())
