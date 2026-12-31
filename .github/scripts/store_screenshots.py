#!/usr/bin/env python3
"""The store screenshots are the app's own Paparazzi renders, copied byte for byte.

fastlane/metadata/android/en-US/images/phoneScreenshots/1.png to 8.png are what F-Droid,
IzzyOnDroid and the Play listing show (docs/DISTRIBUTION.md). Each is a copy of one image
in android/app/src/test/snapshots/images, the screens drawn from test data that the
Android APK workflow verifies on every change. SHOTS below says which.

With no option this checks that every store screenshot is still an exact copy of its
render and exits 1 naming each one that is not; the gate runs it through its test, so a
pull request that records a screen again fails until it copies the new image here too.
With --copy it copies the renders over the store screenshots.

Usage: store_screenshots.py [--copy] [--root REPO]
"""
from __future__ import annotations

import argparse
import pathlib
import shutil
import sys
from typing import List

STORE = pathlib.Path("fastlane/metadata/android/en-US/images/phoneScreenshots")
RENDERS = pathlib.Path("android/app/src/test/snapshots/images")
PREFIX = "app.clairix.screenshots_"

# The store's order: the scan hub, trackers, phone check, Wi-Fi, cell towers, Comms
# setup, the duress phrase and the lock screen. Themed screens use the acid theme.
SHOTS = [
    "ClairixScreensTest_scanHubNeedsALook_scan_hub_acid",
    "AllScreensTest_trackers_trackers",
    "ClairixScreensTest_phoneCheck_phone_check_acid",
    "AllScreensTest_wifiInRange_wifi_in_range",
    "AllScreensTest_cell_cell",
    "ClairixScreensTest_comms_comms_acid",
    "AllScreensTest_duress_duress",
    "ClairixScreensTest_lockScreen_lock_acid",
]


def pairs(root: pathlib.Path):
    """(render, store copy) for each store screenshot, in the store's order."""
    return [(root / RENDERS / f"{PREFIX}{name}.png", root / STORE / f"{i}.png")
            for i, name in enumerate(SHOTS, start=1)]


def problems(root: pathlib.Path) -> List[str]:
    out = []
    for render, store in pairs(root):
        if not render.is_file():
            out.append(f"{render.relative_to(root)} is missing: update SHOTS in {pathlib.Path(__file__).name}")
        elif not store.is_file():
            out.append(f"{store.relative_to(root)} is missing")
        elif render.read_bytes() != store.read_bytes():
            out.append(f"{store.relative_to(root)} is not a copy of {render.name}")
    extra = sorted(p.name for p in (root / STORE).glob("*.png")
                   if p.name not in {f"{i}.png" for i in range(1, len(SHOTS) + 1)})
    for name in extra:
        out.append(f"{STORE / name} is not one of the store screenshots listed in SHOTS")
    return out


def copy(root: pathlib.Path) -> None:
    for render, store in pairs(root):
        shutil.copyfile(render, store)


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--copy", action="store_true", help="copy the renders over the store screenshots")
    ap.add_argument("--root", type=pathlib.Path, default=pathlib.Path(__file__).resolve().parents[2])
    args = ap.parse_args(argv)
    if args.copy:
        copy(args.root)
    found = problems(args.root)
    for p in found:
        print(f"::error::{p}. Run: python3 .github/scripts/store_screenshots.py --copy")
    if found:
        return 1
    print(f"{len(SHOTS)} store screenshots are copies of their renders")
    return 0


if __name__ == "__main__":
    sys.exit(main())
