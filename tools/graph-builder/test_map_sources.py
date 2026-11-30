"""map_sources.py against a local server: a pinned file must match its SHA-256 or nothing is kept;
an unpinned one is kept and its hash recorded; and the committed manifest is one the workflow can use."""
import functools
import hashlib
import http.server
import json
import os
import sys
import threading
from datetime import datetime, timezone
from pathlib import Path

import pytest

sys.path.insert(0, str(Path(__file__).resolve().parent))
import map_sources  # noqa: E402

MANIFEST = Path(__file__).resolve().parent / "map-sources.json"


@pytest.fixture
def server(tmp_path):
    www = tmp_path / "www"
    www.mkdir()

    class Handler(http.server.SimpleHTTPRequestHandler):
        def log_message(self, *a, **k):
            pass

    httpd = http.server.ThreadingHTTPServer(("127.0.0.1", 0), functools.partial(Handler, directory=str(www)))
    threading.Thread(target=httpd.serve_forever, daemon=True).start()
    yield www, f"http://127.0.0.1:{httpd.server_address[1]}"
    httpd.shutdown()
    httpd.server_close()


def sha(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def test_a_pinned_file_that_matches_is_kept_and_recorded(server, tmp_path):
    www, base = server
    (www / "ne.zip").write_bytes(b"natural earth")
    src = map_sources.Source("natural_earth", f"{base}/ne.zip", "ne.zip", sha(b"natural earth"))
    rec = map_sources.download(src, tmp_path / "out", retries=0, delay=0)
    assert (tmp_path / "out" / "ne.zip").read_bytes() == b"natural earth"
    assert rec["pinned"] is True and rec["sha256"] == sha(b"natural earth") and rec["bytes"] == 13
    assert not (tmp_path / "out" / "ne.zip.part").exists()


def test_a_pinned_file_that_differs_is_refused_and_not_kept(server, tmp_path):
    www, base = server
    (www / "ne.zip").write_bytes(b"something else")
    src = map_sources.Source("natural_earth", f"{base}/ne.zip", "ne.zip", sha(b"natural earth"))
    with pytest.raises(ValueError, match="not the pinned"):
        map_sources.download(src, tmp_path / "out", retries=0, delay=0)
    assert list((tmp_path / "out").iterdir()) == []


def test_an_unpinned_file_is_kept_with_its_hash_and_date(server, tmp_path):
    www, base = server
    (www / "water.zip").write_bytes(b"today's sea")
    # The server dates a file by its modification time.
    stamp = datetime(2026, 11, 30, 2, 1, 23, tzinfo=timezone.utc).timestamp()
    os.utime(www / "water.zip", (stamp, stamp))
    src = map_sources.Source("water_polygons", f"{base}/water.zip", "water.zip", None)
    rec = map_sources.download(src, tmp_path / "out", retries=0, delay=0)
    assert rec == {
        "name": "water_polygons", "url": f"{base}/water.zip", "file": "water.zip", "sha256": sha(b"today's sea"),
        "bytes": 11, "pinned": False, "last_modified": "Mon, 30 Nov 2026 02:01:23 GMT",
    }


def test_a_missing_file_fails_at_once(server, tmp_path):
    _, base = server
    src = map_sources.Source("lake_centerlines", f"{base}/gone.zip", "gone.zip", "0" * 64)
    with pytest.raises(Exception, match="404"):
        map_sources.download(src, tmp_path / "out", retries=3, delay=60)
    assert not (tmp_path / "out" / "gone.zip").exists()


def test_fetch_through_the_command_line_writes_the_record(server, tmp_path):
    www, base = server
    (www / "a.jar").write_bytes(b"jar")
    manifest = tmp_path / "m.json"
    manifest.write_text(json.dumps({"sources": [
        {"name": "planetiler", "url": f"{base}/a.jar", "file": "a.jar", "sha256": sha(b"jar")},
    ]}))
    # The command line accepts https only; the test server is http, so parse with allow_http.
    sources = map_sources.load_manifest(str(manifest), allow_http=True)
    record = map_sources.fetch_all(sources, tmp_path / "out", retries=0, delay=0)
    assert [r["file"] for r in record["sources"]] == ["a.jar"]
    with pytest.raises(ValueError, match="https"):
        map_sources.main(["check", "--manifest", str(manifest)])


@pytest.mark.parametrize("bad, why", [
    ({"name": "x", "url": "https://h/f", "file": "f"}, "must be given"),
    ({"name": "x", "url": "https://h/f", "file": "../f", "sha256": None}, "plain file name"),
    ({"name": "x", "url": "ftp://h/f", "file": "f", "sha256": None}, "https"),
    ({"name": "x", "url": "https://h/f", "file": "f", "sha256": "ABC"}, "64 lowercase"),
    ({"name": "X y", "url": "https://h/f", "file": "f", "sha256": None}, "valid name"),
])
def test_a_bad_manifest_entry_is_refused(bad, why):
    with pytest.raises(ValueError, match=why):
        map_sources.parse_manifest({"sources": [bad]})


def test_two_sources_cannot_share_a_file():
    entry = {"name": "a", "url": "https://h/f", "file": "f", "sha256": None}
    with pytest.raises(ValueError, match="twice"):
        map_sources.parse_manifest({"sources": [entry, dict(entry, name="b")]})


def test_the_committed_manifest_pins_everything_but_the_water_polygons():
    sources = map_sources.load_manifest(str(MANIFEST))
    assert {s.name for s in sources} == {"planetiler", "natural_earth", "lake_centerlines", "water_polygons"}
    assert [s.name for s in sources if not s.pinned] == ["water_polygons"]
    # Planetiler is pinned to one release, by version in its address as well as by hash.
    jar = next(s for s in sources if s.name == "planetiler")
    assert "/download/v0.10.2/" in jar.url
