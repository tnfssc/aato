#!/usr/bin/env python3
"""Verify Aato's compiled bytecode (:core JAR and/or APK DEX) stays Android API 31+ safe.

Android Lint on :app does not inspect pure-JVM :core modules compiled against JDK 21,
so Java 11+ stdlib methods absent from Android (e.g. Files.writeString) or API 33+
overloads (e.g. URLDecoder.decode(String, Charset)) can silently ship and crash at
runtime on API 31 devices (such as HarmonyOS 4.3).

Usage:
  python3 scripts/check_api_compat.py --min-sdk 31 --jar core/build/libs/core.jar
  python3 scripts/check_api_compat.py --min-sdk 31 --apk app/build/outputs/apk/debug/app-debug.apk
"""

import argparse
import glob
import os
import pathlib
import re
import shutil
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET
import zipfile

PLATFORM_PREFIXES = (
    "android/",
    "java/",
    "javax/",
    "dalvik/",
    "org/json/",
    "org/w3c/",
    "org/xml/",
    "org/xmlpull/",
)

# Public StringBuilder/StringBuffer methods inherited from package-private AbstractStringBuilder,
# which Android's public api-versions.xml omits from StringBuilder's own method list.
ABSTRACT_SB_METHODS = {
    "append", "appendCodePoint", "capacity", "charAt", "chars", "codePointAt",
    "codePointBefore", "codePointCount", "codePoints", "delete", "deleteCharAt",
    "ensureCapacity", "getChars", "indexOf", "insert", "lastIndexOf", "length",
    "offsetByCodePoints", "replace", "reverse", "setCharAt", "setLength",
    "subSequence", "substring", "toString", "trimToSize",
}

# Explicit SDK_INT-guarded Android API > 31 usages in page/sharath/aato/.
# Any new API > 31 call must be guarded with Build.VERSION.SDK_INT and listed here.
GUARDED_APP_CALLS = {
    # AatoAccessibilityService: SDK_INT >= 34 (isAccessibilityDataSensitive), SDK_INT >= 36 (getChecked)
    ("page/sharath/aato/service/AatoAccessibilityService", "android/view/accessibility/AccessibilityNodeInfo", "isAccessibilityDataSensitive"),
    ("page/sharath/aato/service/AatoAccessibilityService", "android/view/accessibility/AccessibilityNodeInfo", "getChecked"),
    # AatoAgentService: SDK_INT >= 36 (Promoted Live Update ProgressStyle)
    ("page/sharath/aato/service/AatoAgentService", "android/app/Notification$ProgressStyle", None),
    ("page/sharath/aato/service/AatoAgentService", "android/app/Notification$ProgressStyle$Segment", None),
    ("page/sharath/aato/service/AatoAgentService", "android/app/Notification$Builder", "setShortCriticalText"),
    # AatoNotificationListener: SDK_INT >= 33 (typed getParcelableArray)
    ("page/sharath/aato/service/AatoNotificationListener", "android/os/Bundle", "getParcelableArray"),
    # SummonActivity: SDK_INT >= 33 (typed getParcelableExtra), SDK_INT >= 34 (overrideActivityTransition)
    ("page/sharath/aato/ui/SummonActivity", "android/content/Intent", "getParcelableExtra"),
    ("page/sharath/aato/ui/SummonActivity", "android/app/Activity", "overrideActivityTransition"),
    # ResumeControlActivity: SDK_INT >= 34 (overrideActivityTransition)
    ("page/sharath/aato/ui/ResumeControlActivity", "android/app/Activity", "overrideActivityTransition"),
    # Quick Settings tiles: SDK_INT >= 34 (startActivityAndCollapse(PendingIntent))
    ("page/sharath/aato/service/AatoTileService", "android/service/quicksettings/TileService", "startActivityAndCollapse"),
    ("page/sharath/aato/service/AatoBankingTileService", "android/service/quicksettings/TileService", "startActivityAndCollapse"),
}


def find_sdk_root() -> str:
    for env in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        val = os.environ.get(env)
        if val and os.path.isdir(val):
            return val
    default = os.path.expanduser("~/Android/Sdk")
    if os.path.isdir(default):
        return default
    raise SystemExit("Android SDK not found (set ANDROID_HOME or ANDROID_SDK_ROOT)")


def find_latest(pattern: str) -> str:
    matches = sorted(glob.glob(pattern))
    if not matches:
        raise SystemExit(f"Required SDK file not found matching: {pattern}")
    return matches[-1]


def find_javap() -> str:
    java_home = os.environ.get("JAVA_HOME")
    if java_home:
        cand = os.path.join(java_home, "bin", "javap")
        if os.path.isfile(cand):
            return cand
    found = shutil.which("javap")
    if found:
        return found
    for cand in ("/opt/android-studio/jbr/bin/javap",):
        if os.path.isfile(cand):
            return cand
    raise SystemExit("javap not found (set JAVA_HOME or PATH)")


def load_api_versions(api_xml: str):
    root = ET.parse(api_xml).getroot()
    api_major = lambda v: int(v.split(".")[0])
    class_since = {}
    class_parents = {}
    member_since = {}
    for cls in root.findall("class"):
        cname = cls.attrib["name"]
        cs = api_major(cls.attrib.get("since", "1"))
        class_since[cname] = cs
        class_parents[cname] = (
            [e.attrib["name"] for e in cls.findall("extends")]
            + [i.attrib["name"] for i in cls.findall("implements")]
        )
        for m in cls.findall("method"):
            mname, mdesc = m.attrib["name"].split("(", 1)
            member_since[(cname, mname, "(" + mdesc)] = api_major(m.attrib.get("since", str(cs)))
        for f in cls.findall("field"):
            member_since[(cname, f.attrib["name"], None)] = api_major(f.attrib.get("since", str(cs)))
    return class_since, class_parents, member_since


def lookup_member(cls, mem, desc, class_parents, member_since):
    seen, q = set(), [cls]
    while q:
        c = q.pop(0)
        if c in seen:
            continue
        seen.add(c)
        if (c, mem, desc) in member_since:
            return c, member_since[(c, mem, desc)]
        q.extend(class_parents.get(c, []))
    return None, None


def is_guarded(caller_cls: str, owner_cls: str, mem: str | None) -> bool:
    outer = caller_cls.split("$", 1)[0]
    for c_cls in (caller_cls, outer):
        if (c_cls, owner_cls, mem) in GUARDED_APP_CALLS:
            return True
        if (c_cls, owner_cls, None) in GUARDED_APP_CALLS:
            return True
    return False


def check_ref(caller_cls, target_cls, mem, desc, min_sdk, class_since, class_parents, member_since, findings, super_map=None):
    if target_cls.startswith("["):
        return
    resolved_cls = target_cls
    if not target_cls.startswith(PLATFORM_PREFIXES):
        # Resolve subclass-dispatched calls on app classes extending platform classes (e.g. Activity, TileService)
        if super_map and mem is not None:
            cur = target_cls
            visited = set()
            while cur and cur not in visited:
                visited.add(cur)
                if cur.startswith(PLATFORM_PREFIXES):
                    resolved_cls = cur
                    break
                cur = super_map.get(cur)
            if not resolved_cls.startswith(PLATFORM_PREFIXES):
                return
        else:
            return

    if resolved_cls not in class_since:
        findings.add((caller_cls, f"MISSING_CLASS {resolved_cls}" + (f".{mem}{desc or ''}" if mem else "")))
        return

    if class_since[resolved_cls] > min_sdk:
        if not is_guarded(caller_cls, resolved_cls, mem):
            findings.add((caller_cls, f"CLASS {resolved_cls} (API {class_since[resolved_cls]} > {min_sdk})"))

    if mem is None:
        return

    if desc and desc.startswith("("):
        owner, api = lookup_member(resolved_cls, mem, desc, class_parents, member_since)
        if api is None:
            if resolved_cls in ("java/lang/StringBuilder", "java/lang/StringBuffer") and mem in ABSTRACT_SB_METHODS:
                return
            # Subclass-dispatched custom method defined on app class itself (not inherited from platform)
            if resolved_cls != target_cls:
                return
            findings.add((caller_cls, f"MISSING_METHOD {resolved_cls}.{mem}{desc}"))
        elif api > min_sdk and not is_guarded(caller_cls, owner, mem):
            findings.add((caller_cls, f"METHOD {owner}.{mem}{desc} (API {api} > {min_sdk})"))
    else:
        owner, api = lookup_member(resolved_cls, mem, None, class_parents, member_since)
        if api is None:
            if resolved_cls != target_cls:
                return
            findings.add((caller_cls, f"MISSING_FIELD {resolved_cls}.{mem}:{desc}"))
        elif api > min_sdk and not is_guarded(caller_cls, owner, mem):
            findings.add((caller_cls, f"FIELD {owner}.{mem} (API {api} > {min_sdk})"))


def scan_jar(jar_path: str, prefix: str, min_sdk: int, api_data) -> set:
    class_since, class_parents, member_since = api_data
    javap = find_javap()
    with zipfile.ZipFile(jar_path) as z:
        classes = [
            n[:-6].replace("/", ".")
            for n in z.namelist()
            if n.startswith(prefix) and n.endswith(".class")
        ]
    if not classes:
        raise SystemExit(f"No classes with prefix '{prefix}' found in {jar_path}")
    out = subprocess.check_output([javap, "-c", "-p", "-cp", jar_path] + classes, text=True, stderr=subprocess.DEVNULL)
    cp_re = re.compile(r"// (?:Method|InterfaceMethod|Field|class)\s+(.+)$")
    cls_hdr_re = re.compile(r"\b(?:class|interface|enum)\s+([a-zA-Z0-9_.$]+)")
    cur_cls = ""
    findings = set()
    for line in out.splitlines():
        if line and not line[0].isspace() and "{" in line:
            m = cls_hdr_re.search(line)
            if m:
                cur_cls = m.group(1).replace(".", "/")
        m = cp_re.search(line)
        if not m:
            continue
        ref = m.group(1).strip()
        if ":" in ref:
            left, desc = ref.split(":", 1)
            if "." not in left:
                continue
            cls, mem = left.rsplit(".", 1)
            check_ref(cur_cls, cls.strip('"'), mem.strip('"'), desc, min_sdk, class_since, class_parents, member_since, findings)
        else:
            check_ref(cur_cls, ref.strip('"'), None, None, min_sdk, class_since, class_parents, member_since, findings)
    return findings


def scan_apk(apk_path: str, prefix: str, min_sdk: int, sdk_root: str, api_data) -> set:
    class_since, class_parents, member_since = api_data
    dexdump = find_latest(os.path.join(sdk_root, "build-tools", "*", "dexdump"))
    invoke_re = re.compile(r"L([a-zA-Z0-9_/$]+);\.([a-zA-Z0-9_$<>]+):(\([^)]*\)\S+)")
    field_re = re.compile(r"L([a-zA-Z0-9_/$]+);\.([a-zA-Z0-9_$]+):(\S+)")
    type_re = re.compile(r"(?:new-instance|const-class|check-cast|instance-of)\s+.*,\s+L([a-zA-Z0-9_/$]+);")

    prefix_bytes = ("L" + prefix).encode("ascii")
    super_map = {}
    findings = set()

    with tempfile.TemporaryDirectory() as td:
        dex_files = []
        with zipfile.ZipFile(apk_path) as z:
            for n in sorted(z.namelist()):
                if not n.endswith(".dex"):
                    continue
                data = z.read(n)
                if prefix_bytes not in data:
                    continue
                p = os.path.join(td, os.path.basename(n))
                with open(p, "wb") as f:
                    f.write(data)
                dex_files.append(p)

        # Pass 1: collect superclass hierarchy for app classes
        for p in dex_files:
            proc = subprocess.Popen([dexdump, "-f", p], stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
            cur = ""
            for raw in proc.stdout:
                s = raw.decode("utf-8", "replace").strip()
                if s.startswith("Class descriptor  : 'L"):
                    cur = s.split("'L", 1)[1].split(";", 1)[0]
                elif s.startswith("Superclass        : 'L") and cur.startswith(prefix):
                    super_map[cur] = s.split("'L", 1)[1].split(";", 1)[0]
            proc.wait()

        # Pass 2: inspect bytecode instructions in prefix classes
        for p in dex_files:
            proc = subprocess.Popen([dexdump, "-d", p], stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
            cur_cls = ""
            for raw in proc.stdout:
                s = raw.decode("utf-8", "replace").strip()
                if s.startswith("Class descriptor  : 'L"):
                    cur_cls = s.split("'L", 1)[1].split(";", 1)[0]
                    continue
                if not cur_cls.startswith(prefix):
                    continue
                m = invoke_re.search(s)
                if m:
                    check_ref(cur_cls, m.group(1), m.group(2), m.group(3), min_sdk, class_since, class_parents, member_since, findings, super_map)
                    continue
                m = field_re.search(s)
                if m and "(" not in m.group(3):
                    check_ref(cur_cls, m.group(1), m.group(2), m.group(3), min_sdk, class_since, class_parents, member_since, findings, super_map)
                    continue
                m = type_re.search(s)
                if m:
                    check_ref(cur_cls, m.group(1), None, None, min_sdk, class_since, class_parents, member_since, findings, super_map)
            proc.wait()
    return findings


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--min-sdk", type=int, default=31)
    ap.add_argument("--prefix", default="page/sharath/")
    ap.add_argument("--jar", action="append", default=[])
    ap.add_argument("--apk", action="append", default=[])
    args = ap.parse_args()

    if not args.jar and not args.apk:
        ap.error("Provide at least one --jar or --apk")

    sdk_root = find_sdk_root()
    api_xml = find_latest(os.path.join(sdk_root, "platforms", "android-*", "data", "api-versions.xml"))
    api_data = load_api_versions(api_xml)

    all_findings = set()
    for jar in args.jar:
        all_findings |= scan_jar(jar, args.prefix, args.min_sdk, api_data)
    for apk in args.apk:
        all_findings |= scan_apk(apk, args.prefix, args.min_sdk, sdk_root, api_data)

    if all_findings:
        print(f"ERROR: Found {len(all_findings)} unguarded API > {args.min_sdk} or missing platform reference(s):", file=sys.stderr)
        for caller, msg in sorted(all_findings):
            print(f"  {msg}\n    in {caller}", file=sys.stderr)
        return 1

    print(f"OK: 0 unguarded API > {args.min_sdk} or missing platform references (checked against {pathlib.Path(api_xml).parent.parent.name})")
    return 0


if __name__ == "__main__":
    sys.exit(main())
