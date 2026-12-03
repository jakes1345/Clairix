"""fetch_extract.sh against a local server: a refused connection, or an extract that never
matches its MD5, sends a region to a new runner (exit 75); an HTTP error does not. An extract
that does not match is downloaded again, and its MD5 is read from beside the file it was
redirected to where that server has one."""
import functools
import hashlib
import http.server
import os
import socket
import subprocess
import threading
from pathlib import Path

import pytest

SCRIPT = Path(__file__).resolve().parent / "fetch_extract.sh"
PBF = b"\x00\x00\x00\x0dnot a real pbf, only bytes to hash"


@pytest.fixture
def server(tmp_path):
    """An HTTP server for tmp_path/www, as Geofabrik lays out an extract and its MD5."""
    www = tmp_path / "www"
    www.mkdir()
    handler = functools.partial(http.server.SimpleHTTPRequestHandler, directory=str(www))
    handler.log_message = lambda *a, **k: None
    httpd = http.server.ThreadingHTTPServer(("127.0.0.1", 0), handler)
    threading.Thread(target=httpd.serve_forever, daemon=True).start()
    yield www, f"http://127.0.0.1:{httpd.server_address[1]}"
    httpd.shutdown()
    httpd.server_close()


def closed_port() -> int:
    s = socket.socket()
    s.bind(("127.0.0.1", 0))
    port = s.getsockname()[1]
    s.close()
    return port


def run(url: str, out: Path) -> subprocess.CompletedProcess:
    env = dict(os.environ, FETCH_RETRIES="1", FETCH_RETRY_DELAY="0", MD5_TRIES="3", MD5_RETRY_DELAY="0")
    return subprocess.run(["bash", str(SCRIPT), url, str(out)], env=env, capture_output=True, text=True, timeout=120)


def publish(www: Path, md5: str | None = None) -> None:
    (www / "ohio-latest.osm.pbf").write_bytes(PBF)
    digest = md5 if md5 is not None else hashlib.md5(PBF).hexdigest()
    (www / "ohio-latest.osm.pbf.md5").write_text(f"{digest}  ohio-latest.osm.pbf\n")


def test_an_extract_whose_md5_matches_is_kept(server, tmp_path):
    www, base = server
    publish(www)
    out = tmp_path / "out"
    r = run(f"{base}/ohio-latest.osm.pbf", out)
    assert r.returncode == 0, r.stderr
    assert (out / "region.osm.pbf").read_bytes() == PBF
    assert (out / "region.osm.pbf.md5").read_text().startswith(hashlib.md5(PBF).hexdigest())
    assert "200" in (out / "region.headers").read_text().splitlines()[0]


def test_a_refused_connection_asks_for_a_new_runner(tmp_path):
    r = run(f"http://127.0.0.1:{closed_port()}/ohio-latest.osm.pbf", tmp_path / "out")
    assert r.returncode == 75, r.stderr
    assert "Could not reach" in r.stderr


def test_an_unresolvable_host_asks_for_a_new_runner(tmp_path):
    # .invalid never resolves (RFC 6761).
    r = run("http://download.geofabrik.invalid/ohio-latest.osm.pbf", tmp_path / "out")
    assert r.returncode == 75, r.stderr


def test_a_missing_extract_is_a_real_failure(server, tmp_path):
    _, base = server
    r = run(f"{base}/north-america/us/nowhere-latest.osm.pbf", tmp_path / "out")
    assert r.returncode == 22, r.stderr


def test_a_missing_md5_is_a_real_failure(server, tmp_path):
    www, base = server
    publish(www)
    (www / "ohio-latest.osm.pbf.md5").unlink()
    r = run(f"{base}/ohio-latest.osm.pbf", tmp_path / "out")
    assert r.returncode == 22, r.stderr


def test_an_md5_that_never_matches_asks_for_a_new_runner(server, tmp_path):
    www, base = server
    publish(www, md5="0" * 32)
    r = run(f"{base}/ohio-latest.osm.pbf", tmp_path / "out")
    assert r.returncode == 75, r.stderr
    assert "did not match its MD5 in 3 downloads" in r.stderr
    assert r.stderr.count("downloading both again") == 2


class Flaky(http.server.SimpleHTTPRequestHandler):
    """Serves the extract's MD5 wrong the first time it is asked for, then right: two copies of
    the extract that briefly disagree."""

    md5_asks = 0

    def do_GET(self):
        if self.path.endswith(".md5"):
            type(self).md5_asks += 1
            if type(self).md5_asks == 1:
                body = b"0" * 32 + b"  ohio-latest.osm.pbf\n"
                self.send_response(200)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
                return
        super().do_GET()

    def log_message(self, *a, **k):
        pass


def serve(handler_cls, www):
    handler = functools.partial(handler_cls, directory=str(www))
    httpd = http.server.ThreadingHTTPServer(("127.0.0.1", 0), handler)
    threading.Thread(target=httpd.serve_forever, daemon=True).start()
    return httpd, f"http://127.0.0.1:{httpd.server_address[1]}"


def test_an_extract_that_matches_on_a_second_download_is_kept(tmp_path):
    www = tmp_path / "www"
    www.mkdir()
    publish(www)
    Flaky.md5_asks = 0
    httpd, base = serve(Flaky, www)
    try:
        out = tmp_path / "out"
        r = run(f"{base}/ohio-latest.osm.pbf", out)
    finally:
        httpd.shutdown()
        httpd.server_close()
    assert r.returncode == 0, r.stderr
    assert r.stderr.count("downloading both again") == 1
    assert (out / "region.osm.pbf.md5").read_text().startswith(hashlib.md5(PBF).hexdigest())


class Redirecting(http.server.SimpleHTTPRequestHandler):
    """download.geofabrik.de's habit: the -latest names redirect to the file that holds them,
    which here sits under mirror/ with its own MD5 beside it."""

    def do_GET(self):
        if self.path == "/ohio-latest.osm.pbf":
            self.send_response(302)
            self.send_header("Location", "/mirror/ohio-261202.osm.pbf")
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        super().do_GET()

    def log_message(self, *a, **k):
        pass


def mirror(www: Path, md5_beside_it: bool) -> None:
    (www / "mirror").mkdir()
    (www / "mirror" / "ohio-261202.osm.pbf").write_bytes(PBF)
    if md5_beside_it:
        (www / "mirror" / "ohio-261202.osm.pbf.md5").write_text(
            f"{hashlib.md5(PBF).hexdigest()}  ohio-261202.osm.pbf\n")


def test_the_md5_comes_from_beside_the_file_the_extract_came_from(tmp_path):
    www = tmp_path / "www"
    www.mkdir()
    mirror(www, md5_beside_it=True)
    # The MD5 beside the -latest name is another copy's: using it would fail every download.
    (www / "ohio-latest.osm.pbf.md5").write_text("0" * 32 + "  ohio-latest.osm.pbf\n")
    httpd, base = serve(Redirecting, www)
    try:
        out = tmp_path / "out"
        r = run(f"{base}/ohio-latest.osm.pbf", out)
    finally:
        httpd.shutdown()
        httpd.server_close()
    assert r.returncode == 0, r.stderr
    assert "Extract from " + base + "/mirror/ohio-261202.osm.pbf" in r.stderr
    assert "MD5 from " + base + "/mirror/ohio-261202.osm.pbf.md5" in r.stderr
    assert "downloading both again" not in r.stderr


class RedirectingNoMirrorMd5(Redirecting):
    """As Redirecting, but the mirror keeps no MD5, so the -latest one is the only one."""

    def do_GET(self):
        if self.path == "/ohio-latest.osm.pbf.md5":
            body = f"{hashlib.md5(PBF).hexdigest()}  ohio-latest.osm.pbf\n".encode()
            self.send_response(200)
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return
        super().do_GET()


def test_without_an_md5_beside_the_mirror_the_published_one_is_used(tmp_path):
    www = tmp_path / "www"
    www.mkdir()
    mirror(www, md5_beside_it=False)
    httpd, base = serve(RedirectingNoMirrorMd5, www)
    try:
        out = tmp_path / "out"
        r = run(f"{base}/ohio-latest.osm.pbf", out)
    finally:
        httpd.shutdown()
        httpd.server_close()
    assert r.returncode == 0, r.stderr
    assert "MD5 from " + base + "/ohio-latest.osm.pbf.md5" in r.stderr
