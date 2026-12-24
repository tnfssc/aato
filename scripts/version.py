#!/usr/bin/env python3
"""Aato Android version resolver (Obtainium-native SemVer + monotonic versionCode).

Scheme (verified against Obtainium's strict standard-version regex):
  - Stable:  tag vX.Y.Z           -> versionName = X.Y.Z,          versionCode = base + 999
  - Nightly: tag vX.Y.Z-nightlyN  -> versionName = X.Y.Z-nightlyN, versionCode = base + N (1..998)
  - Dev:     (local build)        -> versionName = X.Y.Z-dev,      versionCode = base + 1

Where base = 1_000_000_000 + X * 10_000_000 + Y * 100_000 + Z * 1_000.
"""

import argparse
import json
import os
import re
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
VERSION_FILE = ROOT / "AATO_VERSION"
STABLE_RE = re.compile(r"^v?(\d+)\.(\d+)\.(\d+)$")
NIGHTLY_RE = re.compile(r"^v(\d+)\.(\d+)\.(\d+)-nightly\.?(\d+)$")
INT32_MAX = 2_147_483_647


def read_version(path: Path = VERSION_FILE) -> tuple[int, int, int]:
    raw = path.read_text(encoding="utf-8").strip()
    m = STABLE_RE.match(raw)
    if not m:
        raise ValueError(f"Invalid AATO_VERSION '{raw}' (expected X.Y.Z)")
    return tuple(int(g) for g in m.groups())  # type: ignore[return-value]


def compute_version_code(major: int, minor: int, patch: int, nightly: int | None) -> int:
    if not (0 <= major <= 99 and 0 <= minor <= 99 and 0 <= patch <= 99):
        raise ValueError(f"Version out of range: {major}.{minor}.{patch}")
    if nightly is not None and not (1 <= nightly <= 998):
        raise ValueError(f"Nightly number out of range: {nightly}")
    base = 1_000_000_000 + major * 10_000_000 + minor * 100_000 + patch * 1_000
    code = base + (999 if nightly is None else nightly)
    assert code <= INT32_MAX
    return code


def resolve_dev(ver: tuple[int, int, int]) -> dict[str, str]:
    maj, mn, pat = ver
    name = f"{maj}.{mn}.{pat}-dev"
    return {"tag": f"v{name}", "version_name": name, "version_code": str(compute_version_code(maj, mn, pat, 1))}


def resolve_stable(tag: str) -> dict[str, str]:
    m = re.match(r"^v(\d+)\.(\d+)\.(\d+)$", tag)
    if not m:
        raise ValueError(f"Stable tag '{tag}' must match vX.Y.Z")
    maj, mn, pat = (int(g) for g in m.groups())
    name = f"{maj}.{mn}.{pat}"
    return {"tag": f"v{name}", "version_name": name, "version_code": str(compute_version_code(maj, mn, pat, None))}


def resolve_nightly(ver: tuple[int, int, int], existing_tags: list[str]) -> dict[str, str]:
    maj, mn, pat = ver
    highest_stable = None
    for t in existing_tags:
        m = re.match(r"^v(\d+)\.(\d+)\.(\d+)$", t.strip())
        if m:
            v = (int(m.group(1)), int(m.group(2)), int(m.group(3)))
            if highest_stable is None or v > highest_stable:
                highest_stable = v
    if highest_stable is not None and (maj, mn, pat) <= highest_stable:
        maj, mn, pat = highest_stable[0], highest_stable[1], highest_stable[2] + 1
    max_n = 0
    for t in existing_tags:
        m = NIGHTLY_RE.match(t.strip())
        if m and (int(m.group(1)), int(m.group(2)), int(m.group(3))) == (maj, mn, pat):
            max_n = max(max_n, int(m.group(4)))
    next_n = max_n + 1
    name = f"{maj}.{mn}.{pat}-nightly{next_n}"
    return {"tag": f"v{name}", "version_name": name, "version_code": str(compute_version_code(maj, mn, pat, next_n))}


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("mode", choices=["dev", "stable", "nightly"])
    ap.add_argument("tag", nargs="?")
    ap.add_argument("--existing-tags", default="")
    ap.add_argument("--format", choices=["shell", "json"], default="shell")
    args = ap.parse_args()
    if args.mode == "dev":
        res = resolve_dev(read_version())
    elif args.mode == "stable":
        if not args.tag:
            ap.error("stable requires vX.Y.Z")
        res = resolve_stable(args.tag)
    else:
        tags = [t.strip() for t in args.existing_tags.split(",") if t.strip()]
        res = resolve_nightly(read_version(), tags)
    if args.format == "json":
        print(json.dumps(res))
    else:
        for k, v in res.items():
            print(f"{k.upper()}={v}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
