#!/usr/bin/env python3
"""A release's versionCode sits in version order among the releases already published.

Android and F-Droid treat the higher versionCode as the newer app: a phone updates only
to a higher one, and F-Droid offers the highest. So versionCodes have to rank the way
versions do. That holds without thought while every tag comes from main and goes up by
one, but not for a fix to the previous minor version released after the next one (a
3.0.x after 3.1.0, SECURITY.md "What is supported"): it needs a code above every 3.0.x
before it and below 3.1.0's.

docs/PROCESS.md ("Versions") makes room for that: the first tag of a new minor version
(its first beta, release candidate or the release itself) takes the next multiple of 100,
leaving the codes below it for the line before. This checks, for the tag being released:

  - its versionCode is above that of every published release with a lower version and
    below that of every published release with a higher version (never equal to either);
  - when it is the first published tag of its minor version and an older minor version
    has been published, its versionCode is a multiple of 100.

Versions are ordered as in semantic versioning: 3.0.0-beta.10 < 3.0.0-rc.1 < 3.0.0 <
3.0.1 < 3.1.0-beta.1. Tags that are not versions (keys, relays, ioc, maps-...) are
ignored. The published releases' versionCodes are read from android/app/build.gradle.kts
at each one's tag, through the GitHub API (gh). Exits 1 with the reasons when a rule is
broken, or when a published release's versionCode cannot be read.

Usage: version_code_check.py --tag vX.Y.Z[-rc.N] --gradle android/app/build.gradle.kts --repo OWNER/NAME
"""
from __future__ import annotations

import argparse
import re
import subprocess
import sys
from typing import Dict, List, Optional, Tuple

TAG_RE = re.compile(r"^v(\d+)\.(\d+)\.(\d+)(?:-(alpha|beta|rc)\.(\d+))?$")
STAGES = {"alpha": 0, "beta": 1, "rc": 2}
FINAL = 3
CODE_RE = re.compile(r"^\s*versionCode\s*=\s*(\d+)\s*$", re.M)
LINE_STEP = 100
GRADLE = "android/app/build.gradle.kts"

Key = Tuple[int, int, int, int, int]


def version_key(tag: str) -> Optional[Key]:
    """The tag's place in version order, or None for a tag that is not a version."""
    m = TAG_RE.match(tag)
    if not m:
        return None
    major, minor, patch, stage, n = m.groups()
    if stage is None:
        return (int(major), int(minor), int(patch), FINAL, 0)
    return (int(major), int(minor), int(patch), STAGES[stage], int(n))


def version_code(gradle_text: str) -> Optional[int]:
    """The first versionCode the build file sets."""
    m = CODE_RE.search(gradle_text)
    return int(m.group(1)) if m else None


def check(tag: str, code: int, published: Dict[str, int]) -> List[str]:
    """What is wrong with releasing `tag` as `code`, given the published releases' codes."""
    new = version_key(tag)
    if new is None:
        return [f"{tag} is not a version tag"]
    errors = []
    others = {t: c for t, c in published.items() if t != tag and version_key(t) is not None}
    for t, c in sorted(others.items(), key=lambda tc: version_key(tc[0])):
        old = version_key(t)
        if old < new and not c < code:
            errors.append(f"{t} ({c}) is an older version, so {tag} needs a versionCode above {c}, not {code}")
        elif old > new and not c > code:
            errors.append(f"{t} ({c}) is a newer version, so {tag} needs a versionCode below {c}, not {code}")
    line = new[:2]
    same_line = [t for t in others if version_key(t)[:2] == line]
    older_lines = [t for t in others if version_key(t)[:2] < line]
    if not same_line and older_lines and code % LINE_STEP:
        above = max(others[t] for t in older_lines)
        nxt = (above // LINE_STEP + 1) * LINE_STEP
        errors.append(
            f"{tag} is the first tag of {line[0]}.{line[1]}, so its versionCode is the next multiple "
            f"of {LINE_STEP} ({nxt}), leaving the codes below it for fixes to the version before "
            f"(docs/PROCESS.md, Versions), not {code}"
        )
    return errors


def _gh(*args: str) -> str:
    return subprocess.run(["gh", *args], check=True, capture_output=True, text=True).stdout


def published_codes(repo: str) -> Dict[str, int]:
    """Each published release that is a version, with the versionCode its tag builds."""
    tags = _gh("api", "--paginate", f"repos/{repo}/releases",
               "--jq", ".[] | select(.draft | not) | .tag_name").split()
    codes = {}
    for tag in tags:
        if version_key(tag) is None:
            continue
        text = _gh("api", "-H", "Accept: application/vnd.github.raw",
                   f"repos/{repo}/contents/{GRADLE}?ref=refs/tags/{tag}")
        code = version_code(text)
        if code is None:
            raise ValueError(f"no versionCode in {GRADLE} at {tag}")
        codes[tag] = code
    return codes


def main(argv: Optional[List[str]] = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--tag", required=True)
    ap.add_argument("--gradle", required=True)
    ap.add_argument("--repo", required=True)
    args = ap.parse_args(argv)
    with open(args.gradle, encoding="utf-8") as f:
        code = version_code(f.read())
    if code is None:
        print(f"::error::no versionCode in {args.gradle}")
        return 1
    try:
        published = published_codes(args.repo)
    except (subprocess.CalledProcessError, ValueError) as e:
        detail = e.stderr.strip() if isinstance(e, subprocess.CalledProcessError) else str(e)
        print(f"::error::could not read the published releases' versionCodes: {detail}")
        return 1
    errors = check(args.tag, code, published)
    for e in errors:
        print(f"::error::{e}")
    if errors:
        return 1
    print(f"{args.tag} ({code}) is in version order among {len(published)} published releases")
    return 0


if __name__ == "__main__":
    sys.exit(main())
