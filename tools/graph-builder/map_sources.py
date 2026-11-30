#!/usr/bin/env python3
"""Downloads what the offline vector maps are built with, besides the extracts.

usage:
  map_sources.py fetch --manifest map-sources.json --dir DIR --record OUT.json
      Downloads every source the manifest lists into DIR. A source with a "sha256" is pinned:
      a download whose SHA-256 differs is deleted and the run fails. A source whose "sha256" is
      null (the water polygons, rebuilt from OpenStreetMap every day) is kept as it is, and its
      SHA-256, size and Last-Modified date are written to OUT.json with the others', for each
      region's release notes (extract_info.py notes --map).
  map_sources.py check --manifest map-sources.json
      Checks the manifest alone: what the Maps workflow's plan job runs before anything is fetched.

Standard library only: the Maps workflow runs it in a job that installs nothing else.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import sys
import time
import urllib.error
import urllib.request
from dataclasses import dataclass
from pathlib import Path

SHA256_RE = re.compile(r"[0-9a-f]{64}")
FILE_RE = re.compile(r"[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
NAME_RE = re.compile(r"[a-z][a-z0-9_]{0,63}")
CHUNK = 1024 * 1024
USER_AGENT = "Clairix-maps-build (+https://clairix.app)"


@dataclass(frozen=True)
class Source:
    name: str
    url: str
    file: str
    sha256: str | None

    @property
    def pinned(self) -> bool:
        return self.sha256 is not None


def parse_manifest(doc: dict, *, allow_http: bool = False) -> list[Source]:
    """The manifest's sources, or a ValueError saying what is wrong with it. Every URL is https
    (tests pass allow_http for a local server), every file name a plain name, every pin a
    lowercase SHA-256, and no two sources share a name or a file."""
    sources = doc.get("sources")
    if not isinstance(sources, list) or not sources:
        raise ValueError("the manifest lists no sources")
    seen_names: set[str] = set()
    seen_files: set[str] = set()
    out = []
    for i, s in enumerate(sources):
        if not isinstance(s, dict):
            raise ValueError(f"source {i} is not an object")
        name, url, file, sha = s.get("name"), s.get("url"), s.get("file"), s.get("sha256")
        if not isinstance(name, str) or not NAME_RE.fullmatch(name):
            raise ValueError(f"source {i} has no valid name")
        schemes = ("https://", "http://") if allow_http else ("https://",)
        if not isinstance(url, str) or not url.startswith(schemes) or any(c.isspace() for c in url):
            raise ValueError(f"{name}: url must be an https:// address")
        if not isinstance(file, str) or not FILE_RE.fullmatch(file) or file in (".", ".."):
            raise ValueError(f"{name}: file must be a plain file name")
        if sha is not None and (not isinstance(sha, str) or not SHA256_RE.fullmatch(sha)):
            raise ValueError(f"{name}: sha256 must be 64 lowercase hex digits, or null")
        if "sha256" not in s:
            raise ValueError(f"{name}: sha256 must be given, as null when the file cannot be pinned")
        if name in seen_names or file in seen_files:
            raise ValueError(f"{name}: a name or file is listed twice")
        seen_names.add(name)
        seen_files.add(file)
        out.append(Source(name, url, file, sha))
    return out


def load_manifest(path: str, *, allow_http: bool = False) -> list[Source]:
    with open(path, encoding="utf-8") as f:
        return parse_manifest(json.load(f), allow_http=allow_http)


def download(source: Source, directory: Path, *, retries: int = 4, delay: float = 15.0) -> dict:
    """Downloads [source] into [directory] and returns its record. A pinned file whose SHA-256
    does not match is deleted and raises; nothing half-written is left under its name."""
    directory.mkdir(parents=True, exist_ok=True)
    target = directory / source.file
    part = directory / (source.file + ".part")
    last_error: Exception | None = None
    for attempt in range(retries + 1):
        if attempt:
            time.sleep(delay)
        try:
            digest, size, modified = _fetch_once(source.url, part)
            break
        except (urllib.error.URLError, OSError) as e:
            # An HTTP error status is an answer, and asking again will not change it.
            if isinstance(e, urllib.error.HTTPError) and e.code < 500:
                part.unlink(missing_ok=True)
                raise
            last_error = e
    else:
        part.unlink(missing_ok=True)
        raise RuntimeError(f"{source.name}: {source.url} could not be downloaded: {last_error}")
    if source.pinned and digest != source.sha256:
        part.unlink(missing_ok=True)
        raise ValueError(f"{source.name}: {source.url} has SHA-256 {digest}, not the pinned {source.sha256}")
    os.replace(part, target)
    return {
        "name": source.name,
        "url": source.url,
        "file": source.file,
        "sha256": digest,
        "bytes": size,
        "pinned": source.pinned,
        "last_modified": modified,
    }


def _fetch_once(url: str, out: Path) -> tuple[str, int, str]:
    sha = hashlib.sha256()
    size = 0
    request = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    with urllib.request.urlopen(request, timeout=60) as res, open(out, "wb") as f:
        modified = res.headers.get("Last-Modified", "") or ""
        expected = res.headers.get("Content-Length")
        while True:
            block = res.read(CHUNK)
            if not block:
                break
            sha.update(block)
            size += len(block)
            f.write(block)
    if expected is not None and expected.isdigit() and int(expected) != size:
        raise OSError(f"{url} was cut short: {size} of {expected} bytes")
    return sha.hexdigest(), size, modified


def fetch_all(sources: list[Source], directory: Path, **kwargs) -> dict:
    return {"sources": [download(s, directory, **kwargs) for s in sources]}


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="Download and check what the offline vector maps are built with.")
    sub = ap.add_subparsers(dest="command", required=True)
    fe = sub.add_parser("fetch")
    fe.add_argument("--manifest", required=True)
    fe.add_argument("--dir", required=True)
    fe.add_argument("--record", required=True)
    ch = sub.add_parser("check")
    ch.add_argument("--manifest", required=True)
    args = ap.parse_args(argv)
    sources = load_manifest(args.manifest)
    if args.command == "check":
        print(f"{len(sources)} sources, {sum(s.pinned for s in sources)} pinned")
        return 0
    record = fetch_all(sources, Path(args.dir))
    with open(args.record, "w", encoding="utf-8") as f:
        json.dump(record, f, indent=1, sort_keys=True)
        f.write("\n")
    for r in record["sources"]:
        state = "matches its pin" if r["pinned"] else "recorded (not pinnable)"
        print(f"{r['file']}: {r['bytes']} bytes, sha256 {r['sha256']}, {state}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
