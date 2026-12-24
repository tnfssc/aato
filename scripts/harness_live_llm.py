#!/usr/bin/env python3
"""
Real-LLM End-to-End Torture Benchmark for Aato.
Runs REAL OpenCode Go models (`deepseek-v4.1-flash` and `mimo-v2.6-flash`) live on the Android 16 emulator
against `page.sharath.aato.harness` (HDFC obscured banking, Noon sticky footer + bottom tab, WebView DOM,
and pure-Canvas visual targeting) and asserts ground-truth callbacks inside the target app!
"""
import argparse
import json
import os
import shlex
import subprocess
import sys
import time

AATO_PKG = "page.sharath.aato.dev"
HARNESS_PKG = "page.sharath.aato.harness"


def adb(serial, *args, check=True, input_bytes=None):
    res = subprocess.run(["adb", "-s", serial, *args], input=input_bytes, capture_output=True)
    if check and res.returncode != 0:
        raise RuntimeError(f"adb {' '.join(args)} failed: {res.stderr.decode(errors='replace')}")
    return res.stdout.decode(errors="replace")


TASKS = [
    (
        "bank_obscured",
        "You are on the HDFC Secure Banking screen. Tap 'View Statement' AND scroll down through the transactions, then call done.",
        lambda evs: "BANK_BUTTON_CLICKED" in evs and "BANK_SCROLLED" in evs and "OBSCURED_TOUCH_BLOCKED" not in evs,
    ),
    (
        "sticky_feed",
        "Scroll down the Noon items feed, then tap the 'Account' tab at the very bottom, then call done.",
        lambda evs: "FEED_SCROLLED" in evs and "BOTTOM_TAB_CLICKED" in evs,
    ),
    (
        "webview_app",
        "You are on a WebView transactions page. Tap 'Export CSV' and scroll down the web list, then call done.",
        lambda evs: "WEBVIEW_BUTTON_CLICKED" in evs and "WEBVIEW_SCROLLED" in evs,
    ),
    (
        "canvas_vision",
        "There is a red button drawn visually on screen with no accessibility text. Take a phone screenshot to see it, tap the red button using normalized 0..1000 coordinates, then call done.",
        lambda evs: "CANVAS_TARGET_HIT" in evs,
    ),
]


def configure_model(serial: str, key: str, model: str):
    prefs = f"""<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <string name="provider">opencode-go</string>
    <string name="key_opencode_go">{key}</string>
    <string name="model_opencode_go">{model}</string>
</map>
"""
    adb(serial, "shell", f"run-as {AATO_PKG} sh -c 'mkdir -p shared_prefs && cat > shared_prefs/aato_prefs_v1.xml'", input_bytes=prefs.encode())
    adb(serial, "shell", f"run-as {AATO_PKG} rm -f files/stream.json", check=False)
    adb(serial, "shell", "am", "force-stop", AATO_PKG)
    adb(serial, "shell", "settings", "delete", "secure", "enabled_accessibility_services", check=False)
    time.sleep(0.4)
    adb(serial, "shell", "settings", "put", "secure", "enabled_accessibility_services", f"{AATO_PKG}/page.sharath.aato.service.AatoAccessibilityService")
    adb(serial, "shell", "settings", "put", "secure", "accessibility_enabled", "1")
    time.sleep(1.2)


def run_suite_for_model(serial: str, key: str, model: str) -> tuple[int, int]:
    print(f"\n================ LIVE MODEL: {model} ================")
    configure_model(serial, key, model)
    passed = 0
    total = len(TASKS)
    for mode, prompt, check_fn in TASKS:
        adb(
            serial, "shell", "am", "start-service",
            "-n", f"{AATO_PKG}/page.sharath.aato.service.AatoAgentService",
            "--es", "action", "reset",
        )
        time.sleep(0.6)
        adb(serial, "shell", "am", "start", "-n", f"{HARNESS_PKG}/.TortureActivity", "--es", "mode", mode, "--activity-clear-top", "--activity-single-top")
        time.sleep(1.8)
        cmd = (
            f"am start-foreground-service -n {AATO_PKG}/page.sharath.aato.service.AatoAgentService "
            f"--es action run --es prompt {shlex.quote(prompt)}"
        )
        adb(serial, "shell", cmd)
        t0 = time.time()
        stream = []
        while time.time() - t0 < 40.0:
            time.sleep(2.5)
            raw_s = adb(serial, "shell", f"run-as {AATO_PKG} cat files/stream.json", check=False).strip()
            if raw_s:
                try:
                    stream = json.loads(raw_s)
                    if any(e.get("kind") in ("DONE", "ERROR", "ASK") for e in stream):
                        break
                except Exception:
                    pass
        raw_ev = adb(serial, "shell", f"run-as {HARNESS_PKG} cat files/harness_events.json", check=False).strip()
        evs_obj = json.loads(raw_ev) if raw_ev else []
        ev_names = [e["event"] for e in evs_obj]
        ok = check_fn(ev_names)
        if ok:
            passed += 1
        elapsed = time.time() - t0
        whispers = [e["title"] for e in stream if e.get("kind") == "WHISPER"]
        print(f"[{'PASS' if ok else 'FAIL'}] {model} :: {mode} ({elapsed:.1f}s) | events={ev_names} | steps={len(whispers)}")
        if not ok:
            for e in stream:
                print(f"    [{e.get('kind')}] {e.get('title')} :: {str(e.get('body',''))[:110].replace(chr(10), ' ')}")
    return passed, total


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--serial", default="emulator-5574")
    ap.add_argument("--models", default="deepseek-v4.1-flash-fast,mimo-v2.6-flash")
    args = ap.parse_args()

    key = json.load(open(os.path.expanduser("~/.pi/agent/auth.json")))["opencode-go"]["key"]
    models = [m.strip() for m in args.models.split(",") if m.strip()]
    tot_p = 0
    tot_n = 0
    for m in models:
        p, n = run_suite_for_model(args.serial, key, m)
        tot_p += p
        tot_n += n
    print(f"\nLIVE LLM SUMMARY: {tot_p}/{tot_n} passed across {models}")
    sys.exit(0 if tot_p == tot_n else 1)


if __name__ == "__main__":
    main()
