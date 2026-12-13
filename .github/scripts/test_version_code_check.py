"""version_code_check.py: version order, versionCode order, and the gap a new minor version leaves."""
import importlib.util
import pathlib
import sys

HERE = pathlib.Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location("version_code_check", HERE / "version_code_check.py")
vc = importlib.util.module_from_spec(spec)
sys.modules["version_code_check"] = vc
spec.loader.exec_module(vc)

# What is published today, as each tag builds it (beta.3 and beta.4 share 23).
TODAY = {f"v3.0.0-beta.{n}": c for n, c in
         [(1, 21), (2, 22), (3, 23), (4, 23), (5, 24), (6, 25), (7, 27), (8, 28), (9, 29), (10, 30)]}
TODAY.update({"keys": 1, "relays": 1, "ioc": 1, "maps-north-america-us-ohio": 1, "workzones": 1})


def test_version_order():
    tags = ["v3.1.0-beta.1", "v3.0.0", "v3.0.0-rc.2", "v3.0.0-beta.10", "v3.0.0-rc.1",
            "v3.0.1", "v3.0.0-beta.9", "v3.0.0-alpha.1", "v3.10.0", "v3.9.0", "v4.0.0-rc.1"]
    assert sorted(tags, key=vc.version_key) == [
        "v3.0.0-alpha.1", "v3.0.0-beta.9", "v3.0.0-beta.10", "v3.0.0-rc.1", "v3.0.0-rc.2",
        "v3.0.0", "v3.0.1", "v3.1.0-beta.1", "v3.9.0", "v3.10.0", "v4.0.0-rc.1"]


def test_not_versions():
    for tag in ["keys", "ioc", "v3.0", "v3.0.0-rc", "v3.0.0-rc.1x", "3.0.0", "v3.0.0-gamma.1"]:
        assert vc.version_key(tag) is None, tag


def test_version_code_from_the_build_file():
    text = 'android {\n    defaultConfig {\n        versionCode = 30\n        versionName = "3.0.0-beta.10"\n'
    assert vc.version_code(text) == 30
    assert vc.version_code("versionName = \"x\"\n") is None


def test_the_next_tags_on_main():
    assert vc.check("v3.0.0-rc.1", 31, TODAY) == []
    published = dict(TODAY, **{"v3.0.0-rc.1": 31, "v3.0.0-rc.2": 32})
    assert vc.check("v3.0.0", 33, published) == []
    assert vc.check("v3.0.1", 34, dict(published, **{"v3.0.0": 33})) == []


def test_a_rerun_of_the_same_tag():
    assert vc.check("v3.0.0-beta.10", 30, TODAY) == []


def test_too_low_or_equal():
    assert vc.check("v3.0.0-rc.1", 30, TODAY)  # beta.10 is 30
    assert vc.check("v3.0.0-rc.1", 29, TODAY)


def test_the_first_tag_of_a_new_minor_version_leaves_room():
    published = dict(TODAY, **{"v3.0.0": 33, "v3.0.1": 34})
    errors = vc.check("v3.1.0-beta.1", 35, published)
    assert len(errors) == 1 and "(100)" in errors[0]
    assert vc.check("v3.1.0-beta.1", 100, published) == []
    assert vc.check("v3.1.0", 200, published) == []  # any multiple of 100 above leaves room
    assert vc.check("v3.1.0-rc.1", 0 + 100, published) == []


def test_later_tags_of_a_line_go_up_by_one_without_the_rule():
    published = dict(TODAY, **{"v3.0.0": 33, "v3.1.0-rc.1": 100})
    assert vc.check("v3.1.0", 101, published) == []


def test_a_fix_to_the_older_line_after_the_newer_one():
    published = dict(TODAY, **{"v3.0.0": 33, "v3.0.1": 34, "v3.1.0-rc.1": 100, "v3.1.0": 101})
    assert vc.check("v3.0.2", 35, published) == []
    # Taking the next code on main instead ranks it above 3.1.0.
    errors = vc.check("v3.0.2", 102, published)
    assert len(errors) == 2 and all("below" in e for e in errors)
    # Not above the 3.0.x before it.
    assert vc.check("v3.0.2", 34, published)


def test_a_new_minor_version_with_no_room_is_caught_at_its_first_tag():
    published = dict(TODAY, **{"v3.0.0": 99})
    assert vc.check("v3.1.0-beta.1", 100, published) == []
    errors = vc.check("v3.1.0-beta.1", 101, published)
    assert len(errors) == 1 and "(100)" in errors[0]


def test_a_new_major_version_counts_as_a_new_line():
    published = dict(TODAY, **{"v3.0.0": 33, "v3.1.0": 100})
    assert vc.check("v4.0.0-rc.1", 101, published)
    assert vc.check("v4.0.0-rc.1", 200, published) == []


def test_the_first_line_needs_no_gap():
    assert vc.check("v3.0.0-beta.1", 21, {"keys": 1}) == []


def test_not_a_version_tag():
    assert vc.check("keys", 1, TODAY) == ["keys is not a version tag"]
