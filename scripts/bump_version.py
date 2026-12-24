#!/usr/bin/env python3
"""Compute and apply the next stable SemVer version across Aato files."""

import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent


def compute_next(current: str, bump: str, custom: str) -> str:
    clean = custom.strip().lstrip("v")
    if clean:
        if not re.match(r"^\d+\.\d+\.\d+$", clean):
            raise SystemExit(f"Invalid custom version '{clean}' (expected X.Y.Z)")
        return clean
    maj, mn, pat = map(int, current.strip().split("."))
    if bump == "major":
        return f"{maj + 1}.0.0"
    if bump == "minor":
        return f"{maj}.{mn + 1}.0"
    return f"{maj}.{mn}.{pat + 1}"


def apply_version(ver: str, code: str) -> None:
    maj, mn, pat = map(int, ver.split("."))
    next_nightly = f"v{maj}.{mn}.{pat + 1}-nightly1"
    code_fmt = f"{int(code):_}"

    (ROOT / "AATO_VERSION").write_text(f"{ver}\n", encoding="utf-8")

    gradle = ROOT / "app/build.gradle.kts"
    gtxt = gradle.read_text(encoding="utf-8")
    gtxt = re.sub(r'\?: "\d+\.\d+\.\d+"', f'?: "{ver}"', gtxt, count=1)
    gtxt = re.sub(r"\?: [\d_]+", f"?: {code_fmt}", gtxt, count=1)
    gradle.write_text(gtxt, encoding="utf-8")

    web = ROOT / "web/index.html"
    if web.is_file():
        wtxt = web.read_text(encoding="utf-8")
        wtxt = re.sub(r"Stable v\d+\.\d+\.\d+", f"Stable v{ver}", wtxt)
        wtxt = re.sub(r"Installed v\d+\.\d+\.\d+", f"Installed v{ver}", wtxt)
        wtxt = re.sub(r"Up to date · v\d+\.\d+\.\d+", f"Up to date · v{ver}", wtxt)
        wtxt = re.sub(r"v\d+\.\d+\.\d+-nightly1", next_nightly, wtxt)
        web.write_text(wtxt, encoding="utf-8")


if __name__ == "__main__":
    cmd = sys.argv[1]
    if cmd == "next":
        cur = (ROOT / "AATO_VERSION").read_text(encoding="utf-8").strip()
        bump = sys.argv[2] if len(sys.argv) > 2 else "patch"
        custom = sys.argv[3] if len(sys.argv) > 3 else ""
        print(compute_next(cur, bump, custom))
    elif cmd == "apply":
        apply_version(sys.argv[2], sys.argv[3])
    else:
        raise SystemExit("Usage: bump_version.py [next <bump> <custom> | apply <ver> <code>]")
