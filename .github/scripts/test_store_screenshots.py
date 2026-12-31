"""store_screenshots.py over a small made-up repository, and over this one."""
import importlib.util
import pathlib
import sys

HERE = pathlib.Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location("store_screenshots", HERE / "store_screenshots.py")
ss = importlib.util.module_from_spec(spec)
sys.modules["store_screenshots"] = ss
spec.loader.exec_module(ss)


def fake_repo(tmp_path):
    (tmp_path / ss.RENDERS).mkdir(parents=True)
    (tmp_path / ss.STORE).mkdir(parents=True)
    for i, name in enumerate(ss.SHOTS, start=1):
        (tmp_path / ss.RENDERS / f"{ss.PREFIX}{name}.png").write_bytes(f"render {i}".encode())
        (tmp_path / ss.STORE / f"{i}.png").write_bytes(f"render {i}".encode())
    return tmp_path


def test_this_repository():
    root = HERE.parents[1]
    assert ss.problems(root) == [], "run: python3 .github/scripts/store_screenshots.py --copy"


def test_copies_pass(tmp_path):
    assert ss.problems(fake_repo(tmp_path)) == []


def test_a_render_recorded_again_without_a_new_copy(tmp_path):
    root = fake_repo(tmp_path)
    (root / ss.RENDERS / f"{ss.PREFIX}{ss.SHOTS[5]}.png").write_bytes(b"recorded again")
    found = ss.problems(root)
    assert len(found) == 1 and "6.png is not a copy" in found[0]
    ss.copy(root)
    assert ss.problems(root) == []


def test_a_render_renamed_or_removed(tmp_path):
    root = fake_repo(tmp_path)
    (root / ss.RENDERS / f"{ss.PREFIX}{ss.SHOTS[0]}.png").unlink()
    found = ss.problems(root)
    assert len(found) == 1 and "is missing: update SHOTS" in found[0]


def test_a_store_screenshot_missing_or_extra(tmp_path):
    root = fake_repo(tmp_path)
    (root / ss.STORE / "8.png").unlink()
    (root / ss.STORE / "9.png").write_bytes(b"x")
    found = ss.problems(root)
    assert any("8.png is missing" in f for f in found)
    assert any("9.png is not one of" in f for f in found)
